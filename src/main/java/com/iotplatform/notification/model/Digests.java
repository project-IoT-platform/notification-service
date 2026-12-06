package com.iotplatform.notification.model;

import java.time.Instant;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Собирает одно общее уведомление (сводку) из накопленных событий разных устройств.
 * Результат — обычный Notification типа DIGEST, поэтому EmailChannel / EmailRenderer / TelegramChannel
 * отправляют его как любое другое, без изменений.
 */
public final class Digests {
    private Digests() {}

    public static final String TELEMETRY_SECTION = "Телеметрия";
    public static final String DEVICES_SECTION = "Устройства";
    /** Лимит Telegram на сообщение — 4096 символов; оставляем запас. */
    static final int MAX_TELEGRAM_CHARS = 3800;
    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("dd.MM HH:mm:ss");

    public static Notification build(UUID userId, List<Notification> events, ZoneId zone, Instant now) {
        List<Notification> sorted = new ArrayList<>(events);
        sorted.sort(Comparator.comparing(Notification::time));
        int total = sorted.size();

        // «Низкий заряд батареи — 2; Отклонение показателей — 5»
        Map<NotificationType, Integer> counts = new LinkedHashMap<>();
        Set<UUID> devices = new HashSet<>();
        for (Notification n : sorted) {
            counts.merge(n.type(), 1, Integer::sum);
            if (n.deviceId() != null) devices.add(n.deviceId());
        }
        StringBuilder summary = new StringBuilder();
        counts.forEach((type, c) -> {
            if (summary.length() > 0) summary.append("; ");
            summary.append(type.title()).append(" — ").append(c);
        });
        String description = "Всего событий: " + total
                + (devices.isEmpty() ? "" : ", устройств: " + devices.size())
                + ". " + summary + ".";

        List<String> lines = new ArrayList<>();
        Map<GroupKey, List<Notification>> groups = new LinkedHashMap<>();
        List<GroupKey> keys = new ArrayList<>(sorted.size());
        for (Notification n : sorted) {
            GroupKey key = groupKey(n);
            keys.add(key);
            if (key != null) groups.computeIfAbsent(key, k -> new ArrayList<>()).add(n);
        }
        List<String> telemetryLines = new ArrayList<>();
        List<String> deviceLines = new ArrayList<>();
        Set<GroupKey> emitted = new HashSet<>();
        for (int i = 0; i < sorted.size(); i++) {
            Notification n = sorted.get(i);
            GroupKey key = keys.get(i);
            if (key != null && !emitted.add(key)) continue;
            String line = key != null ? groupLine(key, groups.get(key), zone) : WHEN.withZone(zone).format(n.time()) + "\n" + n.telegramText();
            lines.add(line);
            (n.type() == NotificationType.TELEMETRY_ALERT ? telemetryLines : deviceLines).add(line);
        }
        Map<String, String> details = new LinkedHashMap<>();
        appendSection(details, TELEMETRY_SECTION, telemetryLines);
        appendSection(details, DEVICES_SECTION, deviceLines);

        StringBuilder text = new StringBuilder("🔔 Уведомления\n📬 " + description);
        for (var section : List.of(TELEMETRY_SECTION, DEVICES_SECTION)) {
            var sectionLines = section.equals(TELEMETRY_SECTION) ? telemetryLines : deviceLines;
            if (sectionLines.isEmpty()) continue;
            text.append("\n\n").append(section.equals(TELEMETRY_SECTION) ? "📊 " : "📟 ").append(section).append(":");
            for (String line : sectionLines) text.append("\n\n").append(line);
        }
        text.append("\n\n🖥️ Подробная информация доступна в личном кабинете.");

        return new Notification(NotificationType.DIGEST, userId, null, null, now,
                description, details, text.toString());
    }

    private static void appendSection(Map<String, String> details, String title, List<String> lines) {
        if (lines.isEmpty()) return;
        details.put(title, "");
        for (int i = 0; i < lines.size(); i++) {
            details.put(title + " " + (i + 1), lines.get(i));
        }
    }

    public static boolean isSectionHeading(String key) {
        return TELEMETRY_SECTION.equals(key) || DEVICES_SECTION.equals(key);
    }

    private record GroupKey(UUID deviceId, short type, boolean above, BigDecimal bound, String operator) {}

    private static GroupKey groupKey(Notification n) {
        if (n.type() != NotificationType.TELEMETRY_ALERT || n.deviceId() == null) return null;
        try {
            short type = Short.parseShort(n.details().get("Тип телеметрии"));
            BigDecimal value = new BigDecimal(n.details().get("Показание"));
            String bound = n.details().get("Норма");
            if (bound == null) bound = n.details().get("Верхняя граница нормы");
            if (bound == null) bound = n.details().get("Нижняя граница нормы");
            BigDecimal norm = new BigDecimal(bound).stripTrailingZeros();
            return new GroupKey(n.deviceId(),type,value.compareTo(norm)>0,norm,n.details().getOrDefault("Условие нормы", value.compareTo(norm)>0 ? "≤" : "≥"));

        } catch (IllegalArgumentException | NullPointerException ignored) {
            // Старые записи без типа или чисел показываем отдельно.
        }
        return null;
    }

    private static String groupLine(GroupKey key, List<Notification> events, ZoneId zone) {
        Notification first = events.get(0), last = events.get(events.size() - 1);
        BigDecimal sum = BigDecimal.ZERO;
        for (Notification n : events) sum = sum.add(new BigDecimal(n.details().get("Показание")));
        BigDecimal count = BigDecimal.valueOf(events.size());
        BigDecimal difference = sum.subtract(key.bound().multiply(count)).abs()
                .divide(count, 2, RoundingMode.HALF_UP).stripTrailingZeros();
        String name = switch (key.type()) {
            case 1 -> "Температура";
            case 3 -> "Атмосферное давление";
            case 2 -> "Влажность";
            default -> "Телеметрия (тип " + key.type() + ")";
        };
        String unit = switch (key.type()) {
            case 1 -> " °C";
            case 2 -> " %";
            case 3 -> " гПа";
            default -> "";
        };
        BigDecimal mean = sum.divide(count,2,RoundingMode.HALF_UP).stripTrailingZeros();
        int sign = sum.compareTo(key.bound().multiply(count));
        return Notifications.emoji(key.type()) + " " + (first.deviceName().isBlank() ? key.deviceId().toString() : first.deviceName())
                + " — " + name + (sign > 0 ? " выше нормы" : sign < 0 ? " ниже нормы" : " нарушает условие нормы")
                + "\n🕒 Период показаний: " + WHEN.withZone(zone).format(first.time()) + " – " + WHEN.withZone(zone).format(last.time())
                + "\n📊 Среднее значение: " + mean.toPlainString() + unit
                + "\n🎯 Норма: " + key.operator() + " " + key.bound().toPlainString() + unit
                + "\n" + (sign < 0 ? "📉" : "📈") + " Среднее отклонение: " + (sign < 0 ? "−" : sign > 0 ? "+" : "") + difference.toPlainString() + unit
                + "\n🔢 Показаний: " + events.size();
    }

    /** «Заряд: 12%, Нижняя допустимая граница: 20%» (или описание, если деталей нет). */
    static String oneLine(Notification n) {
        if (n.details().isEmpty()) return n.description();
        StringBuilder sb = new StringBuilder();
        n.details().forEach((k, v) -> {
            if (sb.length() > 0) sb.append(", ");
            sb.append(k).append(": ").append(v);
        });
        return sb.toString();
    }

}


