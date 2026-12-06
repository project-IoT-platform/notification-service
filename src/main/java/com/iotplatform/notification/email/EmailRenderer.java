package com.iotplatform.notification.email;

import com.iotplatform.notification.config.Config;
import com.iotplatform.notification.model.Notification;
import com.iotplatform.notification.model.NotificationType;
import com.iotplatform.notification.model.Digests;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/** Превращает уведомление в письмо: тема, HTML (по шаблону из файла) и текстовая версия. */
public class EmailRenderer {
    public record Mail(String subject, String html, String text) {}

    private static final String TEMPLATE_RESOURCE = "/templates/email-notification.html";
    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss");
    private static final String FONT = "font-family:Arial,Helvetica,sans-serif;";

    private final Config config;
    private final String template;

    public EmailRenderer(Config config) {
        this.config = config;
        this.template = loadTemplate();
    }

    public Mail render(Notification n) {
        String eventTime = TIME_FORMAT.withZone(config.zone).format(n.time()) + " (" + config.zone.getId() + ")";
        String subject = (config.platformName + ": " + n.type().title()
                + (n.deviceName().isBlank() ? "" : " — " + n.deviceName())).replaceAll("[\\r\\n]+", " ").trim();
        Optional<String> url = config.deviceUrl(n.deviceId());
        boolean digest = n.type() == NotificationType.DIGEST;
        String content;
        String plain;
        if (n.type() == NotificationType.USER_REGISTERED) {
            String id = n.userId().toString();
            content = secretBlock("Ваш ID для подтверждения регистрации", id)
                    + "<p>Введите этот ID в форме подтверждения почты, чтобы завершить регистрацию.</p>";
            plain = "Ваш ID для подтверждения регистрации: " + id + "\nВведите его в форме подтверждения почты.";
        } else {
            content = "<table role=\"presentation\" width=\"100%\">" + (digest ? digestRows(n.details()) :
                    "<tr><td style=\"padding:12px;line-height:1.6\">" + TemplateEngine.escapeHtml(n.telegramText()).replace("\n", "<br>") + "</td></tr>") + "</table>";
            plain = digest ? digestText(n) : n.telegramText();
        }
        content += "<p style=\"color:#71617e;font-size:13px\">Время события: " + TemplateEngine.escapeHtml(eventTime) + "</p>";
        return mail(subject, n.type().title(), n.type() == NotificationType.USER_REGISTERED ? "Завершите создание аккаунта IoT Core." : n.description(), content + url.map(EmailRenderer::linkBlock).orElse(""), plain + "\n\nВремя события: " + eventTime + url.map(u -> "\nУстройство: " + u).orElse(""));
    }

    public Mail renderPasswordReset(String password) {
        String instructions = "Используйте новый пароль для входа в личный кабинет. После первого входа он станет вашим постоянным паролем.";
        String ignore = "Если вы не запрашивали восстановление, проигнорируйте письмо.";
        return mail("Восстановление пароля IoT Core", "Восстановление пароля", "Вы запросили восстановление пароля для своего аккаунта.",
                secretBlock("Ваш новый пароль", password) + "<p>" + instructions + "</p><p>" + ignore + "</p>",
                "Ваш новый пароль: " + password + "\n" + instructions + "\n" + ignore);
    }

    private Mail mail(String subject, String title, String description, String content, String text) {
        return new Mail(subject, TemplateEngine.render(template, Map.of("subject", subject, "platformName", config.platformName,
                "title", title, "description", description), Map.of("content", content)), text);
    }

    private static String secretBlock(String label, String value) {
        return "<div style=\"background:#f3edff;border-radius:12px;padding:20px;text-align:center\"><p style=\"color:#6941c6\">"
                + TemplateEngine.escapeHtml(label) + "</p><p style=\"font-family:monospace;font-size:18px;font-weight:bold;word-break:break-all\">"
                + TemplateEngine.escapeHtml(value) + "</p></div>";
    }

    private static String digestRows(Map<String, String> details) {
        StringBuilder rows = new StringBuilder();
        details.forEach((key, value) -> {
            boolean heading = Digests.isSectionHeading(key) && value.isEmpty();
            rows.append("<tr><td colspan=\"2\" style=\"")
                    .append(FONT)
                    .append(heading
                            ? "padding:18px 0 8px;font-size:17px;font-weight:bold;color:#6941c6;"
                            : "padding:9px 0;border-bottom:1px solid #e6e9ef;font-size:14px;color:#1b2430;")
                    .append("\">").append(TemplateEngine.escapeHtml(heading ? (key.equals(Digests.TELEMETRY_SECTION) ? "📊 " : "📟 ") + key + ":" : value).replace("\n", "<br>")).append("</td></tr>");
        });
        return rows.toString();
    }

    private static String digestText(Notification n) {
        StringBuilder text = new StringBuilder("🔔 "+n.type().title()).append("\n").append(n.description());
        n.details().forEach((key, value) -> {
            if (Digests.isSectionHeading(key) && value.isEmpty()) text.append("\n\n").append(key.equals(Digests.TELEMETRY_SECTION) ? "📊 " : "📟 ").append(key).append(":");
            else text.append("\n• ").append(value);
        });
        return text.toString();
    }

    private static String detailsRows(Map<String, String> details) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> d : details.entrySet()) {
            if (d.getKey().equals("episodeId")) continue;
            sb.append("<tr><td style=\"padding:10px 0;border-bottom:1px solid #e6e9ef;").append(FONT)
                    .append("font-size:14px;color:#5b6577;\">").append(TemplateEngine.escapeHtml(d.getKey()))
                    .append("</td><td align=\"right\" style=\"padding:10px 0;border-bottom:1px solid #e6e9ef;")
                    .append(FONT).append("font-size:14px;font-weight:bold;color:#1b2430;\">")
                    .append(TemplateEngine.escapeHtml(d.getValue())).append("</td></tr>");
        }
        return sb.toString();
    }

    private static String linkBlock(String url) {
        return "<table role=\"presentation\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\" style=\"margin-top:28px;\">"
                + "<tr><td bgcolor=\"#6941c6\" style=\"background-color:#6941c6;border-radius:6px;\">"
                + "<a href=\"" + TemplateEngine.escapeHtml(url) + "\" target=\"_blank\" "
                + "style=\"display:inline-block;padding:12px 26px;" + FONT
                + "font-size:14px;font-weight:bold;color:#ffffff;text-decoration:none;\">Открыть устройство</a>"
                + "</td></tr></table>";
    }

    private static String loadTemplate() {
        try (InputStream in = EmailRenderer.class.getResourceAsStream(TEMPLATE_RESOURCE)) {
            if (in == null) throw new IllegalStateException("Не найден шаблон письма " + TEMPLATE_RESOURCE);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("Не удалось прочитать шаблон письма", e);
        }
    }
}