package com.iotplatform.notification.broker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.iotplatform.notification.Main;
import com.iotplatform.notification.channel.Channel;
import com.iotplatform.notification.channel.Dispatcher;
import com.iotplatform.notification.channel.EmailChannel;
import com.iotplatform.notification.config.Config;
import com.iotplatform.notification.email.EmailRenderer;
import com.iotplatform.notification.email.EmailSender;
import com.iotplatform.notification.client.CoreClient;
import com.iotplatform.notification.data.HttpCoreData;
import com.iotplatform.notification.exception.DeliveryException;
import com.iotplatform.notification.fake.Fakes;
import com.iotplatform.notification.model.Notification;
import com.iotplatform.notification.model.NotificationType;
import com.iotplatform.notification.service.NotificationService;
import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import com.rabbitmq.client.Delivery;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.Stream;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

@Execution(ExecutionMode.SAME_THREAD)
class RabbitMqConsumerIT {
    private static final String EXCHANGE = "iot.events";
    private static final String QUEUE = "notification.events";
    private static final String DLQ = "notification.events.dlq";
    private static final String RETRY_COUNT = "x-notification-retry-count";
    private static final String BUSY_COUNT = "x-notification-busy-count";
    private static final String RETURN_EXCHANGE = "notification.events.retry.return";
    private static final String BATTERY_KEY = "notification.battery-low";
    private static final int FIRST_DELAY = 100;
    private static final int SECOND_DELAY = 200;
    private static final int THIRD_DELAY = 350;
    private static final int BUSY_DELAY = 300;
    private static final RetryTopology TOPOLOGY = new RetryTopology(FIRST_DELAY, SECOND_DELAY, THIRD_DELAY, BUSY_DELAY);
    private static final GenericContainer<?> RABBIT = new GenericContainer<>("rabbitmq:4.1")
            .withEnv("RABBITMQ_DEFAULT_USER", "consumer_it")
            .withEnv("RABBITMQ_DEFAULT_PASS", "consumer_it")
            .withExposedPorts(5672)
            .waitingFor(Wait.forLogMessage(".*Server startup complete.*\\n", 1));
    private static final ObjectMapper JSON = new ObjectMapper();
    private static String uri;

    @BeforeAll
    static void startBroker() {
        RABBIT.start();
        uri = "amqp://consumer_it:consumer_it@" + RABBIT.getHost() + ":" + RABBIT.getMappedPort(5672);
    }

    @AfterAll
    static void stopBroker() {
        RABBIT.close();
    }

    @Test
    void queuedDeviceStatusSurvivesConsumerAbsenceAndRetriesWithoutResendingOnReplay() throws Exception {
        try (var core = new TestCore(); var connection = connect(); var publisher = publisher(connection)) {
            UUID event = UUID.randomUUID();
            String payload = "{\"deviceId\":\"" + core.device + "\"}";
            var telegram = new TestChannel("telegram", DeliveryException.Kind.TEMPORARY,
                    1, NotificationType.DEVICE_STATUS);
            assertEquals(0, publisher.queueDeclarePassive(QUEUE).getConsumerCount());
            publish(publisher, event, "device-status-requested", payload);

            try (var consumer = startConsumer(core, List.of(telegram))) {
                assertEquals("DELIVERED", core.completed(new Destination(event, "telegram")).get(15, TimeUnit.SECONDS));
                publish(publisher, event, "device-status-requested", payload);
                assertProcessed(publisher, core, List.of(telegram));
                assertEquals(2, telegram.attempted.stream().filter(type -> type == NotificationType.DEVICE_STATUS).count());
                assertNull(publisher.basicGet(DLQ, true));
            }
        }
    }

    @Test
    void recoveryFetchesLinkOnlyForAnAcquiredEmailAndErasesAfterSuccessfulDelivery() throws Exception {
        try (var core = new TestCore(); var connection = connect(); var publisher = publisher(connection)) {
            UUID request = UUID.randomUUID();
            UUID event = UUID.randomUUID();
            String payload = "{\"requestId\":\"" + request + "\"}";
            core.passwordRequest = request;
            String link = "http://127.0.0.1:3001/#reset=" + "a".repeat(43);
            core.passwordLink.set(link);
            var mails = new CopyOnWriteArrayList<String>();
            var smtp = new EmailSender() {
                @Override public boolean isConfigured() { return true; }
                @Override
                public void send(String address, String subject, String html, String text) throws DeliveryException {
                    if (mails.isEmpty()) {
                        mails.add(text);
                        throw new DeliveryException("retry test", null, DeliveryException.Kind.TEMPORARY);
                    }
                    mails.add(text);
                }
            };
            var email = new EmailChannel(smtp, new EmailRenderer(Config.fromMap(Map.of())), core.data());
            var telegram = new TestChannel("telegram", null);
            List<Channel> channels = List.of(email, telegram);
            try (var consumer = startConsumer(core, channels)) {
                publish(publisher, event, "password-reset-requested", payload);
                assertEquals("DELIVERED", core.completed(new Destination(event, "email")).get(15, TimeUnit.SECONDS));
                core.erased.get(15, TimeUnit.SECONDS);
                assertEquals(2, mails.size());
                assertEquals(mails.get(0), mails.get(1));
                assertTrue(mails.getFirst().contains(link));
                assertTrue(telegram.attempted.isEmpty());

                publish(publisher, event, "password-reset-requested", payload);
                core.completedClaim(new Destination(event, "email")).get(15, TimeUnit.SECONDS);
                UUID expired = UUID.randomUUID();
                core.passwordExpiry = Instant.now().minusSeconds(1);
                core.passwordLink.set(link);
                publish(publisher, expired, "password-reset-requested", payload);
                assertEquals("SKIPPED", core.completed(new Destination(expired, "email")).get(15, TimeUnit.SECONDS));
                assertEquals(2, mails.size());
                assertNull(publisher.basicGet(DLQ, true));
            }
        }
    }

    @Test
    void failedRecoveryDlqCarriesOnlyOpaqueRequestId() throws Exception {
        try (var core = new TestCore(); var connection = connect(); var publisher = publisher(connection)) {
            UUID request = UUID.randomUUID();
            UUID event = UUID.randomUUID();
            String link = "http://127.0.0.1:3001/#reset=" + "b".repeat(43);
            core.passwordRequest = request;
            core.passwordLink.set(link);
            var smtp = new EmailSender() {
                @Override public boolean isConfigured() { return true; }
                @Override
                public void send(String address, String subject, String html, String text) throws DeliveryException {
                    throw new DeliveryException("rejected test mail " + text);
                }
            };
            var email = new EmailChannel(smtp, new EmailRenderer(Config.fromMap(Map.of())), core.data());
            try (var consumer = startConsumer(core, List.of(email))) {
                publish(publisher, event, "password-reset-requested", JSON.writeValueAsString(Map.of("requestId", request)));
                Delivery dead = expectDeadLetter(publisher, event, "password-reset-requested", "PERMANENT");
                assertEquals(JSON.valueToTree(Map.of("requestId", request)), JSON.readTree(dead.getBody()).required("payload"));
                assertFalse(new String(dead.getBody(), UTF_8).contains(link));
                assertFalse(dead.getProperties().getHeaders().toString().contains(link));
                assertEquals(link, core.passwordLink.get(), "failed delivery must retain current recovery material");
            }
        }
    }

    @Test
    void temporaryFailureReturnsThroughRetryWithoutManualReplay() throws Exception {
        try (var core = new TestCore(); var connection = connect(); var publisher = publisher(connection)) {
            var event = UUID.randomUUID();
            var email = new TestChannel("email", DeliveryException.Kind.TEMPORARY);
            try (var consumer = startConsumer(core, List.of(email))) {
                var completed = core.completed(new Destination(event, "email"));
                publish(publisher, event, "battery-low", core.batteryPayload("10"));
                assertEquals("DELIVERED", completed.get(12, TimeUnit.SECONDS));
                assertEquals(2, email.lowBatteryAttempts());
                assertDelay(email, 0, FIRST_DELAY);
                assertNull(publisher.basicGet(DLQ, true));
            }
        }
    }

    @Test
    void acceptsAllFourV1EventsFromTheDurableQueue() throws Exception {
        try (var core = new TestCore(); var connection = connect(); var publisher = publisher(connection)) {
            var delivered = new CountDownLatch(4);
            var channel = new Fakes.RecordingChannel() {
                @Override
                public String name() { return "email"; }

                @Override
                public Status send(Notification notification) {
                    Status status = super.send(notification);
                    delivered.countDown();
                    return status;
                }
            };
            publish(publisher, UUID.randomUUID(), "user-registered", core.userPayload());
            publish(publisher, UUID.randomUUID(), "device-registered", core.devicePayload());
            publish(publisher, UUID.randomUUID(), "battery-low", core.batteryPayload("10"));
            var telemetry = UUID.randomUUID();
            var telemetryProcessed = core.completed(new Destination(telemetry, "email"));
            publish(publisher, telemetry, "telemetry-alert", """
                    {"deviceId":"%s","time":"2026-11-26T00:00:00Z","telemetryType":1,"value":35,
                     "deviation":null,"lowerBound":null,"upperBound":null}
                    """.formatted(core.device));
            try (var consumer = startConsumer(core, List.of(channel))) {
                assertTrue(delivered.await(15, TimeUnit.SECONDS), "Timed out waiting for all four notifications");
                assertEquals("DELIVERED", telemetryProcessed.get(15, TimeUnit.SECONDS));
                assertEquals(List.of(NotificationType.USER_REGISTERED, NotificationType.DEVICE_REGISTERED,
                                NotificationType.LOW_BATTERY, NotificationType.TELEMETRY_ALERT),
                        channel.sent.stream().map(Notification::type).toList());
                assertTrue(channel.sent.stream().allMatch(n -> core.owner.equals(n.userId())));
                assertNull(publisher.basicGet(DLQ, true));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"email", "telegram"})
    void retriesOnlyTheFailedChannelAfterRestart(String failedChannel) throws Exception {
        try (var core = new TestCore(); var connection = connect(); var publisher = publisher(connection)) {
            var event = UUID.randomUUID();
            var email = new TestChannel("email", failedChannel.equals("email") ? DeliveryException.Kind.TEMPORARY : null);
            var telegram = new TestChannel("telegram", failedChannel.equals("telegram") ? DeliveryException.Kind.TEMPORARY : null);
            try (var consumer = startConsumer(core, List.of(email, telegram))) {
                // Keep the confirmed retry pending while the first NS instance stops.
                publisher.queueUnbind(QUEUE, RETURN_EXCHANGE, BATTERY_KEY);
                var successful = new Destination(event, failedChannel.equals("email") ? "telegram" : "email");
                var delivered = core.completed(successful);
                publish(publisher, event, "battery-low", core.batteryPayload("10"));
                assertEquals("DELIVERED", delivered.get(15, TimeUnit.SECONDS));
                assertProcessed(publisher, core, List.of(email, telegram));
                assertEquals(1, email.lowBatteryAttempts());
                assertEquals(1, telegram.lowBatteryAttempts());
                assertFalse(core.outcomes.containsKey(new Destination(event, failedChannel)));
            }

            var restartedEmail = new TestChannel("email", null);
            var restartedTelegram = new TestChannel("telegram", null);
            var restartedChannels = List.<Channel>of(restartedEmail, restartedTelegram);
            try (var restarted = startConsumer(core, restartedChannels)) {
                assertEquals("DELIVERED", core.completed(new Destination(event, failedChannel)).get(15, TimeUnit.SECONDS));
                assertProcessed(publisher, core, restartedChannels);
                assertEquals(failedChannel.equals("email") ? 1 : 0, restartedEmail.lowBatteryAttempts());
                assertEquals(failedChannel.equals("telegram") ? 1 : 0, restartedTelegram.lowBatteryAttempts());
                assertEquals("DELIVERED", core.outcomes.get(new Destination(event, "email")));
                assertEquals("DELIVERED", core.outcomes.get(new Destination(event, "telegram")));
                assertNull(publisher.basicGet(DLQ, true));
            }
        }
    }

    @Test
    void retryBudgetSurvivesRestartAndStopsAfterThreeDelays() throws Exception {
        try (var core = new TestCore(); var connection = connect(); var publisher = publisher(connection)) {
            var event = UUID.randomUUID();
            var email = new TestChannel("email", DeliveryException.Kind.TEMPORARY);
            try (var consumer = startConsumer(core, List.of(email))) {
                publisher.queueUnbind(QUEUE, RETURN_EXCHANGE, BATTERY_KEY);
                publish(publisher, event, "battery-low", core.batteryPayload("10"));
                assertProcessed(publisher, core, List.of(email));
                assertEquals(1, email.lowBatteryAttempts());
            }

            var stillFailing = new TestChannel("email", DeliveryException.Kind.TEMPORARY, 5);
            try (var consumer = startConsumer(core, List.of(stillFailing))) {
                var dead = expectDeadLetter(publisher, event, "battery-low", "TEMPORARY");
                assertEquals(3, dead.getProperties().getHeaders().get(RETRY_COUNT));
                assertEquals(0, dead.getProperties().getHeaders().get(BUSY_COUNT));
                assertEquals(3, stillFailing.lowBatteryAttempts());
                assertDelay(stillFailing, 0, SECOND_DELAY);
                assertDelay(stillFailing, 1, THIRD_DELAY);
                assertProcessed(publisher, core, List.of(stillFailing));
                assertEquals(3, stillFailing.lowBatteryAttempts());
                assertNull(publisher.basicGet(DLQ, true));
            }
        }
    }

    @Test
    void bufferResponseLossDoesNotSendDirectlyOrInsertAgainOnAutomaticRetry() throws Exception {
        try (var core = new TestCore(); var connection = connect(); var publisher = publisher(connection)) {
            var event = UUID.randomUUID();
            var email = new TestChannel("email", null);
            var channels = List.<Channel>of(email);
            var destination = new Destination(event, "email");
            var retried = core.completedClaim(destination);
            core.bufferEmail = true;
            core.dropNextBufferResponse.set(true);
            try (var consumer = startConsumer(core, channels)) {
                publish(publisher, event, "battery-low", core.batteryPayload("10"));
                retried.get(15, TimeUnit.SECONDS);
                assertProcessed(publisher, core, channels);
                assertEquals(List.of(destination), core.buffered);
                assertEquals(0, email.lowBatteryAttempts());
                assertNull(publisher.basicGet(DLQ, true));
            }
        }
    }

    @Test
    void busyClaimGetsDiagnosticDeadLetterAfterTwoWaitsAndOtherChannelCompletes() throws Exception {
        try (var core = new TestCore(); var connection = connect(); var publisher = publisher(connection)) {
            var event = UUID.randomUUID();
            var email = new TestChannel("email", null);
            var telegram = new TestChannel("telegram", null);
            core.claims.put(new Destination(event, "email"), UUID.randomUUID());
            try (var consumer = startConsumer(core, List.of(email, telegram))) {
                publish(publisher, event, "battery-low", core.batteryPayload("10"));
                var dead = expectDeadLetter(publisher, event, "battery-low", "BUSY");
                assertEquals(2, dead.getProperties().getHeaders().get(BUSY_COUNT));
                assertEquals(0, dead.getProperties().getHeaders().get(RETRY_COUNT));
                assertEquals(0, email.lowBatteryAttempts());
                assertEquals(1, telegram.lowBatteryAttempts());
                assertEquals("DELIVERED", core.outcomes.get(new Destination(event, "telegram")));
            }
        }
    }

    @Test
    void busyClaimExpiresBeforeRetryingWithoutUsingNormalBudget() throws Exception {
        try (var core = new TestCore(); var connection = connect(); var publisher = publisher(connection)) {
            var event = UUID.randomUUID();
            var destination = new Destination(event, "email");
            var email = new TestChannel("email", DeliveryException.Kind.TEMPORARY, 5);
            core.claims.put(destination, UUID.randomUUID());
            try (var consumer = startConsumer(core, List.of(email))) {
                // Set a lease whose clock starts when the first claim reaches Core.
                core.expiringClaims.put(destination, Instant.MAX);
                publish(publisher, event, "battery-low", core.batteryPayload("10"));
                var dead = expectDeadLetter(publisher, event, "battery-low", "TEMPORARY");
                assertEquals(1, dead.getProperties().getHeaders().get(BUSY_COUNT));
                assertEquals(3, dead.getProperties().getHeaders().get(RETRY_COUNT));
                assertEquals(4, email.lowBatteryAttempts());
            }
        }
    }

    @Test
    void mixedFailureGoesToDlqAndManualReplayUsesOriginalEventId() throws Exception {
        try (var core = new TestCore(); var connection = connect(); var publisher = publisher(connection)) {
            var event = UUID.randomUUID();
            var email = new TestChannel("email", DeliveryException.Kind.PERMANENT);
            var telegram = new TestChannel("telegram", DeliveryException.Kind.TEMPORARY);
            var channels = List.<Channel>of(email, telegram);
            try (var consumer = startConsumer(core, channels)) {
                var payload = core.batteryPayload("10");
                publish(publisher, event, "battery-low", payload);
                var dead = expectDeadLetter(publisher, event, "battery-low", "PERMANENT");
                assertEquals(0, dead.getProperties().getHeaders().get(RETRY_COUNT));
                assertEquals(JSON.readTree(payload), JSON.readTree(dead.getBody()).path("payload"));
                var diagnostic = dead.getProperties().getHeaders().get("x-notification-channels").toString();
                assertTrue(diagnostic.contains("email=PERMANENT"));
                assertTrue(diagnostic.contains("telegram=TEMPORARY"));
                assertEquals(1, email.lowBatteryAttempts());
                assertEquals(1, telegram.lowBatteryAttempts());
                replay(publisher, dead, "battery-low");
                replay(publisher, dead, "battery-low");
                assertProcessed(publisher, core, channels);
                assertEquals("DELIVERED", core.outcomes.get(new Destination(event, "email")));
                assertEquals("DELIVERED", core.outcomes.get(new Destination(event, "telegram")));
                assertEquals(2, email.lowBatteryAttempts());
                assertEquals(2, telegram.lowBatteryAttempts());
                assertNull(publisher.basicGet(DLQ, true));
            }
        }
    }

    @Test
    void permanentFailureGetsDiagnosticDeadLetterAndOtherChannelCompletes() throws Exception {
        try (var core = new TestCore(); var connection = connect(); var publisher = publisher(connection)) {
            var event = UUID.randomUUID();
            var email = new TestChannel("email", DeliveryException.Kind.PERMANENT);
            var telegram = new TestChannel("telegram", null);
            try (var consumer = startConsumer(core, List.of(email, telegram))) {
                publish(publisher, event, "battery-low", core.batteryPayload("10"));
                expectDeadLetter(publisher, event, "battery-low", "PERMANENT");
                assertEquals(1, email.lowBatteryAttempts());
                assertEquals(1, telegram.lowBatteryAttempts());
                assertEquals("DELIVERED", core.outcomes.get(new Destination(event, "telegram")));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"10.5", "101", "2147483648"})
    void invalidIntegerFieldGetsDiagnosticDeadLetterWithoutAnyClaim(String charge) throws Exception {
        try (var core = new TestCore(); var connection = connect(); var publisher = publisher(connection)) {
            var event = UUID.randomUUID();
            var email = new TestChannel("email", null);
            try (var consumer = startConsumer(core, List.of(email))) {
                publish(publisher, event, "battery-low", core.batteryPayload(charge));
                expectDeadLetter(publisher, event, "battery-low", "INVALID");
                assertTrue(email.attempted.isEmpty());
                assertEquals(0, core.claimRequests.get());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"json", "trailing", "type", "version", "routing", "uuid"})
    void malformedEnvelopeGoesDirectlyToDlq(String field) throws Exception {
        try (var core = new TestCore(); var connection = connect(); var publisher = publisher(connection)) {
            var event = UUID.randomUUID();
            var email = new TestChannel("email", null);
            var body = envelope(event, "battery-low", core.batteryPayload("10"));
            String routingKey = BATTERY_KEY;
            switch (field) {
                case "json" -> body = "{";
                case "trailing" -> body += "{}";
                case "type" -> body = body.replace("battery-low", "unknown");
                case "version" -> body = body.replace("\"version\":1", "\"version\":2");
                case "routing" -> routingKey = "notification.device-registered";
                case "uuid" -> body = body.replace(event.toString(), "bad-uuid");
                default -> throw new IllegalArgumentException(field);
            }
            try (var consumer = startConsumer(core, List.of(email))) {
                publish(publisher, event, routingKey, body, Map.of());
                var dead = receiveDeadLetter(publisher, event, routingKey, "INVALID");
                assertEquals(0, dead.getProperties().getHeaders().get(RETRY_COUNT));
                assertArrayEquals(body.getBytes(UTF_8), dead.getBody());
                assertEquals(0, core.claimRequests.get());
                assertTrue(email.attempted.isEmpty());
            }
        }
    }

    @ParameterizedTest
    @MethodSource("invalidCounters")
    void malformedCountersGoDirectlyToDlq(String header, Object value) throws Exception {
        try (var core = new TestCore(); var connection = connect(); var publisher = publisher(connection)) {
            var event = UUID.randomUUID();
            var email = new TestChannel("email", null);
            try (var consumer = startConsumer(core, List.of(email))) {
                var body = envelope(event, "battery-low", core.batteryPayload("10"));
                publish(publisher, event, BATTERY_KEY, body, Map.of(header, value));
                var dead = expectDeadLetter(publisher, event, "battery-low", "INVALID");
                assertArrayEquals(body.getBytes(UTF_8), dead.getBody());
                assertEquals(0, dead.getProperties().getHeaders().get(RETRY_COUNT));
                assertEquals(0, dead.getProperties().getHeaders().get(BUSY_COUNT));
                assertEquals(0, core.claimRequests.get());
                assertTrue(email.attempted.isEmpty());
            }
        }
    }

    private static Stream<Arguments> invalidCounters() {
        return Stream.of(Arguments.of(RETRY_COUNT, 1.5), Arguments.of(RETRY_COUNT, "1"),
                Arguments.of(RETRY_COUNT, -1), Arguments.of(RETRY_COUNT, 4), Arguments.of(RETRY_COUNT, Long.MAX_VALUE),
                Arguments.of(BUSY_COUNT, true), Arguments.of(BUSY_COUNT, -1), Arguments.of(BUSY_COUNT, 3));
    }

    @Test
    void temporaryPreferenceFailureIsNotASkipOrDirectDelivery() throws Exception {
        try (var core = new TestCore(); var connection = connect(); var publisher = publisher(connection)) {
            var event = UUID.randomUUID();
            var email = new TestChannel("email", null);
            core.failPreferences.set(true);
            try (var consumer = startConsumer(core, List.of(email))) {
                publish(publisher, event, "battery-low", core.batteryPayload("10"));
                expectDeadLetter(publisher, event, "battery-low", "TEMPORARY");
                var key = new Destination(event, "email");
                assertFalse(core.outcomes.containsKey(key));
                assertFalse(core.claims.containsKey(key));
                assertEquals(0, email.lowBatteryAttempts());
                assertTrue(core.buffered.isEmpty());
            }
        }
    }

    @Test
    void uncertainExternalSendRetainsItsClaimForReplay() throws Exception {
        try (var core = new TestCore(); var connection = connect(); var publisher = publisher(connection)) {
            UUID event = UUID.randomUUID();
            var email = new TestChannel("email", DeliveryException.Kind.UNCERTAIN);
            var channels = List.<Channel>of(email);
            try (var consumer = startConsumer(core, channels)) {
                publish(publisher, event, "battery-low", core.batteryPayload("10"));
                var dead = expectDeadLetter(publisher, event, "battery-low", "BUSY");
                assertEquals(1, dead.getProperties().getHeaders().get(RETRY_COUNT));
                assertEquals(2, dead.getProperties().getHeaders().get(BUSY_COUNT));
                assertTrue(core.claims.containsKey(new Destination(event, "email")));
                assertFalse(core.outcomes.containsKey(new Destination(event, "email")));
                assertEquals(1, email.lowBatteryAttempts());
            }
        }
    }

    @Test
    void unroutableDlqHandoffReconnectsAndDeliversOriginal() throws Exception {
        try (var core = new TestCore(); var connection = connect(); var publisher = publisher(connection)) {
            var event = UUID.randomUUID();
            var email = new TestChannel("email", DeliveryException.Kind.PERMANENT, 5);
            try (var consumer = startConsumer(core, List.of(email))) {
                publisher.queueDelete(DLQ);
                publish(publisher, event, "battery-low", core.batteryPayload("10"));
                awaitConsumerCount(publisher, 0);
                assertEquals(1, email.lowBatteryAttempts());
                awaitConsumerCount(publisher, 1);
                expectDeadLetter(publisher, event, "battery-low", "PERMANENT");
                assertEquals(2, email.lowBatteryAttempts());
                assertDelay(email, 0, 1000);
            }
        }
    }

    @Test
    void unroutableRetryHandoffReconnectsWithoutLosingTheOriginal() throws Exception {
        try (var core = new TestCore(); var connection = connect(); var publisher = publisher(connection)) {
            var event = UUID.randomUUID();
            var email = new TestChannel("email", DeliveryException.Kind.TEMPORARY, 2);
            var destination = new Destination(event, "email");
            try (var consumer = startConsumer(core, List.of(email))) {
                publisher.queueDelete("notification.events.retry.5s");
                publish(publisher, event, "battery-low", core.batteryPayload("10"));
                awaitConsumerCount(publisher, 0);
                assertEquals(1, email.lowBatteryAttempts());
                awaitConsumerCount(publisher, 1);
                assertEquals("DELIVERED", core.completed(destination).get(15, TimeUnit.SECONDS));
                assertEquals(3, email.lowBatteryAttempts());
                assertDelay(email, 0, 1000);
                assertDelay(email, 1, FIRST_DELAY);
                assertNull(publisher.basicGet(DLQ, true));
            }
        }
    }

    @Test
    void consecutiveUncertainHandoffsBackOffAcrossSubscriptions() throws Exception {
        try (var core = new TestCore(); var connection = connect(); var publisher = publisher(connection)) {
            var event = UUID.randomUUID();
            var email = new TestChannel("email", DeliveryException.Kind.PERMANENT, 2);
            try (var consumer = startConsumer(core, List.of(email))) {
                email.beforeBatterySend = () -> {
                    if (email.lowBatteryAttempts() <= 2) {
                        try {
                            publisher.queueDelete(DLQ);
                        } catch (IOException e) {
                            throw new UncheckedIOException(e);
                        }
                    }
                };
                publish(publisher, event, "battery-low", core.batteryPayload("10"));
                assertEquals("DELIVERED", core.completed(new Destination(event, "email")).get(15, TimeUnit.SECONDS));
                assertEquals(3, email.lowBatteryAttempts());
                assertDelay(email, 0, 1000);
                assertDelay(email, 1, 2000);
                assertProcessed(publisher, core, List.of(email));
            }
        }
    }

    @Test
    void idleSubscriptionResetsTransportBackoff() throws Exception {
        try (var core = new TestCore(); var consumer = new RabbitMqConsumer(TOPOLOGY);
             var logs = new BrokerLogs()) {
            try (var connection = connect(); var channel = publisher(connection)) {
                assertEquals(0, channel.queueDeclarePassive(QUEUE).getMessageCount());
            }
            rabbitctl("stop_app");
            try {
                startConsumer(consumer, uri, core, List.of(new TestChannel("email", null)));
                assertEquals(1L, logs.await("RabbitMQ session lost").getParameters()[1]);
                assertEquals(2L, logs.await("RabbitMQ session lost").getParameters()[1]);
            } finally {
                rabbitctl("start_app");
            }
            logs.await("RabbitMQ consumer subscribed");
            try (var connection = connect(); var channel = connection.createChannel()) {
                awaitConsumerCount(channel, 1);
                channel.queueDelete(QUEUE);
                assertEquals(1L, logs.await("RabbitMQ session lost").getParameters()[1]);
                logs.await("RabbitMQ consumer subscribed");
                awaitConsumerCount(channel, 1);
            }
        }
    }

    @Test
    void concurrentCloseWaitsForTheSameSessionToReleaseItsSocket() throws Exception {
        try (var core = new TestCore(); var connection = connect(); var publisher = publisher(connection);
             var consumer = startConsumer(core, List.of(new TestChannel("email", null)))) {
            var sessionField = RabbitMqConsumer.class.getDeclaredField("session");
            sessionField.setAccessible(true);
            var session = sessionField.get(consumer);
            var socketField = session.getClass().getDeclaredField("socket");
            socketField.setAccessible(true);
            var socket = (Socket) socketField.get(session);
            var closeEntered = new CountDownLatch(1);
            var allowClose = new CountDownLatch(1);
            socketField.set(session, new Socket() {
                @Override
                public void close() throws IOException {
                    closeEntered.countDown();
                    try {
                        if (!allowClose.await(5, TimeUnit.SECONDS)) throw new IOException("Test did not release close");
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException(e);
                    } finally {
                        socket.close();
                    }
                }
            });
            var first = new CompletableFuture<Void>();
            var second = new CompletableFuture<Void>();
            var secondEntered = new CountDownLatch(1);
            Thread.startVirtualThread(() -> closeConsumer(consumer, first));
            try {
                assertTrue(closeEntered.await(5, TimeUnit.SECONDS));
                Thread.startVirtualThread(() -> {
                    secondEntered.countDown();
                    closeConsumer(consumer, second);
                });
                assertTrue(secondEntered.await(5, TimeUnit.SECONDS));
                assertThrows(TimeoutException.class, () -> second.get(200, TimeUnit.MILLISECONDS));
            } finally {
                allowClose.countDown();
                first.get(5, TimeUnit.SECONDS);
            }
            second.get(5, TimeUnit.SECONDS);
            assertTrue(socket.isClosed());
            awaitConsumerCount(publisher, 0);
        }
    }

    private static void closeConsumer(RabbitMqConsumer consumer, CompletableFuture<Void> closed) {
        try {
            consumer.close();
            closed.complete(null);
        } catch (Exception e) {
            closed.completeExceptionally(e);
        }
    }

    @Test
    void brokerDisconnectBeforeAckRedeliversWithoutRepeatingCompletedChannel() throws Exception {
        try (var core = new TestCore(); var connection = connect(); var publisher = publisher(connection)) {
            var event = UUID.randomUUID();
            var email = new TestChannel("email", null);
            var destination = new Destination(event, "email");
            core.pauseCompletionFor = destination;
            try (var consumer = startConsumer(core, List.of(email))) {
                try {
                    publish(publisher, event, "battery-low", core.batteryPayload("10"));
                    assertEquals("DELIVERED", core.completed(destination).get(15, TimeUnit.SECONDS));
                    var brokerConnection = rabbitctl("list_connections", "pid", "client_properties").lines()
                            .filter(line -> line.contains("notification-service"))
                            .map(line -> line.split("\\s+", 2)[0])
                            .toList();
                    assertEquals(1, brokerConnection.size());
                    rabbitctl("close_connection", brokerConnection.getFirst(), "test disconnect before consumer ACK");
                } finally {
                    core.resumeCompletion.complete(null);
                }
                core.completedClaim(destination).get(15, TimeUnit.SECONDS);
                awaitConsumerCount(publisher, 1);
                assertProcessed(publisher, core, List.of(email));
                assertEquals(1, email.lowBatteryAttempts());
                assertNull(publisher.basicGet(DLQ, true));
            }
        }
    }

    @Test
    void startsWhileBrokerIsOfflineAndStopsItsOnlyConsumer() throws Throwable {
        try (var core = new TestCore(); var consumer = new RabbitMqConsumer(TOPOLOGY)) {
            rabbitctl("stop_app");
            try {
                var email = new TestChannel("email", null);
                expectBrokerLog("RabbitMQ session lost", () -> startConsumer(consumer, uri, core, List.of(email)));
            } finally {
                rabbitctl("start_app");
            }
            try (var connection = connect(); var channel = publisher(connection)) {
                awaitConsumerCount(channel, 1);
                var event = UUID.randomUUID();
                publish(channel, event, "battery-low", core.batteryPayload("10"));
                assertEquals("DELIVERED", core.completed(new Destination(event, "email")).get(15, TimeUnit.SECONDS));
                consumer.close();
                awaitConsumerCount(channel, 0);
            }
        }
    }

    @Test
    void notificationServiceHttpStartsWithRabbitOfflineAndLaterSubscribes(@TempDir Path directory) throws Exception {
        String vhost = "main_offline";
        rabbitctl("add_vhost", vhost);
        try {
            rabbitctl("set_permissions", "-p", vhost, "consumer_it", ".*", ".*", ".*");
            var factory = new ConnectionFactory();
            factory.setUri(uri + "/" + vhost);
            try (var connection = factory.newConnection(); var existing = publisher(connection)) {
                assertEquals(0, existing.queueDeclarePassive(QUEUE).getConsumerCount());
            }

            try (var core = new TestCore()) {
                int port;
                try (var socket = new ServerSocket(0)) {
                    port = socket.getLocalPort();
                }
                var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                        "-cp", System.getProperty("java.class.path"), Main.class.getName())
                        .directory(directory.toFile()).redirectErrorStream(true)
                        .redirectOutput(directory.resolve("ns.log").toFile());
                var environment = process.environment();
                environment.clear();
                environment.put("CORE_URL", core.baseUrl());
                environment.put("RABBITMQ_URI", uri + "/" + vhost);
                environment.put("NOTIFICATION_PORT", Integer.toString(port));
                environment.put("NOTIFICATION_DATA_TOKEN", "test-token");

                rabbitctl("stop_app");
                Process child = null;
                try {
                    try {
                        child = process.start();
                        awaitSettings(port, child);
                    } finally {
                        rabbitctl("start_app");
                    }
                    try (var connection = factory.newConnection(); var channel = connection.createChannel()) {
                        awaitConsumerCount(channel, 1);
                        child.destroy();
                        assertTrue(child.waitFor(10, TimeUnit.SECONDS), "NS did not shut down within its budget");
                        awaitConsumerCount(channel, 0);
                    }
                } finally {
                    if (child != null && child.isAlive()) {
                        child.destroyForcibly();
                        assertTrue(child.waitFor(5, TimeUnit.SECONDS));
                    }
                }
            }
        } finally {
            rabbitctl("delete_vhost", vhost);
        }
    }

    private static void awaitSettings(int port, Process child) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/settings"))
                .timeout(Duration.ofSeconds(1)).build();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        IOException unavailable = null;
        try (var http = HttpClient.newHttpClient()) {
            do {
                assertTrue(child.isAlive(), "NS exited while the broker was offline");
                try {
                    var response = http.send(request, HttpResponse.BodyHandlers.ofString());
                    if (response.statusCode() == 200) {
                        assertEquals(25.0, JSON.readTree(response.body()).required("norm").doubleValue());
                        return;
                    }
                } catch (java.net.ConnectException | java.net.http.HttpTimeoutException e) {
                    unavailable = e;
                }
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(25));
            } while (System.nanoTime() < deadline && !Thread.currentThread().isInterrupted());
        }
        fail("NS HTTP did not start with RabbitMQ offline", unavailable);
    }

    @Test
    void incompatibleExchangeIsReportedAndLeavesNoConsumer() throws Throwable {
        var vhost = "incompatible_exchange";
        rabbitctl("add_vhost", vhost);
        try {
            rabbitctl("set_permissions", "-p", vhost, "consumer_it", ".*", ".*", ".*");
            var factory = new ConnectionFactory();
            factory.setUri(uri + "/" + vhost);
            try (var core = new TestCore(); var connection = factory.newConnection();
                 var channel = connection.createChannel(); var consumer = new RabbitMqConsumer(TOPOLOGY)) {
                channel.exchangeDeclare(EXCHANGE, "direct", true);
                channel.queueDeclare(QUEUE, true, false, false,
                        Map.of("x-dead-letter-exchange", "", "x-dead-letter-routing-key", DLQ));
                var email = new TestChannel("email", null);
                expectBrokerLog("RabbitMQ configuration rejected",
                        () -> startConsumer(consumer, uri + "/" + vhost, core, List.of(email)));
                assertEquals(0, channel.queueDeclarePassive(QUEUE).getConsumerCount());
                assertFalse(rabbitctl("list_connections", "vhost", "client_properties").lines()
                        .anyMatch(line -> line.startsWith(vhost) && line.contains("notification-service")));
            }
        } finally {
            rabbitctl("delete_vhost", vhost);
        }
    }

    private static void expectBrokerLog(String message, org.junit.jupiter.api.function.Executable action)
            throws Throwable {
        try (var logs = new BrokerLogs()) {
            action.execute();
            logs.await(message);
        }
    }

    private static final class BrokerLogs extends Handler implements AutoCloseable {
        private final Logger logger = Logger.getLogger(RabbitMqConsumer.class.getName());
        private final Level previousLevel = logger.getLevel();
        private final BlockingQueue<LogRecord> records = new LinkedBlockingQueue<>();

        BrokerLogs() {
            logger.setLevel(Level.ALL);
            logger.addHandler(this);
        }

        LogRecord await(String message) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
            long remaining;
            while ((remaining = deadline - System.nanoTime()) > 0) {
                var record = records.poll(remaining, TimeUnit.NANOSECONDS);
                if (record == null) break;
                if (record.getMessage().contains(message)) return record;
            }
            return fail("RabbitMQ log missing: " + message);
        }

        @Override
        public void publish(LogRecord record) {
            records.add(record);
        }

        @Override
        public void flush() {}

        @Override
        public void close() {
            logger.removeHandler(this);
            logger.setLevel(previousLevel);
        }
    }

    private static String rabbitctl(String... args) throws Exception {
        var command = new String[args.length + 3];
        command[0] = "rabbitmqctl";
        command[1] = "-t";
        command[2] = "20";
        System.arraycopy(args, 0, command, 3, args.length);
        var result = RABBIT.execInContainer(command);
        assertEquals(0, result.getExitCode(), result.getStderr() + result.getStdout());
        return result.getStdout();
    }

    private static void awaitConsumerCount(com.rabbitmq.client.Channel channel, int expected) throws IOException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        int actual;
        do {
            actual = channel.queueDeclarePassive(QUEUE).getConsumerCount();
            if (actual == expected) return;
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(25));
        } while (System.nanoTime() < deadline && !Thread.currentThread().isInterrupted());
        assertEquals(expected, actual);
    }

    private static void assertDelay(TestChannel channel, int index, int minimumMillis) {
        long elapsed = channel.batteryAttemptNanos.get(index + 1) - channel.batteryAttemptNanos.get(index);
        assertTrue(elapsed >= TimeUnit.MILLISECONDS.toNanos(minimumMillis),
                () -> "Expected at least " + minimumMillis + " ms, got " + TimeUnit.NANOSECONDS.toMillis(elapsed));
    }

    private static Connection connect() throws Exception {
        var factory = new ConnectionFactory();
        factory.setUri(uri);
        return factory.newConnection();
    }

    private static com.rabbitmq.client.Channel publisher(Connection connection) throws IOException {
        var channel = connection.createChannel();
        channel.exchangeDeclare(EXCHANGE, "topic", true);
        channel.queueDeclare(DLQ, true, false, false, null);
        channel.queueDeclare(QUEUE, true, false, false,
                Map.of("x-dead-letter-exchange", "", "x-dead-letter-routing-key", DLQ));
        channel.queueBind(QUEUE, EXCHANGE, "notification.*");
        channel.queuePurge(QUEUE);
        channel.queuePurge(DLQ);
        channel.basicQos(1);
        channel.confirmSelect();
        return channel;
    }

    private static RabbitMqConsumer startConsumer(TestCore core, List<Channel> channels) throws Exception {
        var consumer = new RabbitMqConsumer(TOPOLOGY);
        try (var connection = connect(); var probe = connection.createChannel()) {
            startConsumer(consumer, uri, core, channels);
            awaitConsumerCount(probe, 1);
            return consumer;
        } catch (Exception | AssertionError e) {
            consumer.close();
            throw e;
        }
    }

    private static void startConsumer(RabbitMqConsumer consumer, String brokerUri, TestCore core, List<Channel> channels)
            throws Exception {
        var data = core.data();
        var dispatcher = new Dispatcher(channels, Runnable::run, data);
        var service = new NotificationService(data, data, data, data, dispatcher, data);
        consumer.start(brokerUri, service, dispatcher, data);
    }

    private static String envelope(UUID id, String type, String payload) {
        return """
                {"version":1,"eventId":"%s","type":"%s","payload":%s}
                """.formatted(id, type, payload);
    }

    private static void publish(com.rabbitmq.client.Channel publisher, UUID id, String type, String payload)
            throws Exception {
        publish(publisher, id, "notification." + type, envelope(id, type, payload), Map.of());
    }

    private static void publish(com.rabbitmq.client.Channel publisher, UUID id, String routingKey, String body,
                                Map<String, Object> headers) throws Exception {
        publisher.basicPublish(EXCHANGE, routingKey, true,
                new AMQP.BasicProperties.Builder().contentType("application/json")
                        .deliveryMode(2).messageId(id.toString()).headers(headers).build(), body.getBytes(UTF_8));
        publisher.waitForConfirmsOrDie(5000);
    }

    private static Delivery expectDeadLetter(com.rabbitmq.client.Channel channel, UUID id, String type, String failure)
            throws Exception {
        Delivery dead = receiveDeadLetter(channel, id, "notification." + type, failure);
        assertEquals(id.toString(), JSON.readTree(dead.getBody()).path("eventId").asText());
        return dead;
    }

    private static Delivery receiveDeadLetter(com.rabbitmq.client.Channel channel, UUID id, String routingKey,
                                              String failure) throws Exception {
        var received = new CompletableFuture<Delivery>();
        String consumerTag = channel.basicConsume(DLQ, false, (tag, delivery) -> received.complete(delivery),
                tag -> received.completeExceptionally(new IOException("DLQ consumer cancelled")));
        Delivery dead;
        try {
            dead = received.get(15, TimeUnit.SECONDS);
        } finally {
            channel.basicCancel(consumerTag);
        }
        channel.basicAck(dead.getEnvelope().getDeliveryTag(), false);
        assertEquals(id.toString(), dead.getProperties().getMessageId());
        assertEquals("application/json", dead.getProperties().getContentType());
        assertEquals(2, dead.getProperties().getDeliveryMode());
        var headers = dead.getProperties().getHeaders();
        assertNotNull(headers);
        assertEquals(failure, String.valueOf(headers.get("x-notification-failure")));
        assertEquals(routingKey, String.valueOf(headers.get("x-notification-routing-key")));
        return dead;
    }

    private static void replay(com.rabbitmq.client.Channel channel, Delivery delivery, String type) throws Exception {
        channel.basicPublish(EXCHANGE, "notification." + type, true, delivery.getProperties(), delivery.getBody());
        channel.waitForConfirmsOrDie(5000);
    }

    private static void assertProcessed(com.rabbitmq.client.Channel channel, TestCore core, List<Channel> channels)
            throws Exception {
        // A marker that completes on the last channel establishes that the earlier deliveries finished.
        var marker = UUID.randomUUID();
        var destination = new Destination(marker, channels.getLast().name());
        var processed = core.completed(destination);
        publish(channel, marker, "user-registered", core.userPayload());
        assertEquals("DELIVERED", processed.get(15, TimeUnit.SECONDS));
    }

    private static final class TestChannel implements Channel {
        private final String name;
        private final DeliveryException.Kind failure;
        private final NotificationType failureType;
        private int failuresRemaining;
        private volatile Runnable beforeBatterySend = () -> {};
        private final List<NotificationType> attempted = new CopyOnWriteArrayList<>();
        private final List<Long> batteryAttemptNanos = new CopyOnWriteArrayList<>();

        TestChannel(String name, DeliveryException.Kind failure) {
            this(name, failure, failure == null ? 0 : 1);
        }

        TestChannel(String name, DeliveryException.Kind failure, int failuresRemaining) {
            this(name, failure, failuresRemaining, NotificationType.LOW_BATTERY);
        }

        TestChannel(String name, DeliveryException.Kind failure, int failuresRemaining, NotificationType failureType) {
            this.name = name;
            this.failure = failure;
            this.failuresRemaining = failuresRemaining;
            this.failureType = failureType;
        }

        @Override
        public String name() { return name; }

        @Override
        public boolean enabled() { return true; }

        @Override
        public Status send(Notification notification) throws DeliveryException {
            attempted.add(notification.type());
            if (notification.type() == NotificationType.LOW_BATTERY) {
                batteryAttemptNanos.add(System.nanoTime());
                beforeBatterySend.run();
            }
            if (notification.type() == failureType && failuresRemaining > 0) {
                failuresRemaining--;
                throw new DeliveryException("test channel failure", null, failure);
            }
            return Status.SENT;
        }

        long lowBatteryAttempts() {
            return attempted.stream().filter(type -> type == NotificationType.LOW_BATTERY).count();
        }
    }

    private record Destination(UUID event, String channel) {}

    private static final class TestCore implements AutoCloseable {
        private static final String PREFIX = "/internal/notifications/";
        private final UUID owner = UUID.randomUUID();
        private final UUID device = UUID.randomUUID();
        private final HttpServer server;
        private final Map<Destination, UUID> claims = new ConcurrentHashMap<>();
        private final Map<Destination, Instant> expiringClaims = new ConcurrentHashMap<>();
        private final Map<Destination, String> outcomes = new ConcurrentHashMap<>();
        private final Map<Destination, CompletableFuture<String>> completions = new ConcurrentHashMap<>();
        private final Map<Destination, CompletableFuture<Void>> completedClaims = new ConcurrentHashMap<>();
        private volatile Destination pauseCompletionFor;
        private final CompletableFuture<Void> resumeCompletion = new CompletableFuture<>();
        private final List<Destination> buffered = new CopyOnWriteArrayList<>();
        private final AtomicInteger claimRequests = new AtomicInteger();
        private final AtomicBoolean dropNextBufferResponse = new AtomicBoolean();
        private volatile boolean bufferEmail;
        private final AtomicBoolean failPreferences = new AtomicBoolean();

        private volatile UUID passwordRequest;
        private volatile Instant passwordExpiry = Instant.now().plusSeconds(60);
        private final AtomicReference<String> passwordLink = new AtomicReference<>();
        private final CompletableFuture<Void> erased = new CompletableFuture<>();

        TestCore() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext(PREFIX + "settings", exchange -> respond(exchange, 200,
                    "{\"norm\":25,\"deviation\":5}"));
            server.createContext(PREFIX + "devices/" + device, exchange -> respond(exchange, 200, devicePayload()));
            server.createContext(PREFIX + "preferences/" + owner,
                    exchange -> {
                        if (failPreferences.get()) respond(exchange, 503, null);
                        else respond(exchange, 200, bufferEmail
                                ? "{\"email\":60,\"telegram\":0}" : "{\"email\":0,\"telegram\":0}");
                    });
            server.createContext(PREFIX + "password-recoveries/", exchange -> {
                if (!"Bearer test-token".equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                    respond(exchange, 401, null);
                    return;
                }
                String link = passwordLink.get();
                if (passwordRequest == null || !exchange.getRequestURI().getPath().endsWith("/" + passwordRequest)) {
                    respond(exchange, 404, null);
                } else if ("DELETE".equals(exchange.getRequestMethod())) {
                    passwordLink.set(null);
                    respond(exchange, 204, null);
                    erased.complete(null);
                } else if (link == null) {
                    respond(exchange, 404, null);
                } else {
                    respond(exchange, 200, JSON.writeValueAsString(Map.of(
                            "email", "owner@example.test", "resetLink", link,
                            "expiresAt", passwordExpiry.toString())));
                }
            });
            server.createContext(PREFIX + "events/", this::deliver);
            server.start();
        }

        String baseUrl() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        HttpCoreData data() {
            return new HttpCoreData(new CoreClient(baseUrl(), "test-token"));
        }

        CompletableFuture<String> completed(Destination destination) {
            return completions.computeIfAbsent(destination, ignored -> new CompletableFuture<>());
        }

        CompletableFuture<Void> completedClaim(Destination destination) {
            return completedClaims.computeIfAbsent(destination, ignored -> new CompletableFuture<>());
        }

        private void deliver(HttpExchange exchange) throws IOException {
            try (exchange) {
                if (!"Bearer test-token".equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                    respond(exchange, 401, null);
                    return;
                }
                String[] parts = exchange.getRequestURI().getPath().substring((PREFIX + "events/").length()).split("/");
                if (!exchange.getRequestMethod().equals("POST") || parts.length != 3) {
                    respond(exchange, 404, null);
                    return;
                }
                var destination = new Destination(UUID.fromString(parts[0]), parts[1]);
                String action = parts[2];
                JsonNode body = JSON.readTree(exchange.getRequestBody());
                if (action.equals("claim")) {
                    claim(exchange, destination);
                    return;
                }

                var token = claims.get(destination);
                if (token == null || body == null || !token.toString().equals(body.path("claimToken").asText())
                        || outcomes.containsKey(destination)) {
                    respond(exchange, 409, null);
                    return;
                }
                switch (action) {
                    case "release" -> claims.remove(destination);
                    case "complete" -> {
                        finish(destination, body.path("outcome").asText());
                        if (destination.equals(pauseCompletionFor)) resumeCompletion.orTimeout(15, TimeUnit.SECONDS).join();
                    }
                    case "buffer" -> {
                        if (!destination.event().toString().equals(body.path("eventId").asText())
                                || !destination.channel().equals(body.path("channel").asText())
                                || !owner.toString().equals(body.path("userId").asText())
                                || !"LOW_BATTERY".equals(body.path("type").asText())) {
                            respond(exchange, 400, null);
                            return;
                        }
                        buffered.add(destination);
                        finish(destination, "BUFFERED");
                        if (dropNextBufferResponse.compareAndSet(true, false)) {
                            // The write already happened. Close with an incomplete HTTP response.
                            exchange.sendResponseHeaders(200, 2);
                            return;
                        }
                    }
                    default -> {
                        respond(exchange, 404, null);
                        return;
                    }
                }
                respond(exchange, 204, null);
            }
        }

        private void claim(HttpExchange exchange, Destination destination) throws IOException {
            claimRequests.incrementAndGet();
            if (outcomes.containsKey(destination)) {
                completedClaim(destination).complete(null);
                respond(exchange, 200, "{\"state\":\"COMPLETED\"}");
                return;
            }
            var token = UUID.randomUUID();
            var now = Instant.now();
            var lease = expiringClaims.computeIfPresent(destination,
                    (key, current) -> current.equals(Instant.MAX) ? now.plusMillis(BUSY_DELAY / 2) : current);
            if (lease != null && !now.isBefore(lease)) {
                claims.remove(destination);
                expiringClaims.remove(destination, lease);
            }
            var deadline = lease != null && now.isBefore(lease) ? lease : now.plusSeconds(60);
            var existing = claims.putIfAbsent(destination, token);
            String reply = existing == null
                    ? """
                      {"state":"ACQUIRED","claimToken":"%s","leaseUntil":"%s"}
                      """.formatted(token, deadline)
                    : """
                      {"state":"BUSY","leaseUntil":"%s"}
                      """.formatted(deadline);
            respond(exchange, 200, reply);
        }

        private void finish(Destination destination, String outcome) {
            outcomes.put(destination, outcome);
            var completion = completions.get(destination);
            if (completion != null) completion.complete(outcome);
        }

        String userPayload() {
            return """
                    {"userId":"%s","username":"owner","email":"owner@example.test"}
                    """.formatted(owner);
        }

        String devicePayload() {
            return """
                    {"deviceId":"%s","userId":"%s","name":"Sensor","manufacturer":null,"batteryLevel":60,
                     "state":"ON","geolocation":null,"lastDataTime":null}
                    """.formatted(device, owner);
        }

        String batteryPayload(String level) {
            return """
                    {"deviceId":"%s","batteryLevel":%s,"belowBy":10,"lowerBound":20}
                    """.formatted(device, level);
        }

        @Override
        public void close() {
            server.stop(0);
        }

        private static void respond(HttpExchange exchange, int status, String body) throws IOException {
            try (exchange) {
                if (body == null) {
                    exchange.sendResponseHeaders(status, -1);
                    return;
                }
                byte[] bytes = body.getBytes(UTF_8);
                exchange.sendResponseHeaders(status, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        }
    }
}
