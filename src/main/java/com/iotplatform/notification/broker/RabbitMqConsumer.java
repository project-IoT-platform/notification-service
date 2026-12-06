package com.iotplatform.notification.broker;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.iotplatform.notification.channel.Dispatcher;
import com.iotplatform.notification.data.EventDeliveryStore;
import com.iotplatform.notification.exception.ValidationException;
import com.iotplatform.notification.service.EventHandler;
import com.iotplatform.notification.service.NotificationService;
import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.AuthenticationFailureException;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import com.rabbitmq.client.Delivery;
import com.rabbitmq.client.ShutdownSignalException;

import java.io.IOException;
import java.net.Socket;
import java.net.SocketException;
import java.net.URISyntaxException;
import java.security.KeyManagementException;
import java.security.NoSuchAlgorithmException;
import java.time.DateTimeException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

public final class RabbitMqConsumer implements AutoCloseable {
    private static final System.Logger LOG = System.getLogger(RabbitMqConsumer.class.getName());
    private static final String EXCHANGE = "iot.events";
    private static final String QUEUE = RetryTopology.QUEUE;
    private static final String DLQ = QUEUE + ".dlq";
    private static final Set<String> TYPES = Set.of("device-pending", "user-registered", "device-registered", "battery-low",
            "telemetry-alert", "device-status-requested", "password-reset-requested");

    private enum Failure { BUSY, TEMPORARY, PERMANENT, INVALID }

    private static final String RETRY_COUNT = "x-notification-retry-count";
    private static final String BUSY_COUNT = "x-notification-busy-count";
    private static final int MAX_BUSY = 2;
    private static final long MAX_RECONNECT_SECONDS = 30;
    private static final int ABORT_TIMEOUT_MS = 1_000;
    private static final int SESSION_RELEASE_TIMEOUT_MS = ABORT_TIMEOUT_MS + 2_500;

    private final ObjectMapper mapper = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final RetryTopology topology;
    private final ScheduledThreadPoolExecutor supervisor = new ScheduledThreadPoolExecutor(1,
            Thread.ofPlatform().daemon().name("notification-broker-supervisor").factory());
    private volatile Session session;
    private volatile boolean closed;
    private long reconnectSeconds;
    private long handoffSeconds;
    private long lastWarning;
    private boolean warned;
    private Runnable connectAttempt;

    public RabbitMqConsumer() {
        this(new RetryTopology());
    }

    RabbitMqConsumer(RetryTopology topology) {
        this.topology = topology;
        supervisor.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
    }

    public synchronized void start(String uri, NotificationService service, Dispatcher dispatcher,
            EventDeliveryStore store) {
        if (closed) throw new IllegalStateException("RabbitMQ consumer is closed");
        if (connectAttempt != null) throw new IllegalStateException("RabbitMQ consumer already started");
        var factory = new ConnectionFactory();
        try {
            factory.setUri(uri);
        } catch (URISyntaxException | NoSuchAlgorithmException | KeyManagementException | IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid RABBITMQ_URI");
        }
        factory.setAutomaticRecoveryEnabled(false);
        factory.setConnectionTimeout(3_000);
        factory.setHandshakeTimeout(5_000);
        factory.setChannelRpcTimeout(5_000);
        var socketDefaults = factory.getSocketConfigurator();
        Runnable connect = () -> {
            if (closed) return;
            var next = new Session();
            session = next;
            if (closed) {
                next.close();
                return;
            }
            factory.setSocketConfigurator(socketDefaults.andThen(next::attach));
            try {
                Connection connection = factory.newConnection("notification-service");
                next.attach(connection);
                Channel consumer = connection.createChannel();
                consumer.exchangeDeclare(EXCHANGE, "topic", true);
                consumer.queueDeclare(DLQ, true, false, false, null);
                consumer.queueDeclare(QUEUE, true, false, false,
                        Map.of("x-dead-letter-exchange", "", "x-dead-letter-routing-key", DLQ));
                consumer.queueBind(QUEUE, EXCHANGE, "notification.*");
                topology.declare(consumer, TYPES);
                consumer.basicQos(1);
                var publisher = new ConfirmedPublisher(connection);
                connection.addShutdownListener(signal -> reconnect(next, signal));
                consumer.addShutdownListener(signal -> reconnect(next, signal));
                consumer.basicConsume(QUEUE, false,
                        (tag, delivery) -> consume(next, consumer, publisher, delivery, service, dispatcher, store),
                        tag -> reconnect(next, new IOException("Broker cancelled consumer")));
                var level = handoffSeconds == 0 ? System.Logger.Level.INFO : System.Logger.Level.DEBUG;
                LOG.log(level, reconnectSeconds == 0
                        ? "RabbitMQ consumer subscribed" : "RabbitMQ consumer subscribed after reconnect");
                reconnectSeconds = 0;
            } catch (IOException | TimeoutException | RuntimeException e) {
                failed(next, e, configurationError(e));
            }
        };
        connectAttempt = connect;
        supervisor.execute(connect);
    }

    private void reconnect(Session expected, Throwable cause) {
        submit(() -> failed(expected, cause, "AMQP 403".equals(configurationReason(cause))));
    }

    private void failed(Session expected, Throwable cause, boolean permanent) {
        if (session != expected || closed) return;
        expected.close();
        session = null;
        if (closed) return;
        if (permanent) {
            LOG.log(System.Logger.Level.ERROR,
                    "RabbitMQ configuration rejected; consumer stopped until configuration is corrected and NS restarted ({0})",
                    configurationReason(cause));
            return;
        }
        // Closing the session freezes the handoff state, also when a broker shutdown wins the race
        // with the callback that detects a failed publish or ACK.
        if (expected.acknowledged) handoffSeconds = 0;
        long delay;
        if (expected.handoffPending) {
            handoffSeconds = increaseBackoff(handoffSeconds);
            delay = handoffSeconds;
        } else {
            reconnectSeconds = increaseBackoff(reconnectSeconds);
            delay = reconnectSeconds;
        }
        long now = System.nanoTime();
        var level = !warned || now - lastWarning >= TimeUnit.SECONDS.toNanos(30)
                ? System.Logger.Level.WARNING : System.Logger.Level.DEBUG;
        if (level == System.Logger.Level.WARNING) {
            warned = true;
            lastWarning = now;
        }
        LOG.log(level, "RabbitMQ session lost ({0}); reconnect in {1} s",
                cause.getClass().getSimpleName(), delay);
        if (!closed) {
            try {
                supervisor.schedule(connectAttempt, delay, TimeUnit.SECONDS);
            } catch (RejectedExecutionException e) {
                if (!closed) throw e;
            }
        }
    }

    private static long increaseBackoff(long seconds) {
        return seconds == 0 ? 1 : Math.min(MAX_RECONNECT_SECONDS, seconds * 2);
    }

    private void submit(Runnable action) {
        if (closed) return;
        try {
            supervisor.execute(action);
        } catch (RejectedExecutionException e) {
            if (!closed) throw e;
        }
    }

    private static boolean configurationError(Throwable cause) {
        return configurationReason(cause) != null;
    }

    private static String configurationReason(Throwable cause) {
        for (Throwable error = cause; error != null; error = error.getCause()) {
            if (error instanceof AuthenticationFailureException) return "authentication";
            if (error instanceof ShutdownSignalException signal) {
                int reply = switch (signal.getReason()) {
                    case AMQP.Channel.Close channel -> channel.getReplyCode();
                    case AMQP.Connection.Close connection -> connection.getReplyCode();
                    case null, default -> 0;
                };
                if (reply == 403 || reply == 405 || reply == 406) return "AMQP " + reply;
            }
        }
        return null;
    }

    private void consume(Session active, Channel consumer, ConfirmedPublisher publisher, Delivery delivery,
            NotificationService service, Dispatcher dispatcher, EventDeliveryStore store) {
        if (closed || session != active || active.stopped) return;
        UUID eventId = null;
        String type = null;
        Failure failure;
        List<Dispatcher.EventResult> results = List.of();
        String routingKey = delivery.getEnvelope().getRoutingKey();
        var original = delivery.getProperties();
        var headers = original.getHeaders() == null ? new HashMap<String, Object>() : new HashMap<>(original.getHeaders());
        int retries = 0;
        int busy = 0;
        try {
            JsonNode envelope = mapper.readTree(delivery.getBody());
            if (envelope == null || !envelope.isObject()) throw new IllegalArgumentException();
            String id = envelope.path("eventId").textValue();
            if (id == null) throw new IllegalArgumentException();
            eventId = UUID.fromString(id);
            type = envelope.path("type").asText("");
            if (!eventId.toString().equalsIgnoreCase(id) || !TYPES.contains(type)
                    || !envelope.path("version").equals(mapper.getNodeFactory().numberNode(1))
                    || !envelope.path("payload").isObject() || !routingKey.equals("notification." + type)
                    || delivery.getProperties().getMessageId() != null
                    && !delivery.getProperties().getMessageId().equals(eventId.toString())) {
                throw new IllegalArgumentException();
            }
            retries = counter(headers, RETRY_COUNT, RetryTopology.RETRY_SLOTS.size());
            busy = counter(headers, BUSY_COUNT, MAX_BUSY);
            results = EventHandler.handle(eventId, type, envelope.get("payload"), service, dispatcher, store);
            failure = failure(results);
        } catch (JsonProcessingException | ValidationException | IllegalArgumentException | DateTimeException e) {
            failure = Failure.INVALID;
        } catch (IOException e) {
            // readTree(byte[]) has no external transport.
            failure = Failure.INVALID;
        } catch (RuntimeException e) {
            failure = Dispatcher.status(e) == Dispatcher.EventStatus.TEMPORARY ? Failure.TEMPORARY : Failure.PERMANENT;
        }

        if (closed || session != active || !active.beginHandoff()) return;
        try {
            if (failure != null) {
                String slot = null;
                if (failure == Failure.TEMPORARY && retries < RetryTopology.RETRY_SLOTS.size()) slot = RetryTopology.RETRY_SLOTS.get(retries++);
                if (failure == Failure.BUSY && busy < MAX_BUSY) {
                    slot = RetryTopology.BUSY_SLOT;
                    busy++;
                }
                headers.remove("CC");
                headers.remove("BCC");
                headers.remove(RetryTopology.SLOT_HEADER);
                headers.put(RETRY_COUNT, retries);
                headers.put(BUSY_COUNT, busy);
                headers.put("x-notification-failure", failure.name());
                headers.put("x-notification-routing-key", routingKey);
                if (type != null && TYPES.contains(type)) headers.put("x-notification-type", type);
                if (!results.isEmpty()) headers.put("x-notification-channels", results.stream()
                        .map(result -> result.channel() + "=" + result.status()).collect(Collectors.joining(",")));
                if (slot != null) headers.put(RetryTopology.SLOT_HEADER, slot);
                publisher.publish(slot == null ? "" : RetryTopology.EXCHANGE,
                        slot == null ? DLQ : routingKey,
                        original.builder().headers(headers).deliveryMode(2).expiration(null).build(),
                        delivery.getBody());
                LOG.log(slot == null ? System.Logger.Level.WARNING : System.Logger.Level.INFO,
                        "Event {0}, type {1}, retry {2}, busy {3}: {4} → {5}",
                        eventId, TYPES.contains(type == null ? "" : type) ? type : "invalid",
                        retries, busy, failure, slot == null ? DLQ : slot);
            }
            consumer.basicAck(delivery.getEnvelope().getDeliveryTag(), false);
            active.acknowledged();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            handoffFailed(active, eventId, e);
        } catch (IOException | TimeoutException | RuntimeException e) {
            handoffFailed(active, eventId, e);
        }
    }

    private void handoffFailed(Session active, UUID eventId, Throwable failure) {
        LOG.log(System.Logger.Level.DEBUG, "RabbitMQ handoff or ACK not confirmed for event {0} ({1})",
                eventId, failure.getClass().getSimpleName());
        reconnect(active, failure);
    }

    private static int counter(Map<String, Object> headers, String name, int max) {
        if (!headers.containsKey(name)) return 0;
        Object value = headers.get(name);
        if (!(value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long)) {
            throw new IllegalArgumentException("Invalid retry counter");
        }
        long count = ((Number) value).longValue();
        if (count < 0 || count > max) throw new IllegalArgumentException("Retry counter out of range");
        return (int) count;
    }

    private static Failure failure(List<Dispatcher.EventResult> results) {
        if (results.stream().anyMatch(result -> result.status() == Dispatcher.EventStatus.PERMANENT))
            return Failure.PERMANENT;
        if (results.stream().anyMatch(result -> result.status() == Dispatcher.EventStatus.BUSY)) return Failure.BUSY;
        if (results.stream().anyMatch(result -> result.status() == Dispatcher.EventStatus.TEMPORARY))
            return Failure.TEMPORARY;
        return null;
    }

    @Override
    public void close() {
        synchronized (this) {
            if (!closed) {
                closed = true;
                supervisor.shutdownNow();
            }
        }
        Session active = session;
        if (active != null) active.close();
        try {
            if (supervisor.awaitTermination(6, TimeUnit.SECONDS)) {
                if (active == null || active.released.getCount() == 0) session = null;
            } else {
                LOG.log(System.Logger.Level.WARNING, "RabbitMQ supervisor shutdown timed out");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static final class Session {
        private final CountDownLatch released = new CountDownLatch(1);
        private boolean handoffPending;
        private boolean acknowledged;
        private Socket socket;
        private Connection connection;
        private volatile boolean stopped;

        synchronized void attach(Socket socket) throws SocketException {
            if (stopped) throw new SocketException("Session stopped");
            this.socket = socket;
        }

        void attach(Connection connection) throws IOException {
            synchronized (this) {
                if (!stopped) {
                    this.connection = connection;
                    return;
                }
            }
            connection.abort(ABORT_TIMEOUT_MS);
            throw new IOException("Session stopped");
        }

        synchronized boolean beginHandoff() {
            if (stopped) return false;
            handoffPending = true;
            return true;
        }

        synchronized void acknowledged() {
            if (stopped) return;
            handoffPending = false;
            acknowledged = true;
        }

        void close() {
            boolean owner;
            synchronized (this) {
                owner = !stopped;
                stopped = true;
            }
            if (!owner) {
                awaitRelease();
                return;
            }
            try {
                try {
                    if (socket != null) socket.close();
                } catch (IOException e) {
                    LOG.log(System.Logger.Level.WARNING,
                            "RabbitMQ socket close failed: {0}", e.getClass().getSimpleName());
                } finally {
                    if (connection != null) connection.abort(ABORT_TIMEOUT_MS);
                }
            } finally {
                released.countDown();
            }
        }

        private void awaitRelease() {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(SESSION_RELEASE_TIMEOUT_MS);
            boolean interrupted = false;
            try {
                while (released.getCount() != 0) {
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0) {
                        LOG.log(System.Logger.Level.WARNING, "RabbitMQ session release timed out");
                        return;
                    }
                    try {
                        if (released.await(remaining, TimeUnit.NANOSECONDS)) return;
                    } catch (InterruptedException e) {
                        interrupted = true;
                    }
                }
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
        }
    }
}
