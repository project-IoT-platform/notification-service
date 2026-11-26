package com.iotplatform.notification.broker;

import com.fasterxml.jackson.databind.*;
import com.iotplatform.notification.channel.Dispatcher;
import com.iotplatform.notification.service.EventHandler;
import com.iotplatform.notification.service.NotificationService;
import com.rabbitmq.client.*;

import java.util.*;

/** Принимает события IoT Core версии 1 с ручным подтверждением обработки. */
public final class RabbitMqConsumer implements AutoCloseable {
    private static final System.Logger LOG = System.getLogger(RabbitMqConsumer.class.getName());
    private final ObjectMapper mapper = new ObjectMapper();
    private Connection connection;
    private Channel channel;

    public void start(String uri, NotificationService service, Dispatcher dispatcher)
            throws Exception {
        var factory = new ConnectionFactory();
        factory.setUri(uri);
        factory.setAutomaticRecoveryEnabled(true);
        factory.setTopologyRecoveryEnabled(true);
        try {
            connection = factory.newConnection("notification-service");
            channel = connection.createChannel();
            channel.exchangeDeclare("iot.events", "topic", true);
            channel.queueDeclare("notification.events.dlq", true, false, false, null);
            channel.queueDeclare(
                    "notification.events",
                    true,
                    false,
                    false,
                    Map.of(
                            "x-dead-letter-exchange",
                            "",
                            "x-dead-letter-routing-key",
                            "notification.events.dlq"));
            channel.queueBind("notification.events", "iot.events", "notification.*");
            channel.basicQos(1);
            Channel consumerChannel = channel;
            consumerChannel.basicConsume(
                    "notification.events",
                    false,
                    (tag, delivery) -> {
                        long id = delivery.getEnvelope().getDeliveryTag();
                        try {
                            JsonNode event = mapper.readTree(delivery.getBody());
                            UUID.fromString(event.path("eventId").asText());
                            String type = event.path("type").asText();
                            if (!event.path("version").equals(mapper.getNodeFactory().numberNode(1))
                                    || !event.path("payload").isObject()
                                    || !delivery.getEnvelope()
                                    .getRoutingKey()
                                    .equals("notification." + type)) {
                                throw new IllegalArgumentException("Invalid event envelope");
                            }
                            dispatcher.processSynchronously(
                                    () -> EventHandler.handle(type, event.get("payload"), service));
                        } catch (Exception e) {
                            LOG.log(System.Logger.Level.ERROR, "Event failed; sent to DLQ", e);
                            consumerChannel.basicNack(id, false, false);
                            return;
                        }
                        consumerChannel.basicAck(id, false);
                    },
                    tag -> LOG.log(System.Logger.Level.WARNING, "Consumer cancelled: " + tag));
        } catch (Exception e) {
            close();
            throw e;
        }
    }

    @Override
    public void close() {
        try {
            if (channel != null && channel.isOpen()) channel.close();
        } catch (Exception e) {
            LOG.log(System.Logger.Level.WARNING, "Channel close failed", e);
        }
        try {
            if (connection != null && connection.isOpen()) connection.close();
        } catch (Exception e) {
            LOG.log(System.Logger.Level.WARNING, "Connection close failed", e);
        }
    }
}


