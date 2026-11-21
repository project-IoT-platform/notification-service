package com.iotplatform.notification.model;

import java.time.Instant;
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
 * НОВОЕ: собирает одно общее уведомление (сводку) из накопленных событий разных устройств.
 * Результат — обычный Notification типа DIGEST, поэтому EmailChannel / EmailRenderer / TelegramChannel
 * отправляют его как любое другое, без изменений.
 */
public final class Digests {
    private Digests() {}

    /** Сколько событий показываем строками в письме; остальные сворачиваются в «и ещё N». */
    static final int MAX_EMAIL_ROWS = 50;
    /** Лимит Telegram на сообщение — 4096 символов; оставляем запас. */
    static final int MAX_TELEGRAM_CHARS = 3800;
    private static final int MAX_VALUE_CHARS = 160;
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

        // строки письма: ключи в Map должны быть уникальны, поэтому ключ начинается с номера
        Map<String, String> details = new LinkedHashMap<>();
        int shown = Math.min(total, MAX_EMAIL_ROWS);
        for (int i = 0; i < shown; i++) {
            Notification n = sorted.get(i);
            String key = (i + 1) + ". " + WHEN.withZone(zone).format(n.time())
                    + (n.deviceName().isBlank() ? "" : " · " + n.deviceName());
            details.put(key, cut(n.type().title() + ": " + oneLine(n), MAX_VALUE_CHARS));
        }
        if (total > shown) details.put("…", "и ещё " + (total - shown));

        // текст для Telegram (он же текстовая часть письма)
        StringBuilder text = new StringBuilder("📬 Сводка уведомлений: событий " + total + "\n" + summary);
        int included = 0;
        for (Notification n : sorted) {
            String line = "\n• " + WHEN.withZone(zone).format(n.time())
                    + (n.deviceName().isBlank() ? " " : " " + n.deviceName() + ": ")
                    + n.type().title() + " — " + oneLine(n);
            if (text.length() + line.length() > MAX_TELEGRAM_CHARS) break;
            text.append(line);
            included++;
        }
        if (included < total) text.append("\n…и ещё ").append(total - included);

        return new Notification(NotificationType.DIGEST, userId, null, null, now,
                description, details, text.toString());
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

    private static String cut(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max - 1) + "…";
    }
}
