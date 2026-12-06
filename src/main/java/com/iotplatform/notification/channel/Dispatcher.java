package com.iotplatform.notification.channel;

import com.iotplatform.notification.client.CoreClient;
import com.iotplatform.notification.data.DeliveryStore;
import com.iotplatform.notification.data.EventDeliveryStore;
import com.iotplatform.notification.data.EventDeliveryStore.Outcome;
import com.iotplatform.notification.exception.DeliveryException;
import com.iotplatform.notification.model.Notification;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

public class Dispatcher {
    private static final System.Logger LOG = System.getLogger(Dispatcher.class.getName());
    private static final long OPERATION_NANOS = TimeUnit.SECONDS.toNanos(60);
    private static final long CORE_REQUEST_NANOS = TimeUnit.SECONDS.toNanos(CoreClient.REQUEST_TIMEOUT_SECONDS);

    public record Result(String channel, Channel.Status status, String error) {}
    public enum EventStatus { DELIVERED, BUFFERED, SKIPPED, COMPLETED, BUSY, TEMPORARY, PERMANENT }
    public record EventResult(String channel, EventStatus status) {}

    private final List<Channel> channels;
    private final Executor executor;
    private final DeliveryStore store;

    public Dispatcher(List<Channel> channels, Executor executor, DeliveryStore store) {
        this.channels = List.copyOf(channels);
        this.executor = executor;
        this.store = Objects.requireNonNull(store);
    }

    public void send(Notification n) {
        try {
            executor.execute(() -> deliver(n));
        } catch (RejectedExecutionException e) {
            LOG.log(System.Logger.Level.WARNING, "Уведомление не отправлено: сервис останавливается");
        }
    }

    public List<Result> deliver(Notification n) {
        if (suppressed(n)) return List.of();
        List<Result> results = new ArrayList<>();
        for (Channel channel : channels) {
            if (!allowed(channel, n)) continue;
            try {
                if (channel.enabled() && shouldQueue(channel, n)) {
                    store.enqueue(channel.name(), n);
                    results.add(new Result(channel.name(), Channel.Status.BUFFERED, null));
                } else {
                    results.add(sendVia(channel, n));
                }
            } catch (RuntimeException e) {
                results.add(failed(channel, e));
            }
        }
        return results;
    }

    public List<EventResult> deliverEvent(UUID eventId, Notification notification, EventDeliveryStore deliveries) {
        return channels.stream().map(channel ->
                new EventResult(channel.name(), deliverEvent(eventId, notification, channel, deliveries, null))).toList();
    }

    public List<EventResult> deliverPasswordReset(UUID event, UUID requestId, EventDeliveryStore deliveries) {
        for (Channel channel : channels) {
            if (!(channel instanceof EmailChannel email)) continue;
            EventStatus result = deliverEvent(event, null, email, deliveries, requestId);
            if (result == EventStatus.DELIVERED || result == EventStatus.COMPLETED) {
                try {
                    deliveries.erasePasswordReset(requestId);
                } catch (RuntimeException failure) {
                    result = status(failure);
                }
            }
            return List.of(new EventResult(email.name(), result));
        }
        return List.of(new EventResult("email", EventStatus.TEMPORARY));
    }

    private EventStatus deliverEvent(UUID event, Notification n, Channel channel, EventDeliveryStore deliveries,
                                     UUID recoveryRequest) {
        String name = channel.name();
        long deadline = System.nanoTime() + OPERATION_NANOS;
        EventDeliveryStore.Claim claim;
        try {
            claim = deliveries.claim(event, name);
        } catch (RuntimeException e) {
            return status(e);
        }
        if (claim.state() == EventDeliveryStore.State.COMPLETED) return EventStatus.COMPLETED;
        if (claim.state() == EventDeliveryStore.State.BUSY) return EventStatus.BUSY;

        UUID token = claim.token();
        boolean uncertain = false;
        try {
            Outcome outcome = Outcome.SKIPPED;
            if (recoveryRequest != null) {
                requireCoreBudget(deadline);
                var recovery = deliveries.passwordReset(recoveryRequest);
                if (recovery.isPresent()) {
                    Duration validity = Duration.between(Instant.now(), recovery.get().expiresAt());
                    // Bound the duration before converting to nanos: recovery may have a distant expiry.
                    Duration maxOperation = Duration.ofNanos(OPERATION_NANOS);
                    long remaining = validity.isNegative() || validity.isZero() ? 0L
                            : validity.compareTo(maxOperation) >= 0 ? OPERATION_NANOS : validity.toNanos();
                    if (remaining > 0) {
                        requireCoreBudget(deadline);
                        long now = System.nanoTime();
                        long transportDeadline = now + Math.min(remaining, deadline - now - CORE_REQUEST_NANOS);
                        uncertain = true;
                        outcome = directOutcome(((EmailChannel) channel).sendPasswordReset(recovery.get(), transportDeadline));
                    }
                }
            } else if (n != null && !suppressed(n) && allowed(channel, n)) {
                if (!channel.enabled() && n.type() == com.iotplatform.notification.model.NotificationType.USER_REGISTERED) {
                    throw new DeliveryException("SMTP unavailable for registration", null, DeliveryException.Kind.TEMPORARY);
                }
                if (!channel.enabled()) {
                    requireCoreBudget(deadline);
                    uncertain = true;
                    deliveries.complete(event, name, token, Outcome.SKIPPED);
                    return EventStatus.SKIPPED;
                }
                if (shouldQueue(channel, n)) {
                    requireCoreBudget(deadline);
                    uncertain = true;
                    deliveries.buffer(event, name, token, n);
                    return EventStatus.BUFFERED;
                }
                requireCoreBudget(deadline);
                uncertain = true;
                Channel.Status result = channel.send(n, deadline - CORE_REQUEST_NANOS);
                outcome = directOutcome(result);
            }
            requireCoreBudget(deadline);
            uncertain = true;
            deliveries.complete(event, name, token, outcome);
            return outcome == Outcome.DELIVERED ? EventStatus.DELIVERED : EventStatus.SKIPPED;
        } catch (DeliveryException e) {
            if (e.kind() != DeliveryException.Kind.UNCERTAIN) release(event, name, token, deadline, deliveries);
            return e.kind() == DeliveryException.Kind.PERMANENT ? EventStatus.PERMANENT : EventStatus.TEMPORARY;
        } catch (RuntimeException e) {
            if (!uncertain) release(event, name, token, deadline, deliveries);
            return status(e);
        }
    }

    public static boolean suppressed(Notification n) { return n != null && (n.type() == com.iotplatform.notification.model.NotificationType.DEVICE_STATUS); }

    private static boolean allowed(Channel channel, Notification n) {
        return n.type() != com.iotplatform.notification.model.NotificationType.USER_REGISTERED || channel instanceof EmailChannel;
    }

    private static Outcome directOutcome(Channel.Status result) throws DeliveryException {
        return switch (result) {
            case SENT -> Outcome.DELIVERED;
            case NO_RECIPIENT, SKIPPED, DISABLED -> Outcome.SKIPPED;
            default -> throw new DeliveryException("Unexpected channel result");
        };
    }

    private static void requireCoreBudget(long deadline) {
        if (deadline - System.nanoTime() < CORE_REQUEST_NANOS || Thread.currentThread().isInterrupted()) {
            throw new OperationDeadline();
        }
    }

    private static void release(UUID event, String channel, UUID token, long deadline, EventDeliveryStore deliveries) {
        if (deadline - System.nanoTime() < CORE_REQUEST_NANOS || Thread.currentThread().isInterrupted()) return;
        try {
            deliveries.release(event, channel, token);
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "Release failed for event {0}, channel {1}, category {2}",
                    event, channel, status(e));
        }
    }

    public static EventStatus status(RuntimeException failure) {
        return failure instanceof OperationDeadline
                || failure instanceof CoreClient.Failure core && core.temporary()
                ? EventStatus.TEMPORARY : EventStatus.PERMANENT;
    }

    private static final class OperationDeadline extends RuntimeException {}

    /** Синхронная отправка сводки в указанный канал. */
    public Result deliverVia(String channelName, Notification n) {
        for (Channel channel : channels) {
            if (channel.name().equals(channelName)) return sendVia(channel, n);
        }
        return new Result(channelName, Channel.Status.DISABLED, "канал не найден");
    }

    private boolean shouldQueue(Channel channel, Notification n) {
        if (!n.type().batchable() || channel.name().equals("email") && !n.type().byEmail()) return false;
        return store.intervalSeconds(n.userId(), channel.name()) > 0;
    }

    private static Result sendVia(Channel channel, Notification n) {
        try {
            return new Result(channel.name(), channel.enabled() ? channel.send(n) : Channel.Status.DISABLED, null);
        } catch (DeliveryException | RuntimeException e) {
            return failed(channel, e);
        }
    }

    private static Result failed(Channel channel, Exception failure) {
        String type = failure.getClass().getSimpleName();
        LOG.log(System.Logger.Level.ERROR, "Доставка по каналу {0} завершилась ошибкой {1}", channel.name(), type);
        return new Result(channel.name(), Channel.Status.FAILED, type);
    }
}
