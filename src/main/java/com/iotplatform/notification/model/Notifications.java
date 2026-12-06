package com.iotplatform.notification.model;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** Фабрика уведомлений: из данных устройства и результатов проверок собирает Notification. */
public final class Notifications {
    private Notifications() {}

    public static Notification deviceRegistered(Device d, Instant now) {
        Map<String, String> details = new LinkedHashMap<>();
        details.put("ID устройства", String.valueOf(d.id()));
        if (d.manufacturer() != null) details.put("Производитель", d.manufacturer());
        if (d.batteryLevel() != null) details.put("Заряд батареи", d.batteryLevel() + "%");
        if (d.geolocation() != null) details.put("Геолокация", d.geolocation());
        return new Notification(NotificationType.DEVICE_REGISTERED, d.userId(), d.id(), d.name(), now,
                "Устройство зарегистрировано на платформе.", details,
                "🎉 Устройство зарегистрировано!\n"
                        + "📟 Название: " + d.name() + "\n"
                        + "🆔 ID: " + d.id() + (d.manufacturer() == null ? "" : "\n🏭 Производитель: " + d.manufacturer()) + "\n🚀 Устройство добавлено в личный кабинет.");
    }

    /** ИЗМЕНЕНО: письмо новому пользователю с ID для подтверждения регистрации. */
    public static Notification userRegistered(UUID userId, String username, Instant now) {
        Map<String, String> details = new LinkedHashMap<>();
        details.put("ID пользователя", String.valueOf(userId));
        if (username != null && !username.isBlank()) details.put("Имя", username);
        return new Notification(NotificationType.USER_REGISTERED, userId, null, null, now,
                "Ваш ID для подтверждения регистрации: " + userId
                        + ". Введите его в приложении, чтобы завершить создание аккаунта.",
                details,
                "👤 ID для подтверждения регистрации\n"
                        + "Ваш ID для подтверждения регистрации: " + userId + "\n"
                        + "Введите его в приложении, чтобы завершить создание аккаунта.");
    }

    /** Заряд ниже нижней границы: level, на сколько ниже (belowBy) и сама граница. */
    public static Notification lowBattery(Device d, int level, Integer belowBy, Integer lowerBound, Instant now) {
        Map<String, String> details = new LinkedHashMap<>();
        details.put("Заряд", level + "%");
        if (lowerBound != null) details.put("Нижняя допустимая граница", lowerBound + "%");
        if (belowBy != null) details.put("Ниже границы на", belowBy + "%");
        String text = "🪫 Низкий заряд батареи\n📟 Устройство: " + d.name() + "\n🔋 Текущий заряд: " + level + "%"
                + (lowerBound == null ? "" : "\n🎯 Минимальный заряд: " + lowerBound + "%")
                + (belowBy == null ? "" : "\n📉 Отклонение: " + belowBy + " п. п.")
                + "\n🔌 Зарядите устройство или замените батарею.";
        return new Notification(NotificationType.LOW_BATTERY, d.userId(), d.id(), d.name(), now,
                "Батарея устройства разряжается: заряд ниже допустимой границы.", details, text);
    }

    /**
     * Показание вне нормы. deviation < 0: меньше нормы на |deviation|; deviation > 0: больше нормы на deviation.
     * lowerBound и upperBound могут быть null (у нормы может быть только одна граница).
     */
    public static Notification telemetryAlert(Device d, Reading r, Double deviation,
                                              Double lowerBound, Double upperBound, Instant now) {
        String deviationText = deviationText(deviation);
        Map<String, String> details = new LinkedHashMap<>();
        if (r.telemetryType() != null) details.put("Тип телеметрии", r.telemetryType().toString());
        details.put("Показание", exact(r.value()));
        if (lowerBound != null) details.put("Нижняя граница нормы", exact(lowerBound));
        if (upperBound != null) details.put("Верхняя граница нормы", exact(upperBound));
        details.put("Отклонение", deviationText);
        return new Notification(NotificationType.TELEMETRY_ALERT, d.userId(), d.id(), d.name(),
                r.time() != null ? r.time() : now,
                deviationText + ".", details,
                "🚨 " + (deviation != null && deviation < 0 ? "Значение ниже нормы" : deviation != null && deviation > 0 ? "Превышение нормы" : "Отклонение от нормы")
                        + "\n📟 Устройство: " + d.name() + "\n" + emoji(r.telemetryType()) + " Показание: " + format(r.value()) + unit(r.telemetryType())
                        + (lowerBound == null ? "" : "\n🎯 Нижняя граница: " + format(lowerBound) + unit(r.telemetryType()))
                        + (upperBound == null ? "" : "\n🎯 Верхняя граница: " + format(upperBound) + unit(r.telemetryType()))
                        + "\n📊 " + deviationText + "\n🔍 Проверьте контролируемый объект.");
    }

    public static String emoji(Short type) { return type == null ? "📊" : switch(type) {case 1 -> "🌡️"; case 2 -> "💧"; case 3 -> "🧭"; default -> "📊";}; }
    public static String unit(Short type) { return type == null ? "" : switch(type) {case 1 -> " °C"; case 2 -> " %"; case 3 -> " гПа"; default -> "";}; }
    private static String exact(Double value) {
        return value != null && Double.isFinite(value)
                ? BigDecimal.valueOf(value).stripTrailingZeros().toPlainString() : format(value);
    }

    /** «Телеметрия меньше нормы на 3» / «Телеметрия больше нормы на 5». */
    public static String deviationText(Double deviation) {
        if (deviation == null || deviation == 0) return "Телеметрия вне нормы";
        if (deviation < 0) return "Телеметрия меньше нормы на " + format(Math.abs(deviation));
        return "Телеметрия больше нормы на " + format(deviation);
    }

    /** Число без лишних нулей: 5.0 -> «5», 2.50 -> «2.5», 1.23456 -> «1.23». */
    public static String format(Double v) {
        if (v == null) return "—";
        if (!Double.isFinite(v)) return String.valueOf(v);
        return BigDecimal.valueOf(v).setScale(2, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
    }

    public static Notification deviceStatus(Device d, Instant now) {
        Map<String, String> details = new LinkedHashMap<>();
        details.put("Состояние", stateText(d));
        if (d.batteryLevel() != null) details.put("Заряд батареи", d.batteryLevel() + "%");
        return new Notification(NotificationType.DEVICE_STATUS, d.userId(), d.id(), d.name(), now,
                "Текущее состояние устройства: " + stateText(d) + ".", details, statusLine(d));
    }

    /** Строка статуса для бота и уведомления. */
    public static String statusLine(Device d) {
        return "Устройство " + d.name() + ": " + stateText(d);
    }

    private static String stateText(Device d) {
        return d.on() ? "ВКЛ" : "ВЫКЛ";
    }
}