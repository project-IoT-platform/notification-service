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
        String description = "За период накоплено событий: " + total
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
            String line = key != null ? groupLine(key, groups.get(key), zone)
                    : WHEN.withZone(zone).format(n.time())
                    + (n.deviceName().isBlank() ? " " : " " + n.deviceName() + ": ")
                    + n.type().title() + " — " + oneLine(n);
            lines.add(line);
            (n.type() == NotificationType.TELEMETRY_ALERT ? telemetryLines : deviceLines).add(line);
        }
        Map<String, String> details = new LinkedHashMap<>();
        appendSection(details, TELEMETRY_SECTION, telemetryLines);
        appendSection(details, DEVICES_SECTION, deviceLines);

        StringBuilder text = new StringBuilder("📬 Сводка уведомлений: событий " + total + "\n" + summary);
        int included = 0;
        for (String item : lines) {
            String line = "\n• " + item;
            if (text.length() + line.length() > MAX_TELEGRAM_CHARS - 40) break;
            text.append(line);
            included++;
        }
        if (included < lines.size()) text.append("\n…и ещё строк: ").append(lines.size() - included);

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

    private record GroupKey(UUID deviceId, short type, boolean above, BigDecimal bound) {}

    private static GroupKey groupKey(Notification n) {
        if (n.type() != NotificationType.TELEMETRY_ALERT || n.deviceId() == null) return null;
        try {
            short type = Short.parseShort(n.details().get("Тип телеметрии"));
            BigDecimal value = new BigDecimal(n.details().get("Показание"));
            String upper = n.details().get("Верхняя граница нормы");
            String lower = n.details().get("Нижняя граница нормы");
            if (upper != null && value.compareTo(new BigDecimal(upper)) > 0)
                return new GroupKey(n.deviceId(), type, true, new BigDecimal(upper).stripTrailingZeros());
            if (lower != null && value.compareTo(new BigDecimal(lower)) < 0)
                return new GroupKey(n.deviceId(), type, false, new BigDecimal(lower).stripTrailingZeros());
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
        return (first.deviceName().isBlank() ? key.deviceId().toString() : first.deviceName())
                + ": " + name + " с " + WHEN.withZone(zone).format(first.time())
                + " до " + WHEN.withZone(zone).format(last.time())
                + (key.above() ? " превышала норму" : " была ниже нормы")
                + " в среднем на " + difference.toPlainString() + unit
                + " (по событиям: " + events.size() + "; граница: " + key.bound().toPlainString() + unit + ").";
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


