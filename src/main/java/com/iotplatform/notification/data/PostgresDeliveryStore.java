package com.iotplatform.notification.data;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.iotplatform.notification.db.Db;
import com.iotplatform.notification.model.Notification;
import com.iotplatform.notification.model.NotificationType;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * НОВОЕ: хранение частоты и очереди в PostgreSQL. Таблицы сервис создаёт сам (как notification_defaults).
 * Они ссылаются на users(id) с ON DELETE CASCADE: при удалении аккаунта настройки и очередь удаляются сами.
 * Очередь хранится в БД, а не в памяти, чтобы сводка «раз в сутки» не терялась при перезапуске сервиса.
 */
public class PostgresDeliveryStore implements DeliveryStore {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, String>> STRING_MAP = new TypeReference<>() {};

    private final Db db;

    public PostgresDeliveryStore(Db db) {
        this.db = db;
        db.update("CREATE TABLE IF NOT EXISTS notification_preferences ("
                + "user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE, "
                + "channel TEXT NOT NULL, "
                + "interval_seconds INTEGER NOT NULL CHECK (interval_seconds >= 0), "
                + "PRIMARY KEY (user_id, channel))");
        db.update("CREATE TABLE IF NOT EXISTS notification_buffer ("
                + "id BIGSERIAL PRIMARY KEY, "
                + "user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE, "
                + "channel TEXT NOT NULL, "
                + "created_at TIMESTAMPTZ NOT NULL DEFAULT now(), "
                + "type TEXT NOT NULL, "
                + "device_id UUID, "
                + "device_name TEXT, "
                + "event_time TIMESTAMPTZ NOT NULL, "
                + "description TEXT, "
                + "details TEXT NOT NULL, "
                + "telegram_text TEXT NOT NULL)");
        db.update("CREATE INDEX IF NOT EXISTS notification_buffer_group_idx "
                + "ON notification_buffer (user_id, channel, created_at)");
    }

    @Override
    public int intervalSeconds(UUID userId, String channel) {
        List<Integer> rows = db.query(
                "SELECT interval_seconds FROM notification_preferences WHERE user_id = ? AND channel = ?",
                rs -> rs.getInt("interval_seconds"), userId, channel);
        return rows.isEmpty() ? 0 : rows.get(0);
    }

    @Override
    public Map<String, Integer> intervals(UUID userId) {
        Map<String, Integer> out = new HashMap<>();
        out.put("email", 0);
        out.put("telegram", 0);
        List<Object[]> rows = db.query(
                "SELECT channel, interval_seconds FROM notification_preferences WHERE user_id = ?",
                rs -> new Object[]{rs.getString("channel"), rs.getInt("interval_seconds")}, userId);
        for (Object[] r : rows) out.put((String) r[0], (Integer) r[1]);
        return out;
    }

    @Override
    public void saveInterval(UUID userId, String channel, int seconds) {
        db.update("INSERT INTO notification_preferences (user_id, channel, interval_seconds) VALUES (?, ?, ?) "
                        + "ON CONFLICT (user_id, channel) DO UPDATE SET interval_seconds = EXCLUDED.interval_seconds",
                userId, channel, seconds);
    }

    @Override
    public void enqueue(String channel, Notification n) {
        String details;
        try {
            details = MAPPER.writeValueAsString(n.details());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("не удалось сохранить детали уведомления", e);
        }
        db.update("INSERT INTO notification_buffer "
                        + "(user_id, channel, type, device_id, device_name, event_time, description, details, telegram_text) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                n.userId(), channel, n.type().name(), n.deviceId(), n.deviceName(),
                n.time().atOffset(ZoneOffset.UTC),   // драйвер PostgreSQL не принимает Instant
                n.description(), details, n.telegramText());
    }

    @Override
    public List<Group> pendingGroups() {
        return db.query("SELECT user_id, channel, MIN(created_at) AS oldest, COUNT(*) AS cnt "
                        + "FROM notification_buffer GROUP BY user_id, channel",
                rs -> new Group(rs.getObject("user_id", UUID.class), rs.getString("channel"),
                        rs.getObject("oldest", OffsetDateTime.class).toInstant(), rs.getInt("cnt")));
    }

    @Override
    public List<Buffered> pending(UUID userId, String channel, int limit) {
        return db.query("SELECT id, type, device_id, device_name, event_time, description, details, telegram_text "
                        + "FROM notification_buffer WHERE user_id = ? AND channel = ? "
                        + "ORDER BY created_at, id LIMIT ?",
                rs -> {
                    Map<String, String> details;
                    try {
                        details = MAPPER.readValue(rs.getString("details"), STRING_MAP);
                    } catch (JsonProcessingException e) {
                        details = Map.of();   // испорченные детали не должны блокировать всю сводку
                    }
                    Notification n = new Notification(
                            NotificationType.valueOf(rs.getString("type")), userId,
                            rs.getObject("device_id", UUID.class), rs.getString("device_name"),
                            rs.getObject("event_time", OffsetDateTime.class).toInstant(),
                            rs.getString("description"), details, rs.getString("telegram_text"));
                    return new Buffered(rs.getLong("id"), n);
                }, userId, channel, limit);
    }

    @Override
    public void delete(Collection<Long> ids) {
        if (ids.isEmpty()) return;
        String marks = String.join(", ", ids.stream().map(i -> "?").toList());
        db.update("DELETE FROM notification_buffer WHERE id IN (" + marks + ")", ids.toArray());
    }

    @Override
    public void purgeOlderThan(Instant cutoff) {
        db.update("DELETE FROM notification_buffer WHERE created_at < ?", cutoff.atOffset(ZoneOffset.UTC));
    }
}