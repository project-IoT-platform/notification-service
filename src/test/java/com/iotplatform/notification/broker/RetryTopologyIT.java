package com.iotplatform.notification.broker;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import com.rabbitmq.client.Delivery;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

@Execution(ExecutionMode.SAME_THREAD)
class RetryTopologyIT {
    private static final String QUEUE = "notification.events";
    private static final String INGRESS = "notification.events.retry";
    private static final String RETURN_EXCHANGE = INGRESS + ".return";
    private static final String SLOT_HEADER = "x-notification-retry-slot";
    private static final Set<String> TYPES = Set.of("user-registered", "device-registered", "battery-low",
            "telemetry-alert");
    private static final RetryTopology TOPOLOGY = new RetryTopology(100, 200, 300, 400);
    private static final CompletableFuture<Void> UNROUTABLE_DEAD_LETTER = new CompletableFuture<>();
    private static final GenericContainer<?> RABBIT = new GenericContainer<>("rabbitmq:4.1")
            .withEnv("RABBITMQ_DEFAULT_USER", "retry_it")
            .withEnv("RABBITMQ_DEFAULT_PASS", "retry_it")
            .withCopyToContainer(Transferable.of(
                    "[{rabbit, [{dead_letter_worker_publisher_confirm_timeout, 2000}]}].\n"),
                    "/etc/rabbitmq/advanced.config")
            .withExposedPorts(5672)
            .waitingFor(Wait.forLogMessage(".*Server startup complete.*\\n", 1))
            .withLogConsumer(frame -> {
                var line = frame.getUtf8String();
                if (line.contains("Cannot forward any dead-letter messages from source quorum")
                        && line.contains(INGRESS + ".5s")) {
                    UNROUTABLE_DEAD_LETTER.complete(null);
                }
            });

    @BeforeAll
    static void startBroker() {
        RABBIT.start();
    }

    @AfterAll
    static void stopBroker() {
        RABBIT.close();
    }

    @Test
    void routesEverySlotThroughItsQuorumQueueWithTheOriginalRoutingKey() throws Exception {
        var slots = Map.of("5s", "user-registered", "30s", "device-registered",
                "120s", "battery-low", "busy", "telemetry-alert");
        try (var connection = connect(); var channel = connection.createChannel()) {
            declareOnExistingQueue(channel);
            TOPOLOGY.declare(channel, TYPES);
            channel.queueDeclare(QUEUE, true, false, false,
                    Map.of("x-dead-letter-exchange", "", "x-dead-letter-routing-key", QUEUE + ".dlq"));
            assertTrue(Pattern.compile("(?m)^stream_queue\\s+enabled(?:\\s|$)")
                    .matcher(rabbitctl("list_feature_flags", "name", "state")).find(),
                    "stream_queue must be enabled for at-least-once dead lettering");

            var received = new LinkedBlockingQueue<Delivery>();
            channel.basicConsume(QUEUE, true, (tag, delivery) -> received.add(delivery), tag -> {});
            channel.confirmSelect();
            for (var entry : slots.entrySet()) {
                var key = "notification." + entry.getValue();
                var eventId = UUID.randomUUID().toString();
                publish(channel, key, entry.getKey(), eventId);
                assertReturned(received.poll(10, TimeUnit.SECONDS), key, entry.getKey(), eventId);
            }
            assertNull(received.poll(1, TimeUnit.SECONDS), "a retry must route to only one slot");
        }
    }

    @Test
    void preservesExpiredRetryAcrossRestartWithReturnBindingMissing() throws Exception {
        var key = "notification.battery-low";
        var eventId = UUID.randomUUID().toString();
        try (var connection = connect(); var channel = connection.createChannel()) {
            declareOnExistingQueue(channel);
            channel.queueUnbind(QUEUE, RETURN_EXCHANGE, key);
            channel.confirmSelect();
            publish(channel, key, "5s", eventId);
            UNROUTABLE_DEAD_LETTER.get(15, TimeUnit.SECONDS);
            assertNull(channel.basicGet(QUEUE, true));
        }

        rabbitctl("stop_app");
        rabbitctl("start_app");

        try (var connection = connect(); var channel = connection.createChannel()) {
            assertNull(channel.basicGet(QUEUE, true));
            var received = new CompletableFuture<Delivery>();
            channel.basicConsume(QUEUE, true, (tag, delivery) -> received.complete(delivery),
                    tag -> received.completeExceptionally(new IllegalStateException("Test consumer cancelled")));
            channel.queueBind(QUEUE, RETURN_EXCHANGE, key);
            assertReturned(received.get(15, TimeUnit.SECONDS), key, "5s", eventId);
        }
    }

    @Test
    void losingTheConfirmAfterBrokerAcceptsMayCreateCopiesWithTheSameEventId() throws Exception {
        String key = "notification.battery-low";
        String eventId = UUID.randomUUID().toString();
        var props = new AMQP.BasicProperties.Builder().messageId(eventId).deliveryMode(2)
                .headers(Map.of(SLOT_HEADER, "5s", "x-notification-retry-count", 1)).build();
        try (var observer = connect(); var reads = observer.createChannel(); var producer = connect()) {
            declareOnExistingQueue(reads);
            var deliveries = new LinkedBlockingQueue<Delivery>();
            reads.basicConsume(QUEUE, true, (tag, delivery) -> deliveries.add(delivery), tag -> {});
            try (var realChannel = producer.createChannel()) {
                // Observe the real message after DLX, then lose the publisher's view of its confirm.
                var cut = (Channel) Proxy.newProxyInstance(Channel.class.getClassLoader(), new Class<?>[]{Channel.class},
                        (proxy, method, args) -> {
                            if (method.getName().equals("waitForConfirms")) {
                                assertReturned(deliveries.poll(10, TimeUnit.SECONDS), key, "5s", eventId);
                                throw new TimeoutException("test: confirm lost after broker accepted publication");
                            }
                            try {
                                return method.invoke(realChannel, args);
                            } catch (InvocationTargetException e) {
                                throw e.getCause();
                            }
                        });
                var connection = (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
                        new Class<?>[]{Connection.class}, (proxy, method, args) -> {
                            if (method.getName().equals("createChannel")) return cut;
                            try {
                                return method.invoke(producer, args);
                            } catch (InvocationTargetException e) {
                                throw e.getCause();
                            }
                        });
                var uncertain = new ConfirmedPublisher(connection);
                assertThrows(TimeoutException.class, () -> uncertain.publish(INGRESS, key, props, body(eventId)));
            }

            try (var restarted = connect()) {
                new ConfirmedPublisher(restarted).publish(INGRESS, key, props, body(eventId));
                var copy = deliveries.poll(10, TimeUnit.SECONDS);
                assertReturned(copy, key, "5s", eventId);
                assertEquals(1, copy.getProperties().getHeaders().get("x-notification-retry-count"));
            }
        }
    }

    private static Connection connect() throws Exception {
        var factory = new ConnectionFactory();
        factory.setHost(RABBIT.getHost());
        factory.setPort(RABBIT.getMappedPort(5672));
        factory.setUsername("retry_it");
        factory.setPassword("retry_it");
        factory.setAutomaticRecoveryEnabled(false);
        return factory.newConnection();
    }

    private static void declareOnExistingQueue(Channel channel) throws Exception {
        channel.exchangeDeclare("iot.events", "topic", true);
        channel.queueDeclare(QUEUE + ".dlq", true, false, false, null);
        channel.queueDeclare(QUEUE, true, false, false,
                Map.of("x-dead-letter-exchange", "", "x-dead-letter-routing-key", QUEUE + ".dlq"));
        channel.queueBind(QUEUE, "iot.events", "notification.*");
        TOPOLOGY.declare(channel, TYPES);
    }

    private static void publish(Channel channel, String key, String slot, String eventId) throws Exception {
        var properties = new AMQP.BasicProperties.Builder()
                .messageId(eventId)
                .deliveryMode(2)
                .headers(Map.of(SLOT_HEADER, slot))
                .build();
        channel.basicPublish(INGRESS, key, true, properties, body(eventId));
        channel.waitForConfirmsOrDie(5000);
    }

    private static void assertReturned(Delivery delivery, String key, String slot, String eventId) {
        assertNotNull(delivery, "retry was not routed back to the main queue");
        assertEquals(RETURN_EXCHANGE, delivery.getEnvelope().getExchange());
        assertEquals(key, delivery.getEnvelope().getRoutingKey());
        assertEquals(eventId, delivery.getProperties().getMessageId());
        assertEquals(2, delivery.getProperties().getDeliveryMode());
        assertArrayEquals(body(eventId), delivery.getBody());
        var death = (List<?>) delivery.getProperties().getHeaders().get("x-death");
        assertNotNull(death);
        assertEquals(1, death.size());
        var lastDeath = (Map<?, ?>) death.getFirst();
        assertEquals(INGRESS + "." + slot, lastDeath.get("queue").toString());
        assertEquals("expired", lastDeath.get("reason").toString());
    }

    private static byte[] body(String eventId) {
        return ("{\"eventId\":\"" + eventId + "\"}").getBytes(UTF_8);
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
}
