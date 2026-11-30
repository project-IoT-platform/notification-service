package com.iotplatform.notification.telegram;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

/** Низкоуровневый клиент Telegram API: отправить сообщение и получить новые сообщения. */
public class TelegramClient {
    private static final System.Logger LOG = System.getLogger(TelegramClient.class.getName());
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final HttpClient http;
    private final String token;
    private final String api;

    /** apiBase и proxy необязательны (null = https://api.telegram.org без прокси). proxy: host:port. */
    public TelegramClient(String token, String apiBase, String proxy) {
        this.token = token;
        String base = (apiBase == null || apiBase.isBlank())
                ? "https://api.telegram.org" : apiBase.trim().replaceAll("/+$", "");
        this.api = base + "/bot";
        HttpClient.Builder builder = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10));
        if (proxy != null && proxy.contains(":")) {
            int i = proxy.lastIndexOf(':');
            builder.proxy(ProxySelector.of(new InetSocketAddress(
                    proxy.substring(0, i).trim(), Integer.parseInt(proxy.substring(i + 1).trim()))));
        }
        this.http = builder.build();
    }

    public boolean isConfigured() {
        return token != null && !token.isBlank();
    }

    /** Асинхронная отправка (ответы бота). */
    public void sendMessage(long chatId, String text) {
        if (!isConfigured()) {
            LOG.log(System.Logger.Level.WARNING, "Telegram не настроен, сообщение не отправлено");
            return;
        }
        try {
            http.sendAsync(sendRequest(chatId, text), HttpResponse.BodyHandlers.ofString())
                    .whenComplete((resp, err) -> {
                        if (err != null) {
                            LOG.log(System.Logger.Level.ERROR, "Не удалось отправить сообщение в Telegram", err);
                        } else if (resp.statusCode() != 200) {
                            LOG.log(System.Logger.Level.ERROR,
                                    "Telegram вернул " + resp.statusCode() + ": " + resp.body());
                        }
                    });
        } catch (Exception e) {
            LOG.log(System.Logger.Level.ERROR, "Ошибка при отправке в Telegram", e);
        }
    }

    /** Синхронная отправка для канала уведомлений: ошибка приходит исключением. */
    public static final class Rejected extends IOException {
        private final int status;

        Rejected(int status) {
            super("Telegram HTTP " + status);
            this.status = status;
        }

        public boolean rateLimited() {
            return status == 429;
        }

        public boolean uncertain() {
            return status == 408 || status >= 500;
        }
    }

    public void sendBlocking(long chatId, String text) throws IOException, InterruptedException {
        sendBlocking(chatId, text, System.nanoTime() + Duration.ofSeconds(10).toNanos());
    }

    public void sendBlocking(long chatId, String text, long deadline) throws IOException, InterruptedException {
        if (!isConfigured()) throw new IOException("не задан TELEGRAM_BOT_TOKEN");
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) throw new java.net.http.HttpTimeoutException("Telegram deadline exceeded");
        var request = sendRequest(chatId, text, Duration.ofNanos(Math.min(remaining, Duration.ofSeconds(10).toNanos())));
        var response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
        try (var body = response.body()) {
            if (response.statusCode() != 200) throw new Rejected(response.statusCode());
        }
    }

    public JsonNode getUpdates(long offset) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(
                        URI.create(api + token + "/getUpdates?timeout=25&offset=" + offset))
                .timeout(Duration.ofSeconds(35))
                .GET()
                .build();
        HttpResponse<String> resp = http.send(request, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200) {
            throw new IOException("Telegram getUpdates: HTTP " + resp.statusCode());
        }
        return MAPPER.readTree(resp.body()).path("result");
    }

    private HttpRequest sendRequest(long chatId, String text) throws IOException {
        return sendRequest(chatId, text, Duration.ofSeconds(10));
    }

    private HttpRequest sendRequest(long chatId, String text, Duration timeout) throws IOException {
        String body = MAPPER.writeValueAsString(Map.of("chat_id", chatId, "text", text));
        try {
            return HttpRequest.newBuilder(URI.create(api + token + "/sendMessage"))
                    .timeout(timeout)
                    .header("Content-Type", "application/json; charset=utf-8")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();
        } catch (IllegalArgumentException e) {
            throw new IOException("некорректный формат токена Telegram");
        }
    }
}
