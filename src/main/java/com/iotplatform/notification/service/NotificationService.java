package com.iotplatform.notification.service;

import com.iotplatform.notification.channel.Dispatcher;
import com.iotplatform.notification.data.DeliveryStore;
import com.iotplatform.notification.data.DeviceLimits;
import com.iotplatform.notification.data.NormRules;
import com.iotplatform.notification.data.PlatformData;
import com.iotplatform.notification.data.SettingsStore;
import com.iotplatform.notification.exception.NotFoundException;
import com.iotplatform.notification.exception.ValidationException;
import com.iotplatform.notification.model.Device;
import com.iotplatform.notification.model.NormOperator;
import com.iotplatform.notification.model.Notifications;
import com.iotplatform.notification.model.Reading;
import com.iotplatform.notification.model.Settings;
import com.iotplatform.notification.model.TelemetryLimit;
import com.iotplatform.notification.model.User;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.Set;
import java.util.UUID;

/**
 * Главная логика сервиса уведомлений. Проверки на норму делает IoT Core,
 * сюда приходят готовые результаты (battery-low, telemetry-alert), и сервис только формирует и рассылает
 * уведомления. Ответы для бота: /status, /avg, /settings, /norm, /battery.
 */
public class NotificationService {
    private static final System.Logger LOG = System.getLogger(NotificationService.class.getName());

    /** Лимиты устройства для фронтенда: нижняя граница заряда и границы телеметрии. */
    public record LimitsView(Integer batteryLimit, List<TelemetryLimit> telemetryLimits) {}

    private final PlatformData platform;
    private final SettingsStore settings;
    private final DeviceLimits limits;
    private final NormRules normRules;
    private final Dispatcher dispatcher;
    private final DeliveryStore deliveries;

    /** допустимая частота сводок: 0 (сразу) или от минуты до 7 суток. */
    static final int MIN_INTERVAL_SECONDS = 60;
    static final int MAX_INTERVAL_SECONDS = 7 * 24 * 3600;

    /** частота уведомлений по каналам, в секундах (0 = сразу). */
    public record DeliveryPrefs(int emailIntervalSeconds, int telegramIntervalSeconds) {}

    public NotificationService(PlatformData platform, SettingsStore settings, DeviceLimits limits,
                               NormRules normRules, Dispatcher dispatcher, DeliveryStore deliveries) {
        this.platform = platform;
        this.settings = settings;
        this.limits = limits;
        this.normRules = normRules;
        this.dispatcher = dispatcher;
        this.deliveries = Objects.requireNonNull(deliveries);
    }

    // ---- события от IoT Core ----

    public void notifyRegistered(Device d) {
        if (d.userId() == null) {
            LOG.log(System.Logger.Level.INFO, "Регистрация устройства " + d.id() + ": нет владельца, письмо не шлём");
            return;
        }
        LOG.log(System.Logger.Level.INFO, "Регистрация устройства " + d.id() + ": уведомляем владельца " + d.userId());
        dispatcher.send(Notifications.deviceRegistered(d, Instant.now()));
    }

    /** Новый пользователь: письмо с его id. */
    public void notifyUserRegistered(UUID userId, String username) {
        LOG.log(System.Logger.Level.INFO, "Регистрация пользователя " + userId + ": отправляем письмо с id");
        dispatcher.send(Notifications.userRegistered(userId, username, Instant.now()));
    }

    /** IoT Core уже решил, что заряд ниже нормы и что уведомление нужно (повторы он отсекает сам). */
    public void batteryLow(UUID deviceId, int level, Integer belowBy, Integer lowerBound) {
        Optional<Device> d = ownedDevice(deviceId, "низкий заряд");
        d.ifPresent(device -> dispatcher.send(
                Notifications.lowBattery(device, level, belowBy, lowerBound, Instant.now())));
    }

    /** IoT Core уже решил, что показание вне нормы. */
    public void telemetryAlert(Reading r, Double deviation, Double lowerBound, Double upperBound) {
        Optional<Device> d = ownedDevice(r.deviceId(), "отклонение телеметрии");
        d.ifPresent(device -> dispatcher.send(
                Notifications.telemetryAlert(device, r, deviation, lowerBound, upperBound, Instant.now())));
    }

    private Optional<Device> ownedDevice(UUID deviceId, String what) {
        Optional<Device> d = platform.findDevice(deviceId);
        if (d.isEmpty()) {
            LOG.log(System.Logger.Level.WARNING, what + ": устройство " + deviceId + " не найдено, уведомление не шлём");
            return Optional.empty();
        }
        if (d.get().userId() == null) {
            LOG.log(System.Logger.Level.INFO, what + ": у устройства " + deviceId + " нет владельца, уведомлять некого");
            return Optional.empty();
        }
        LOG.log(System.Logger.Level.INFO, what + ": устройство " + deviceId + ", уведомляем " + d.get().userId());
        return d;
    }

    /** Отправляет статус владельцу и возвращает состояние (true = включено). */
    public boolean sendStatus(UUID deviceId) {
        Device d = platform.findDevice(deviceId).orElseThrow(() -> new NotFoundException(deviceId));
        if (d.userId() != null) {
            dispatcher.send(Notifications.deviceStatus(d, Instant.now()));
        }
        return d.on();
    }

    // ---- лимиты устройства для фронтенда (GET/PUT /devices/{id}/limits) ----

    /** Текущие лимиты: из Core API. */
    public LimitsView getDeviceLimits(UUID deviceId) {
        platform.findDevice(deviceId).orElseThrow(() -> new NotFoundException(deviceId));
        return readDeviceLimits(deviceId);
    }

    private LimitsView readDeviceLimits(UUID deviceId) {
        DeviceLimits.Snapshot snapshot = limits.getLimits(deviceId);
        return new LimitsView(snapshot.batteryLimit(), snapshot.telemetryLimits());
    }

    /**
     * PUT теперь ЗАМЕНЯЕТ лимиты, а не «дополняет» их (раньше null = «не менять», и ограничение
     * нельзя было убрать). Правила:
     *  - battery == null  -> нижняя граница заряда снимается («—» = не задана);
     *  - telemetry == null (поля нет в запросе) -> границы телеметрии не трогаем;
     *  - telemetry != null -> список полный: у типа с пустой границей (null) эта граница снимается,
     *    а типы, которых в списке нет, удаляются совсем (так работает кнопка «убрать строку»).
     * Изменения сохраняются атомарно в Core.
     */
    public synchronized LimitsView updateDeviceLimits(UUID deviceId, Integer battery, List<TelemetryLimit> telemetry) {
        platform.findDevice(deviceId).orElseThrow(() -> new NotFoundException(deviceId));

        Map<String, String> errors = new LinkedHashMap<>();
        if (battery != null && (battery < 0 || battery > 100)) {
            errors.put("batteryLimit", "должно быть от 0 до 100");
        }
        if (telemetry != null) {
            Set<Short> seen = new HashSet<>();
            for (TelemetryLimit l : telemetry) {
                String key = "telemetry " + l.telemetryType();
                if (!seen.add(l.telemetryType())) {
                    errors.put(key, "тип указан дважды");
                } else if ((l.lowerBound() != null && !Double.isFinite(l.lowerBound()))
                        || (l.upperBound() != null && !Double.isFinite(l.upperBound()))) {
                    errors.put(key, "границы должны быть числами");
                } else if (l.lowerBound() != null && l.upperBound() != null && l.lowerBound() > l.upperBound()) {
                    errors.put(key, "нижняя граница больше верхней");
                }
            }
        }
        if (!errors.isEmpty()) throw new ValidationException(errors);

        limits.replaceLimits(deviceId, battery, telemetry);
        return readDeviceLimits(deviceId);
    }

    // ---- частота уведомлений пользователя (GET/PUT /users/{id}/notification-preferences) ----

    public DeliveryPrefs getDeliveryPrefs(UUID userId) {
        requireUser(userId);
        return readDeliveryPrefs(userId);
    }

    private DeliveryPrefs readDeliveryPrefs(UUID userId) {
        Map<String, Integer> m = deliveries.intervals(userId);
        return new DeliveryPrefs(m.getOrDefault("email", 0), m.getOrDefault("telegram", 0));
    }

    /** null = не менять этот канал. Допустимо 0 (сразу) или от 60 с до 7 суток. */
    public synchronized DeliveryPrefs updateDeliveryPrefs(UUID userId, Integer email, Integer telegram) {
        requireUser(userId);
        Map<String, String> errors = new LinkedHashMap<>();
        if (email == null && telegram == null) {
            errors.put("body", "укажите emailIntervalSeconds и/или telegramIntervalSeconds");
        }
        checkInterval(errors, "emailIntervalSeconds", email);
        checkInterval(errors, "telegramIntervalSeconds", telegram);
        if (!errors.isEmpty()) throw new ValidationException(errors);

        deliveries.saveIntervals(userId, email, telegram);
        return readDeliveryPrefs(userId);
    }

    private static void checkInterval(Map<String, String> errors, String field, Integer seconds) {
        if (seconds == null) return;
        if (seconds != 0 && (seconds < MIN_INTERVAL_SECONDS || seconds > MAX_INTERVAL_SECONDS)) {
            errors.put(field, "0 (сразу) или от 1 минуты до 7 суток");
        }
    }

    private void requireUser(UUID userId) {
        platform.findUser(userId).orElseThrow(() -> new NotFoundException(userId));
    }

    // ---- /settings и /norm ----

    /** Нижняя граница батарейки, затем «тип телеметрии: нижняя граница: верхняя граница» по каждому типу. */
    public String settingsText(UUID deviceId, User requester) {
        Device d = deviceFor(deviceId, requester);
        DeviceLimits.Snapshot snapshot = limits.getLimits(deviceId);
        StringBuilder sb = new StringBuilder("Устройство ").append(d.name()).append("\n");
        sb.append("Нижняя граница заряда батареи: ")
                .append(Optional.ofNullable(snapshot.batteryLimit()).map(v -> v + "%").orElse("не задана"));
        List<TelemetryLimit> list = snapshot.telemetryLimits();
        if (list.isEmpty()) {
            sb.append("\nГраницы телеметрии не заданы");
        } else {
            sb.append("\nГраницы телеметрии:");
            for (TelemetryLimit l : list) {
                sb.append("\nтип ").append(l.telemetryType());
                if (l.lowerBound() != null) sb.append(": нижняя граница ").append(Notifications.format(l.lowerBound()));
                if (l.upperBound() != null) sb.append(": верхняя граница ").append(Notifications.format(l.upperBound()));
                if (l.lowerBound() == null && l.upperBound() == null) sb.append(": границ нет");
            }
        }
        return sb.toString();
    }

    /** /norm <id> <тип> <>= или <=> <число>: только владелец или админ. */
    public synchronized String setNorm(UUID deviceId, User requester, short telemetryType,
                                       NormOperator operator, double value) {
        deviceFor(deviceId, requester);
        if (!Double.isFinite(value)) throw new ValidationException(Map.of("value", "должно быть числом"));
        NormRules.Result result = normRules.setNorm(deviceId, telemetryType, operator, value);
        String verb = switch (result) { case CREATED -> "добавлена"; case UPDATED -> "изменена"; case SAVED -> "сохранена"; };
        return "Норма " + verb + ": тип " + telemetryType + " " + operator.symbol() + " "
                + Notifications.format(value);
    }

    public void setBatteryLimit(UUID deviceId, User requester, int value) {
        deviceFor(deviceId, requester);
        if (value < 0 || value > 100) throw new ValidationException(Map.of("batteryLimit", "должно быть от 0 до 100"));
        limits.replaceLimits(deviceId, value, null);
    }

    // ---- ответы для Telegram-бота ----

    public String statusText(UUID deviceId, User requester) {
        return Notifications.statusLine(deviceFor(deviceId, requester));
    }

    /** Среднее значение телеметрии начиная с момента since (в БД: recorded_at >= since). */
    public String averageText(UUID deviceId, User requester, Instant since, ZoneId zone) {
        Device d = deviceFor(deviceId, requester);
        OptionalDouble avg = platform.averageSince(deviceId, since);
        String from = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm").withZone(zone).format(since)
                + " (" + zone.getId() + ")";
        if (avg.isEmpty()) {
            return "Устройство " + d.name() + ": с " + from + " показаний нет";
        }
        return String.format(Locale.ROOT, "Устройство %s: среднее с %s: %.2f", d.name(), from, avg.getAsDouble());
    }

    // ---- общие значения (GET/PUT /settings от IoT Core) ----

    public Settings getDefaults() {
        return settings.defaults();
    }

    public synchronized Settings updateDefaults(Settings s) {
        validateDefaults(s.norm(), s.deviation());
        Settings current = settings.defaults();
        settings.saveDefaults(new Settings(
                s.norm() != null ? s.norm() : current.norm(),
                s.deviation() != null ? s.deviation() : current.deviation()));
        return settings.defaults();
    }

    private static void validateDefaults(Double norm, Double deviation) {
        Map<String, String> errors = new LinkedHashMap<>();
        if (norm == null && deviation == null) {
            errors.put("body", "укажите norm и/или deviation");
        }
        if (norm != null && !Double.isFinite(norm)) {
            errors.put("norm", "должно быть числом");
        }
        if (deviation != null && (!Double.isFinite(deviation) || deviation < 0)) {
            errors.put("deviation", "должно быть числом не меньше 0");
        }
        if (!errors.isEmpty()) throw new ValidationException(errors);
    }

    private Device deviceFor(UUID deviceId, User requester) {
        Device d = platform.findDevice(deviceId).orElseThrow(() -> new NotFoundException(deviceId));
        boolean allowed = requester.admin() || requester.id().equals(d.userId());
        if (!allowed) throw new NotFoundException(deviceId);   // чужое устройство не раскрываем
        return d;
    }
}