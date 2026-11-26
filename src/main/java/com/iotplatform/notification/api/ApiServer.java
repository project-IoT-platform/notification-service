package com.iotplatform.notification.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.iotplatform.notification.exception.NotFoundException;
import com.iotplatform.notification.exception.ValidationException;
import com.iotplatform.notification.model.Settings;
import com.iotplatform.notification.model.TelemetryLimit;
import com.iotplatform.notification.service.EventHandler;
import com.iotplatform.notification.service.NotificationService;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** HTTP API сервиса уведомлений. */
public class ApiServer {
    private static final System.Logger LOG = System.getLogger(ApiServer.class.getName());
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final NotificationService service;
    private final HttpServer server;
    private final com.iotplatform.notification.email.EmailSender resetSender;
    private final String resetSecret;
    private final ExecutorService executor = Executors.newFixedThreadPool(8);

    /** port = 0: выбрать свободный порт (для тестов). */
    public ApiServer(int port, NotificationService service) throws IOException {
        this(port, service, null, null);
    }

    public ApiServer(int port, NotificationService service,
                     com.iotplatform.notification.email.EmailSender resetSender, String resetSecret) throws IOException {
        this.service = service;
        this.resetSender = resetSender;
        this.resetSecret = resetSecret;
        this.server = HttpServer.create(new InetSocketAddress(port), 0);
        this.server.createContext("/", this::handle);
        this.server.setExecutor(executor);
    }

    public void start() {
        server.start();
    }

    public void stop() {
        server.stop(0);
        executor.shutdownNow();
    }

    public int port() {
        return server.getAddress().getPort();
    }

    private void handle(HttpExchange ex) throws IOException {
        long start = System.nanoTime();
        String request = ex.getRequestMethod() + " " + ex.getRequestURI();
        try {
            String path = ex.getRequestURI().getPath();
            if (path.length() > 1 && path.endsWith("/")) path = path.substring(0, path.length() - 1);
            byte[] raw = ex.getRequestBody().readAllBytes();
            route(ex, ex.getRequestMethod(), path, raw);
        } catch (JsonProcessingException e) {
            LOG.log(System.Logger.Level.WARNING, request + ": некорректный JSON: " + e.getOriginalMessage());
            send(ex, 400, Map.of("error", "Некорректный JSON"));
        } catch (ValidationException e) {
            LOG.log(System.Logger.Level.WARNING, request + ": " + e.getErrors());
            send(ex, 400, e.getErrors());
        } catch (NotFoundException e) {
            send(ex, 404, Map.of("error", e.getMessage()));
        } catch (IllegalArgumentException | DateTimeException e) {
            LOG.log(System.Logger.Level.WARNING, request + ": " + e.getMessage());
            send(ex, 400, Map.of("error", String.valueOf(e.getMessage())));
        } catch (Exception e) {
            LOG.log(System.Logger.Level.ERROR, "Внутренняя ошибка при " + request, e);
            send(ex, 500, Map.of("error", "Внутренняя ошибка сервера"));
        } finally {
            long ms = (System.nanoTime() - start) / 1_000_000;
            int status = ex.getResponseCode();
            System.Logger.Level level = status >= 500 ? System.Logger.Level.ERROR
                    : status >= 400 ? System.Logger.Level.WARNING : System.Logger.Level.INFO;
            LOG.log(level, request + " -> " + status + " (" + ms + " мс)");
            ex.close();
        }
    }

    private void route(HttpExchange ex, String method, String path, byte[] raw) throws IOException {
        boolean get = method.equals("GET");
        boolean put = method.equals("PUT");
        boolean post = method.equals("POST");

        if (post && path.equals("/internal/password-reset-mail")) {
            sendResetMail(ex, raw);
        } else if (post && path.matches("/events/(device-registered|user-registered|battery-low|telemetry-alert)")) {
            EventHandler.handle(path.substring(8), MAPPER.readTree(raw), service);
            send(ex, 202, null);
        } else if (post && path.matches("/devices/[^/]+/status")) {
            UUID id = pathId(path);
            boolean on = service.sendStatus(id);
            send(ex, 200, Map.of("deviceId", id.toString(), "state", on ? "ON" : "OFF"));
        } else if ((get || put) && path.matches("/devices/[^/]+/limits")) {
            UUID id = pathId(path);
            send(ex, 200, limitsJson(get ? service.getDeviceLimits(id) : updateLimits(id, raw)));
        } else if ((get || put) && path.matches("/users/[^/]+/notification-preferences")) {
            UUID id = pathId(path);
            send(ex, 200, prefsJson(get ? service.getDeliveryPrefs(id) : updatePrefs(id, raw)));
        } else if ((get || put) && path.equals("/settings")) {
            send(ex, 200, settingsJson(get ? service.getDefaults() : service.updateDefaults(settings(raw))));
        } else {
            send(ex, 404, Map.of("error", "Адрес не найден"));
        }
    }

    private static UUID pathId(String path) {
        return UUID.fromString(path.split("/")[2]);
    }

    private NotificationService.LimitsView updateLimits(UUID id, byte[] raw) throws IOException {
        JsonNode n = MAPPER.readTree(raw);
        Integer battery = n.hasNonNull("batteryLimit") ? integer(n, "batteryLimit") : integer(n, "batteryLowerBound");
        return service.updateDeviceLimits(id, battery, telemetryLimits(n));
    }

    private NotificationService.DeliveryPrefs updatePrefs(UUID id, byte[] raw) throws IOException {
        JsonNode n = MAPPER.readTree(raw);
        return service.updateDeliveryPrefs(id, integer(n, "emailIntervalSeconds"), integer(n, "telegramIntervalSeconds"));
    }

    private static Settings settings(byte[] raw) throws IOException {
        JsonNode n = MAPPER.readTree(raw);
        return new Settings(number(n, "norm"), number(n, "deviation"));
    }

    /**
     * Список границ телеметрии из поля "telemetryLimits" (или "telemetry"): [{telemetryType, lowerBound, upperBound}].
     * если поля нет, возвращает null («телеметрию не трогать»), а пустой массив [] значит «убрать все границы».
     */
    private static List<TelemetryLimit> telemetryLimits(JsonNode n) {
        List<TelemetryLimit> out = new ArrayList<>();
        JsonNode arr = n.hasNonNull("telemetryLimits") ? n.get("telemetryLimits") : n.get("telemetry");
        if (arr == null || arr.isNull()) return null;
        if (!arr.isArray()) throw new ValidationException(Map.of("telemetryLimits", "должен быть массивом"));
        for (JsonNode item : arr) {
            Double type = number(item, "telemetryType");
            if (type == null || type != Math.rint(type) || type < Short.MIN_VALUE || type > Short.MAX_VALUE) {
                throw new ValidationException(Map.of("telemetryType", "обязательное целое число"));
            }
            out.add(new TelemetryLimit(type.shortValue(), number(item, "lowerBound"), number(item, "upperBound")));
        }
        return out;
    }

    /** Ответ с лимитами: новые имена полей и старые (их читает прокси в IoT Core). */
    private static Map<String, Object> limitsJson(NotificationService.LimitsView v) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("batteryLimit", v.batteryLimit());
        m.put("telemetryLimits", v.telemetryLimits());
        m.put("batteryLowerBound", v.batteryLimit());
        m.put("telemetry", v.telemetryLimits());
        return m;
    }

    private static Map<String, Integer> prefsJson(NotificationService.DeliveryPrefs p) {
        Map<String, Integer> m = new LinkedHashMap<>();
        m.put("emailIntervalSeconds", p.emailIntervalSeconds());
        m.put("telegramIntervalSeconds", p.telegramIntervalSeconds());
        return m;
    }

    private static Map<String, Double> settingsJson(Settings s) {
        return Map.of("norm", s.norm(), "deviation", s.deviation());
    }

    private static Double number(JsonNode n, String field) {
        if (!n.hasNonNull(field)) return null;
        if (!n.get(field).isNumber()) throw new ValidationException(Map.of(field, "должно быть числом"));
        return n.get(field).asDouble();
    }

    private static Integer integer(JsonNode n, String field) {
        Double d = number(n, field);
        return d == null ? null : d.intValue();
    }

    private void sendResetMail(HttpExchange exchange, byte[] raw) throws IOException {
        String authorization = exchange.getRequestHeaders().getFirst("Authorization");
        if (resetSecret == null || resetSecret.isBlank() || authorization == null ||
                !java.security.MessageDigest.isEqual(("Bearer " + resetSecret).getBytes(java.nio.charset.StandardCharsets.UTF_8),
                        authorization.getBytes(java.nio.charset.StandardCharsets.UTF_8))) {
            send(exchange, 403, null);
            return;
        }
        if (resetSender == null || !resetSender.isConfigured()) {
            send(exchange, 503, null);
            return;
        }
        JsonNode form = MAPPER.readTree(raw);
        String email = form.path("email").asText();
        String link = form.path("link").asText();
        if (email.isBlank() || !link.matches("https?://[^\\s]+#reset=[A-Za-z0-9_-]{43}")) {
            send(exchange, 400, null);
            return;
        }
        try {
            resetSender.send(email, "Восстановление пароля IoT Core", null,
                    "Чтобы задать новый пароль, откройте ссылку в течение 20 минут:\n" + link
                            + "\n\nЕсли вы не запрашивали восстановление, проигнорируйте письмо.");
        } catch (com.iotplatform.notification.exception.DeliveryException error) {
            LOG.log(System.Logger.Level.ERROR, "Не удалось отправить письмо восстановления", error);
            send(exchange, 503, null);
            return;
        }
        send(exchange, 204, null);
    }

    private static void send(HttpExchange ex, int status, Object body) throws IOException {
        if (body == null) {
            ex.sendResponseHeaders(status, -1);
            return;
        }
        byte[] out = MAPPER.writeValueAsBytes(body);
        ex.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(status, out.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(out);
        }
    }
}