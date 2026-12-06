package com.iotplatform.notification.email;

import com.iotplatform.notification.config.Config;
import com.iotplatform.notification.exception.DeliveryException;
import com.iotplatform.notification.exception.DeliveryException.Kind;
import jakarta.mail.Authenticator;
import jakarta.mail.AuthenticationFailedException;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.PasswordAuthentication;
import jakarta.mail.SendFailedException;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeBodyPart;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMultipart;
import org.eclipse.angus.mail.smtp.SMTPTransport;

import javax.net.SocketFactory;
import java.io.IOException;
import java.io.UnsupportedEncodingException;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketException;
import java.util.Date;
import java.util.Properties;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Отправка писем по SMTP через Jakarta Mail: текстовая и HTML-части, везде UTF-8. Пароль нигде не логируется. */
public class SmtpEmailSender implements EmailSender {
    private static final System.Logger LOG = System.getLogger(SmtpEmailSender.class.getName());
    private final Config config;
    private final Session session;   // null, если SMTP не настроен

    public SmtpEmailSender(Config config) {
        this.config = config;
        this.session = config.smtpUsable() ? createSession(config) : null;
    }

    @Override
    public boolean isConfigured() {
        return session != null;
    }

    @Override
    public void send(String to, String subject, String html, String text) throws DeliveryException {
        if (session == null) {
            throw new DeliveryException("SMTP не настроен: " + String.join("; ", config.smtpProblems()));
        }
        try {
            Transport.send(build(session, to, subject, html, text));
        } catch (AddressException e) {
            throw new DeliveryException("Некорректный адрес получателя: " + e.getMessage(), e);
        } catch (AuthenticationFailedException e) {
            throw new DeliveryException("SMTP: сервер отклонил логин или пароль (" + root(e) + ")", e);
        } catch (SendFailedException e) {
            throw new DeliveryException("SMTP: сервер отклонил письмо или адрес получателя (" + root(e) + ")", e);
        } catch (MessagingException e) {
            throw new DeliveryException("SMTP: не удалось отправить письмо на " + config.smtpHost + ":"
                    + config.smtpPort + " (" + root(e) + ")", e);
        } catch (UnsupportedEncodingException e) {
            throw new DeliveryException("Ошибка кодировки письма", e);
        }
    }

    @Override
    public void send(String to, String subject, String html, String text, long deadlineNanos)
            throws DeliveryException {
        if (!isConfigured()) {
            throw new DeliveryException("SMTP не настроен", null, Kind.PERMANENT);
        }
        if (deadlineNanos - System.nanoTime() <= 0) {
            throw new DeliveryException("Срок отправки SMTP истёк до подключения", null, Kind.TEMPORARY);
        }
        // Angus использует этот сокет и для TLS. Даже если DNS завершится после
        // дедлайна, провайдер уже не сможет установить SMTP-соединение.
        Socket socket = new Socket();
        FutureTask<Void> task = new FutureTask<>(() -> {
            sendWithSocket(socket, to, subject, html, text);
            return null;
        });
        try (socket) {
            Thread.ofVirtual().name("broker-smtp").start(task);
            task.get(deadlineNanos - System.nanoTime(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            throw new DeliveryException("Срок отправки SMTP истёк", e, Kind.UNCERTAIN);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DeliveryException("Отправка SMTP прервана", e, Kind.UNCERTAIN);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof DeliveryException failure) {
                throw failure;
            }
            if (e.getCause() instanceof Error error) {
                throw error;
            }
            throw new DeliveryException("Ошибка SMTP", e, Kind.UNCERTAIN);
        } catch (IOException e) {
            throw new DeliveryException("Не удалось закрыть сокет SMTP", e, Kind.UNCERTAIN);
        } finally {
            task.cancel(true);
        }
    }

    private void sendWithSocket(Socket socket, String to, String subject, String html, String text)
            throws DeliveryException {
        Session boundedSession = createSession(config, new SingleSocketFactory(socket));
        boolean accepted = false;
        try {
            MimeMessage message = build(boundedSession, to, subject, html, text);
            try (SMTPTransport transport = (SMTPTransport) boundedSession.getTransport("smtp")) {
                boolean sending = false;
                try {
                    transport.connect();
                    sending = true;
                    transport.sendMessage(message, message.getAllRecipients());
                    accepted = true;
                } catch (MessagingException e) {
                    int code = transport.getLastReturnCode();
                    Kind kind;
                    if (code >= 500 && code < 600) {
                        kind = Kind.PERMANENT;
                    } else if (code >= 400 && code < 500) {
                        kind = Kind.TEMPORARY;
                    } else if (sending) {
                        kind = Kind.UNCERTAIN;
                    } else {
                        kind = e instanceof AuthenticationFailedException ? Kind.PERMANENT : Kind.TEMPORARY;
                    }
                    throw new DeliveryException("SMTP: ошибка доставки", e, kind);
                }
            }
        } catch (MessagingException | UnsupportedEncodingException e) {
            if (accepted) {
                LOG.log(System.Logger.Level.DEBUG, "SMTP принял письмо, закрытие соединения завершилось ошибкой");
                return;
            }
            throw new DeliveryException("SMTP: ошибка подготовки письма", e, Kind.PERMANENT);
        }
    }

    private MimeMessage build(Session session, String to, String subject, String html, String text)
            throws MessagingException, UnsupportedEncodingException {
        // проверка адреса до обращения к сети; перевод строки в адресе запрещён (защита от подмены заголовков)
        if (to == null || to.isBlank() || to.contains("\r") || to.contains("\n") || !to.contains("@")) {
            throw new AddressException("пустой адрес, нет «@» или перевод строки", String.valueOf(to));
        }
        InternetAddress recipient = new InternetAddress(to.trim(), true);
        recipient.validate();

        MimeMessage msg = new MimeMessage(session);
        msg.setFrom(new InternetAddress(config.smtpFrom, config.smtpFromName, "UTF-8"));
        msg.setRecipient(Message.RecipientType.TO, recipient);
        msg.setSubject(subject == null ? "" : subject.replaceAll("[\\r\\n]+", " ").trim(), "UTF-8");
        msg.setSentDate(new Date());
        msg.setHeader("Auto-Submitted", "auto-generated");

        if (html == null || html.isBlank()) {
            msg.setText(text, "UTF-8");
        } else {
            MimeBodyPart textPart = new MimeBodyPart();
            textPart.setText(text, "UTF-8");
            MimeBodyPart htmlPart = new MimeBodyPart();
            htmlPart.setText(html, "UTF-8", "html");
            MimeMultipart alternative = new MimeMultipart("alternative");   // клиент выбирает лучшую часть (HTML)
            alternative.addBodyPart(textPart);
            alternative.addBodyPart(htmlPart);
            msg.setContent(alternative);
        }
        msg.saveChanges();
        return msg;
    }

    private static Session createSession(Config c) {
        return createSession(c, null);
    }

    private static Session createSession(Config c, SocketFactory sockets) {
        Properties p = new Properties();
        p.put("mail.smtp.host", c.smtpHost);
        p.put("mail.smtp.port", String.valueOf(c.smtpPort));
        p.put("mail.smtp.connectiontimeout", String.valueOf(c.smtpTimeoutMs));
        p.put("mail.smtp.timeout", String.valueOf(c.smtpTimeoutMs));
        p.put("mail.smtp.writetimeout", String.valueOf(c.smtpTimeoutMs));
        p.put("mail.smtp.from", c.smtpFrom);
        p.put("mail.smtp.ssl.checkserveridentity", "true");
        if (sockets != null) {
            p.put("mail.smtp.socketFactory", sockets);
            p.put("mail.smtp.socketFactory.fallback", "false");
            p.put("mail.smtp.quitwait", "false");
        }
        if (c.smtpSecurity.equals("STARTTLS")) {
            p.put("mail.smtp.starttls.enable", "true");
            p.put("mail.smtp.starttls.required", "true");
        } else if (c.smtpSecurity.equals("SSL")) {
            p.put("mail.smtp.ssl.enable", "true");
        }
        if (c.smtpUser == null) {
            return Session.getInstance(p);
        }
        p.put("mail.smtp.auth", "true");
        return Session.getInstance(p, new Authenticator() {
            @Override
            protected PasswordAuthentication getPasswordAuthentication() {
                return new PasswordAuthentication(c.smtpUser, c.smtpPassword);
            }
        });
    }

    /** Angus подключает переданный сокет сам, сохраняя исходное имя для проверки TLS. */
    private static final class SingleSocketFactory extends SocketFactory {
        private final Socket socket;

        private SingleSocketFactory(Socket socket) {
            this.socket = socket;
        }

        @Override
        public Socket createSocket() {
            return socket;
        }

        @Override
        public Socket createSocket(String host, int port) throws IOException {
            throw new SocketException("Требуется неподключённый сокет SMTP");
        }

        @Override
        public Socket createSocket(String host, int port, InetAddress localAddress, int localPort) throws IOException {
            throw new SocketException("Требуется неподключённый сокет SMTP");
        }

        @Override
        public Socket createSocket(InetAddress host, int port) throws IOException {
            throw new SocketException("Требуется неподключённый сокет SMTP");
        }

        @Override
        public Socket createSocket(InetAddress host, int port, InetAddress localAddress, int localPort) throws IOException {
            throw new SocketException("Требуется неподключённый сокет SMTP");
        }
    }

    private static String root(Throwable t) {
        Throwable r = t;
        while (r.getCause() != null && r.getCause() != r) r = r.getCause();
        return r.getMessage() != null ? r.getMessage() : r.getClass().getSimpleName();
    }
}
