package com.iotplatform.notification.broker;

import com.rabbitmq.client.Channel;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class RetryTopology {
    static final String QUEUE = "notification.events";
    static final String EXCHANGE = QUEUE + ".retry";
    static final String SLOT_HEADER = "x-notification-retry-slot";
    static final List<String> RETRY_SLOTS = List.of("5s", "30s", "120s");
    static final String BUSY_SLOT = "busy";
    private static final String RETURN_EXCHANGE = EXCHANGE + ".return";

    private final Map<String, Integer> delays;

    RetryTopology() {
        this(5000, 30000, 120000, 120000);
    }

    RetryTopology(int firstMillis, int secondMillis, int thirdMillis, int busyMillis) {
        delays = Map.of(RETRY_SLOTS.get(0), firstMillis, RETRY_SLOTS.get(1), secondMillis,
                RETRY_SLOTS.get(2), thirdMillis, BUSY_SLOT, busyMillis);
    }

    void declare(Channel channel, Set<String> types) throws IOException {
        channel.exchangeDeclare(EXCHANGE, "headers", true);
        channel.exchangeDeclare(RETURN_EXCHANGE, "direct", true);
        for (String type : types) {
            channel.queueBind(QUEUE, RETURN_EXCHANGE, "notification." + type);
        }
        for (var delay : delays.entrySet()) {
            String queue = EXCHANGE + "." + delay.getKey();
            channel.queueDeclare(queue, true, false, false, Map.of(
                    "x-queue-type", "quorum",
                    "x-message-ttl", delay.getValue(),
                    "x-dead-letter-exchange", RETURN_EXCHANGE,
                    "x-overflow", "reject-publish",
                    "x-dead-letter-strategy", "at-least-once"));
            // RabbitMQ only considers x- headers when x-match includes the with-x suffix.
            channel.queueBind(queue, EXCHANGE, "", Map.of("x-match", "all-with-x", SLOT_HEADER, delay.getKey()));
        }
    }
}
