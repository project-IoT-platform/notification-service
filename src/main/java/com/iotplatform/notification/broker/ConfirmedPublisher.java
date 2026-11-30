package com.iotplatform.notification.broker;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;

import java.io.IOException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/** One in-flight mandatory publication on a channel owned by the broker session. */
final class ConfirmedPublisher {
    private static final long CONFIRM_TIMEOUT_MS = 5_000;

    private final Channel channel;
    private final AtomicBoolean returned = new AtomicBoolean();
    private boolean failed;

    ConfirmedPublisher(Connection connection) throws IOException {
        channel = connection.createChannel();
        if (channel == null) throw new IOException("Unable to open publication channel");
        channel.addReturnListener(message -> returned.set(true));
        channel.confirmSelect();
    }

    synchronized void publish(String exchange, String routingKey, AMQP.BasicProperties properties, byte[] body)
            throws IOException, InterruptedException, TimeoutException {
        if (failed || !channel.isOpen()) throw new IOException("Publication channel unavailable");
        returned.set(false);
        boolean routed = false;
        try {
            channel.basicPublish(exchange, routingKey, true, properties, body);
            // basic.return precedes the corresponding confirm on this physical channel.
            routed = channel.waitForConfirms(CONFIRM_TIMEOUT_MS) && !returned.get();
            if (!routed) throw new IOException("Publication was not confirmed and routed");
        } finally {
            if (!routed) failed = true;
        }
    }
}
