package com.iotplatform.notification.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.iotplatform.notification.exception.ValidationException;
import com.iotplatform.notification.model.Device;
import com.iotplatform.notification.model.Reading;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/** Общая обработка событий HTTP и RabbitMQ. */
public final class EventHandler {
    private EventHandler() {}

    public static void handle(String type, JsonNode n, NotificationService service) {
        if (n == null || !n.isObject()) throw new IllegalArgumentException("Event payload must be an object");
        if (type.equals("device-registered")) {
            service.notifyRegistered(device(n));
        } else if (type.equals("user-registered")) {
            UUID userId = uuid(n, "userId");
            if (userId == null) throw new IllegalArgumentException("userId обязателен");
            service.notifyUserRegistered(userId, text(n, "username"));
        } else if (type.equals("battery-low")) {
            UUID deviceId = uuid(n, "deviceId");
            Double level = number(n, "batteryLevel");
            if (deviceId == null || level == null) throw new IllegalArgumentException("deviceId и batteryLevel обязательны");
            service.batteryLow(deviceId, level.intValue(), integer(n, "belowBy"), integer(n, "lowerBound"));
        } else if (type.equals("telemetry-alert")) {
            service.telemetryAlert(reading(n), number(n, "deviation"), number(n, "lowerBound"), number(n, "upperBound"));
        } else throw new IllegalArgumentException("Unknown event type: " + type);
    }

    // ---- разбор JSON вручную: так проще и не нужны лишние модули Jackson ----

    private static Device device(JsonNode n) {
        UUID id = uuid(n, "deviceId");
        if (id == null) throw new IllegalArgumentException("deviceId обязателен");
        String last = text(n, "lastDataTime");
        return new Device(id, uuid(n, "userId"), text(n, "name"), text(n, "manufacturer"),
                n.hasNonNull("batteryLevel") ? Integer.valueOf(n.get("batteryLevel").asInt()) : null,
                "ON".equalsIgnoreCase(text(n, "state")), text(n, "geolocation"),
                last == null ? null : Instant.parse(last));
    }

    private static Reading reading(JsonNode n) {
        UUID id = uuid(n, "deviceId");
        if (id == null) throw new IllegalArgumentException("deviceId обязателен");
        String time = text(n, "time");
        return new Reading(id, time == null ? Instant.now() : Instant.parse(time),
                n.hasNonNull("telemetryType") ? Short.valueOf(n.get("telemetryType").shortValue()) : null,
                number(n, "value"));
    }

    private static String text(JsonNode n, String field) {
        return n.hasNonNull(field) ? n.get(field).asText() : null;
    }

    private static UUID uuid(JsonNode n, String field) {
        String t = text(n, field);
        return t == null ? null : UUID.fromString(t);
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

}
