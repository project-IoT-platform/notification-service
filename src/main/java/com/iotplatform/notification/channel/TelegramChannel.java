package com.iotplatform.notification.channel;

import com.iotplatform.notification.data.ChatLinks;
import com.iotplatform.notification.exception.DeliveryException;
import com.iotplatform.notification.model.Notification;
import com.iotplatform.notification.telegram.TelegramClient;

import java.io.IOException;
import java.util.Optional;

/** Отправляет уведомление в Telegram-чат владельца устройства. */
public class TelegramChannel implements Channel {
    private final TelegramClient telegram;
    private final ChatLinks links;

    public TelegramChannel(TelegramClient telegram, ChatLinks links) {
        this.telegram = telegram;
        this.links = links;
    }

    @Override
    public String name() {
        return "telegram";
    }

    @Override
    public boolean enabled() {
        return telegram.isConfigured();
    }

    @Override
    public Status send(Notification n) throws DeliveryException {
        return send(n, 0);
    }

    @Override
    public Status send(Notification n, long deadlineNanos) throws DeliveryException {
        Optional<Long> chatId = links.findChatId(n.userId());
        if (chatId.isEmpty()) return Status.NO_RECIPIENT;   // пользователь не писал боту
        try {
            String remaining = n.telegramText();
            while (!remaining.isEmpty()) {
                int end = Math.min(3800, remaining.length());
                if (end < remaining.length()) {
                    int newline = remaining.lastIndexOf('\n', end);
                    if (newline > 0) end = newline + 1;
                    if (Character.isHighSurrogate(remaining.charAt(end-1))) end--;
                }
                String part = remaining.substring(0,end);
                if (deadlineNanos == 0) telegram.sendBlocking(chatId.get(), part);
                else telegram.sendBlocking(chatId.get(), part, deadlineNanos);
                remaining = remaining.substring(end);
            }
        } catch (TelegramClient.Rejected e) {
            var kind = e.uncertain() ? DeliveryException.Kind.UNCERTAIN
                    : e.rateLimited() ? DeliveryException.Kind.TEMPORARY : DeliveryException.Kind.PERMANENT;
            throw new DeliveryException("Telegram rejected delivery", e, kind);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DeliveryException("Telegram interrupted", e, DeliveryException.Kind.UNCERTAIN);
        } catch (IOException e) {
            throw new DeliveryException("Telegram transport failure", e, DeliveryException.Kind.UNCERTAIN);
        }
        return Status.SENT;
    }
}