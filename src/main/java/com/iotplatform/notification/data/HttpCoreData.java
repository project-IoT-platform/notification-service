package com.iotplatform.notification.data;

import com.fasterxml.jackson.databind.JsonNode;
import com.iotplatform.notification.client.CoreClient;
import com.iotplatform.notification.model.*;

import java.time.Instant;
import java.util.*;

public final class HttpCoreData
        implements ChatLinks, DeliveryStore, DeviceLimits, PlatformData, NormRules, SettingsStore, EventDeliveryStore {
    private final CoreClient core;

    public HttpCoreData(CoreClient core) {
        this.core = Objects.requireNonNull(core);
    }

    // ChatLinks
    public Optional<UUID> findUserId(long chatId) {
        var n = core.find("/telegram/chats/" + chatId);
        return n == null ? Optional.empty() : Optional.of(UUID.fromString(string(n, "userId")));
    }

    public Optional<Long> findChatId(UUID userId) {
        var n = core.find("/telegram/users/" + userId);
        return n == null ? Optional.empty() : Optional.of(longValue(n, "chatId"));
    }

    public void save(long chatId, UUID userId) {
        core.write("PUT", "/telegram/chats/" + chatId, Map.of("userId", userId));
    }

    public void delete(long chatId) {
        core.write("DELETE", "/telegram/chats/" + chatId, null);
    }

    // DeliveryStore
    public int intervalSeconds(UUID userId, String channel) {
        return intervals(userId).getOrDefault(channel, 0);
    }

    public Map<String, Integer> intervals(UUID userId) {
        var n = core.read("/preferences/" + userId);
        return Map.of("email", integer(n, "email"), "telegram", integer(n, "telegram"));
    }

    public void saveIntervals(UUID userId, Integer email, Integer telegram) {
        Map<String, Integer> m = new HashMap<>();
        if (email != null) m.put("email", email);
        if (telegram != null) m.put("telegram", telegram);
        if (!m.isEmpty()) core.write("PUT", "/preferences/" + userId, m);
    }

    public void enqueue(String channel, Notification n) {
        core.write("POST", "/buffer", bufferBody(channel, n));
    }

    @Override
    public Claim claim(UUID event, String channel) {
        var reply = core.write("POST", eventPath(event, channel, "claim"), null);
        State state = State.valueOf(string(reply, "state"));
        return switch (state) {
            case ACQUIRED -> new Claim(state, UUID.fromString(string(reply, "claimToken")),
                    Instant.parse(string(reply, "leaseUntil")));
            case BUSY -> new Claim(state, null, Instant.parse(string(reply, "leaseUntil")));
            case COMPLETED -> new Claim(state, null, null);
        };
    }

    @Override
    public void complete(UUID event, String channel, UUID token, Outcome outcome) {
        core.write("POST", eventPath(event, channel, "complete"), Map.of("claimToken", token, "outcome", outcome));
    }

    @Override
    public void release(UUID event, String channel, UUID token) {
        core.write("POST", eventPath(event, channel, "release"), Map.of("claimToken", token));
    }

    @Override
    public void buffer(UUID event, String channel, UUID token, Notification n) {
        var body = bufferBody(channel, n);
        body.put("eventId", event);
        body.put("claimToken", token);
        core.write("POST", eventPath(event, channel, "buffer"), body);
    }

    @Override
    public Optional<ResetMail> passwordReset(UUID requestId) {
        var reply = core.find("/password-recoveries/" + requestId);
        if (reply == null) return Optional.empty();
        return Optional.of(new ResetMail(string(reply, "email"), string(reply, "resetLink"),
                Instant.parse(string(reply, "expiresAt"))));
    }

    @Override
    public void erasePasswordReset(UUID requestId) {
        core.write("DELETE", "/password-recoveries/" + requestId, null);
    }

    private static String eventPath(UUID event, String channel, String operation) {
        return "/events/" + event + "/" + channel + "/" + operation;
    }

    private static Map<String, Object> bufferBody(String channel, Notification n) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("channel", channel);
        m.put("type", n.type().name());
        m.put("userId", n.userId());
        m.put("deviceId", n.deviceId());
        m.put("deviceName", n.deviceName());
        m.put("time", n.time().toString());
        m.put("description", n.description());
        m.put("details", n.details());
        m.put("telegramText", n.telegramText());
        return m;
    }

    public List<Group> pendingGroups() {
        List<Group> out = new ArrayList<>();
        for (var n : array(core.read("/buffer/groups")))
            out.add(
                    new Group(
                            UUID.fromString(string(n, "userId")),
                            string(n, "channel"),
                            Instant.parse(string(n, "oldest")),
                            integer(n, "count")));
        return out;
    }

    public List<Buffered> pending(UUID userId, String channel, int limit) {
        if (!Set.of("email", "telegram").contains(channel))
            throw new IllegalArgumentException("Unknown channel");
        List<Buffered> out = new ArrayList<>();
        for (var n :
                array(
                        core.read(
                                "/buffer?userId="
                                        + userId
                                        + "&channel="
                                        + channel
                                        + "&limit="
                                        + limit))) {
            Map<String, String> details = new LinkedHashMap<>();
            var fields = field(n, "details");
            if (!fields.isObject()) throw new IllegalStateException("Invalid details");
            fields.properties().iterator()
                    .forEachRemaining(
                            e -> {
                                if (!e.getValue().isTextual())
                                    throw new IllegalStateException("Invalid detail");
                                details.put(e.getKey(), e.getValue().textValue());
                            });
            var notification =
                    new Notification(
                            NotificationType.valueOf(string(n, "type")),
                            userId,
                            uuid(n, "deviceId"),
                            nullable(n, "deviceName"),
                            Instant.parse(string(n, "time")),
                            nullable(n, "description"),
                            details,
                            string(n, "telegramText"));
            out.add(new Buffered(longValue(n, "id"), notification));
        }
        return out;
    }

    public void delete(Collection<Long> ids) {
        if (!ids.isEmpty()) core.write("DELETE", "/buffer", Map.of("ids", ids));
    }

    public void purgeOlderThan(Instant cutoff) {
        core.write("DELETE", "/buffer/expired?cutoff=" + cutoff, null);
    }

    // DeviceLimits
    @Override
    public Snapshot getLimits(UUID id) {
        JsonNode n = core.get(id, "/limits");
        if (n == null || !n.has("batteryLimit") || !n.path("telemetryLimits").isArray())
            throw new IllegalStateException("Invalid Core limits response");
        List<TelemetryLimit> limits = new ArrayList<>();
        for (JsonNode item : n.get("telemetryLimits")) {
            JsonNode type = item.path("telemetryType");
            if (!type.isIntegralNumber()
                    || !type.canConvertToInt()
                    || type.intValue() < Short.MIN_VALUE
                    || type.intValue() > Short.MAX_VALUE)
                throw new IllegalStateException("Invalid telemetryType");
            limits.add(
                    new TelemetryLimit(
                            type.shortValue(),
                            nullableNumber(item, "lowerBound"),
                            nullableNumber(item, "upperBound")));
        }
        JsonNode battery = n.get("batteryLimit");
        if (!battery.isNull()
                && (!battery.isIntegralNumber()
                || !battery.canConvertToInt()
                || battery.intValue() < 0
                || battery.intValue() > 100))
            throw new IllegalStateException("Invalid batteryLimit");
        return new Snapshot(battery.isNull() ? null : battery.intValue(), List.copyOf(limits));
    }

    private static Double nullableNumber(JsonNode n, String field) {
        if (!n.hasNonNull(field)) return null;
        if (!n.get(field).isNumber() || !Double.isFinite(n.get(field).doubleValue()))
            throw new IllegalStateException("Invalid " + field);
        return n.get(field).doubleValue();
    }

    @Override
    public void replaceLimits(UUID id, Integer battery, List<TelemetryLimit> telemetry) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("batteryLimit", battery);
        if (telemetry != null) body.put("telemetryLimits", telemetry);
        core.put(id, "/limits", body);
    }

    // PlatformData
    public Optional<Device> findDevice(UUID id) {
        var n = core.find("/devices/" + id);
        if (n == null) return Optional.empty();
        return Optional.of(
                new Device(
                        UUID.fromString(string(n, "deviceId")),
                        uuid(n, "userId"),
                        nullable(n, "name"),
                        nullable(n, "manufacturer"),
                        field(n, "batteryLevel").isNull() ? null : integer(n, "batteryLevel"),
                        enumFlag(n, "state", "ON", "OFF"),
                        nullable(n, "geolocation"),
                        instant(n, "lastDataTime")));
    }

    public Optional<User> findUser(UUID id) {
        var n = core.find("/users/" + id);
        if (n == null) return Optional.empty();
        return Optional.of(
                new User(
                        UUID.fromString(string(n, "id")),
                        nullable(n, "username"),
                        nullable(n, "email"),
                        enumFlag(n, "role", "ADMIN", "GUEST")));
    }

    @Override
    public OptionalDouble averageSince(UUID deviceId, Instant since) {
        var n = core.get(deviceId, "/telemetry/average?since=" + since);
        if (n == null || !n.has("average"))
            throw new IllegalStateException("Invalid Core average response");
        var average = n.get("average");
        if (average.isNull()) return OptionalDouble.empty();
        if (!average.isNumber() || !Double.isFinite(average.doubleValue()))
            throw new IllegalStateException("Invalid average");
        return OptionalDouble.of(average.doubleValue());
    }

    // NormRules
    @Override
    public Result setNorm(UUID id, short type, NormOperator operator, double value) {
        core.put(id, "/norms/" + type + "/" + operator.name(), Map.of("value", value));
        return Result.SAVED;
    }

    // SettingsStore
    public Settings defaults() {
        return readDefaults(core.read("/settings"));
    }

    public Settings saveDefaults(Number norm, Number deviation) {
        var changes = new LinkedHashMap<String, Number>();
        if (norm != null) changes.put("norm", norm);
        if (deviation != null) changes.put("deviation", deviation);
        return readDefaults(core.write("PUT", "/settings?return=representation", changes));
    }

    private static Settings readDefaults(JsonNode n) {
        return new Settings(number(n, "norm"), number(n, "deviation"));
    }

    // DataJson
    private static JsonNode field(JsonNode n, String key) {
        if (n == null || !n.isObject() || !n.has(key))
            throw new IllegalStateException("Missing Core field: " + key);
        return n.get(key);
    }

    private static String string(JsonNode n, String k) {
        var v = field(n, k);
        if (!v.isTextual()) throw new IllegalStateException("Invalid Core field: " + k);
        return v.textValue();
    }

    private static String nullable(JsonNode n, String k) {
        return field(n, k).isNull() ? null : string(n, k);
    }

    private static UUID uuid(JsonNode n, String k) {
        var v = nullable(n, k);
        return v == null ? null : UUID.fromString(v);
    }

    private static Instant instant(JsonNode n, String k) {
        var v = nullable(n, k);
        return v == null ? null : Instant.parse(v);
    }

    private static int integer(JsonNode n, String k) {
        var v = field(n, k);
        if (!v.isIntegralNumber() || !v.canConvertToInt())
            throw new IllegalStateException("Invalid Core field: " + k);
        return v.intValue();
    }

    private static long longValue(JsonNode n, String k) {
        var v = field(n, k);
        if (!v.isIntegralNumber() || !v.canConvertToLong())
            throw new IllegalStateException("Invalid Core field: " + k);
        return v.longValue();
    }

    private static boolean enumFlag(JsonNode n, String key, String yes, String no) {
        String value = string(n, key);
        if (yes.equals(value)) return true;
        if (no.equals(value)) return false;
        throw new IllegalStateException("Invalid Core field: " + key);
    }

    private static double number(JsonNode n, String k) {
        var v = field(n, k);
        if (!v.isNumber() || !Double.isFinite(v.doubleValue()))
            throw new IllegalStateException("Invalid Core field: " + k);
        return v.doubleValue();
    }

    private static JsonNode array(JsonNode n) {
        if (n == null || !n.isArray()) throw new IllegalStateException("Expected Core array");
        return n;
    }
}
