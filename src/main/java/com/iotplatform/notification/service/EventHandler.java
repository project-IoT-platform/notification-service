package com.iotplatform.notification.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.iotplatform.notification.channel.Dispatcher;
import com.iotplatform.notification.data.EventDeliveryStore;
import com.iotplatform.notification.exception.ValidationException;
import com.iotplatform.notification.model.Device;
import com.iotplatform.notification.model.Notification;
import com.iotplatform.notification.model.Reading;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Общая обработка событий HTTP и RabbitMQ. */
public final class EventHandler {
    private EventHandler() {}

    public static void handle(String type, JsonNode payload, NotificationService service) {
        service.sendEvent(notification(type, payload, service));
    }

    public static List<Dispatcher.EventResult> handle(UUID event, String type, JsonNode payload,
            NotificationService service, Dispatcher dispatcher, EventDeliveryStore store) {
        if ("password-reset-requested".equals(type)) {
            if (payload == null || !payload.isObject() || payload.size() != 1) {
                throw new IllegalArgumentException("Invalid password recovery payload");
            }
            return dispatcher.deliverPasswordReset(event, requiredId(payload, "requestId"), store);
        }
        return dispatcher.deliverEvent(event, notification(type, payload, service), store);
    }

    private static Notification notification(String type, JsonNode n, NotificationService service) {
        if (n == null || !n.isObject()) throw new IllegalArgumentException("Event payload must be an object");
        return switch (type) {
            case "device-pending" -> new Notification(com.iotplatform.notification.model.NotificationType.DEVICE_PENDING,requiredId(n,"userId"),null,null,Instant.now(),"Подтвердите заявку в личном кабинете.",Map.of("Аппаратный ID",text(n,"hardwareId")),"👋 Обнаружено новое устройство!\n🆔 Аппаратный ID: "+text(n,"hardwareId")+"\n⏳ Ожидает подтверждения\n🖥️ Подтвердите заявку в личном кабинете.");
            case "device-registered" -> service.deviceRegistered(device(n));
            case "device-status-requested" -> service.deviceStatusRequested(requiredId(n, "deviceId"));
            case "user-registered" -> service.userRegistered(requiredId(n, "userId"), text(n, "username"));
            case "battery-low" -> {
                Integer level = integer(n, "batteryLevel", 0, 100);
                if (level == null) throw invalid("batteryLevel");
                yield service.lowBattery(requiredId(n, "deviceId"), level,
                        integer(n, "belowBy", 0, 100), integer(n, "lowerBound", 0, 100));
            }
            case "telemetry-alert" -> {
                Notification base = service.outOfRange(reading(n), number(n, "deviation"), number(n, "lowerBound"), number(n, "upperBound"));
                if (base == null || !n.hasNonNull("episodeId")) yield base;
                var details = new java.util.LinkedHashMap<>(base.details());
                details.put("episodeId", requiredId(n,"episodeId").toString());
                details.put("Норма", Double.toString(number(n,"norm")));
                details.put("Условие нормы", text(n,"operator"));
                yield new Notification(base.type(),base.userId(),base.deviceId(),base.deviceName(),base.time(),base.description(),details,base.telegramText()+"\n🎯 Условие нормы: "+text(n,"operator")+" "+number(n,"norm")+com.iotplatform.notification.model.Notifications.unit(reading(n).telemetryType()));
            }
            default -> throw new IllegalArgumentException("Unknown event type");
        };
    }

    private static Device device(JsonNode n) {
        String last = text(n, "lastDataTime");
        return new Device(requiredId(n, "deviceId"), uuid(n, "userId"), text(n, "name"),
                text(n, "manufacturer"), integer(n, "batteryLevel", 0, 100),
                "ON".equalsIgnoreCase(text(n, "state")), text(n, "geolocation"),
                last == null ? null : Instant.parse(last));
    }

    private static Reading reading(JsonNode n) {
        String time = text(n, "time");
        Integer type = integer(n, "telemetryType", Short.MIN_VALUE, Short.MAX_VALUE);
        return new Reading(requiredId(n, "deviceId"), time == null ? Instant.now() : Instant.parse(time),
                type == null ? null : type.shortValue(), number(n, "value"));
    }

    private static String text(JsonNode n, String field) {
        if (!n.hasNonNull(field)) return null;
        if (!n.get(field).isTextual()) throw invalid(field);
        return n.get(field).textValue();
    }

    private static UUID uuid(JsonNode n, String field) {
        String value = text(n, field);
        if (value == null) return null;
        UUID id = UUID.fromString(value);
        if (!id.toString().equalsIgnoreCase(value)) throw invalid(field);
        return id;
    }

    private static UUID requiredId(JsonNode n, String field) {
        UUID id = uuid(n, field);
        if (id == null) throw invalid(field);
        return id;
    }

    private static Double number(JsonNode n, String field) {
        if (!n.hasNonNull(field)) return null;
        JsonNode value = n.get(field);
        if (!value.isNumber() || !Double.isFinite(value.doubleValue())) throw invalid(field);
        return value.doubleValue();
    }

    private static Integer integer(JsonNode n, String field, int min, int max) {
        if (!n.hasNonNull(field)) return null;
        JsonNode value = n.get(field);
        if (!value.isIntegralNumber() || !value.canConvertToInt()
                || value.intValue() < min || value.intValue() > max) throw invalid(field);
        return value.intValue();
    }

    private static ValidationException invalid(String field) {
        return new ValidationException(Map.of(field, "недопустимое значение"));
    }
}
