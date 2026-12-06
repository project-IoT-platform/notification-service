package com.iotplatform.notification.channel;

import com.iotplatform.notification.data.PlatformData;
import com.iotplatform.notification.data.EventDeliveryStore.ResetMail;
import com.iotplatform.notification.email.EmailRenderer;
import com.iotplatform.notification.email.EmailSender;
import com.iotplatform.notification.exception.DeliveryException;
import com.iotplatform.notification.model.Notification;
import com.iotplatform.notification.model.User;

import java.util.Optional;

/** Отправляет письмо на email владельца устройства (только для типов с byEmail). */
public class EmailChannel implements Channel {
    private final EmailSender sender;
    private final EmailRenderer renderer;
    private final PlatformData platform;

    public EmailChannel(EmailSender sender, EmailRenderer renderer, PlatformData platform) {
        this.sender = sender;
        this.renderer = renderer;
        this.platform = platform;
    }

    @Override
    public String name() {
        return "email";
    }

    @Override
    public boolean enabled() {
        return sender.isConfigured();
    }

    @Override
    public Status send(Notification n) throws DeliveryException {
        return send(n, 0);
    }

    @Override
    public Status send(Notification n, long deadlineNanos) throws DeliveryException {
        if (!n.type().byEmail()) return Status.SKIPPED;
        Optional<User> user = platform.findUser(n.userId());
        if (user.isEmpty() || user.get().email() == null || user.get().email().isBlank()) {
            return Status.NO_RECIPIENT;
        }
        EmailRenderer.Mail mail;
        try {
            mail = renderer.render(n);
        } catch (RuntimeException e) {
            throw new DeliveryException("Не удалось сформировать письмо: " + e.getMessage(), e);
        }
        if (deadlineNanos == 0) sender.send(user.get().email(), mail.subject(), mail.html(), mail.text());
        else sender.send(user.get().email(), mail.subject(), mail.html(), mail.text(), deadlineNanos);
        return Status.SENT;
    }

    Status sendPasswordReset(ResetMail mail, long deadlineNanos) throws DeliveryException {
        if (!enabled()) {
            throw new DeliveryException("SMTP unavailable for password recovery", null, DeliveryException.Kind.TEMPORARY);
        }
        String password = mail.resetLink();
        if (!password.matches("[A-Za-z0-9_-]{43}")) {
            throw new DeliveryException("Invalid recovery password", null, DeliveryException.Kind.PERMANENT);
        }
        EmailRenderer.Mail rendered = renderer.renderPasswordReset(password);
        sender.send(mail.email(), rendered.subject(), rendered.html(), rendered.text(), deadlineNanos);
        return Status.SENT;
    }
}