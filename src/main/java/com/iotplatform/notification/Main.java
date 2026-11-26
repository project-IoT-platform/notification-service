package com.iotplatform.notification;

import com.iotplatform.notification.api.ApiServer;
import com.iotplatform.notification.broker.RabbitMqConsumer;
import com.iotplatform.notification.channel.Channel;
import com.iotplatform.notification.channel.Dispatcher;
import com.iotplatform.notification.channel.EmailChannel;
import com.iotplatform.notification.channel.TelegramChannel;
import com.iotplatform.notification.config.Config;
import com.iotplatform.notification.data.HttpCoreData;
import com.iotplatform.notification.email.EmailRenderer;
import com.iotplatform.notification.email.SmtpEmailSender;
import com.iotplatform.notification.service.DigestScheduler;
import com.iotplatform.notification.service.NotificationService;
import com.iotplatform.notification.telegram.TelegramBot;
import com.iotplatform.notification.telegram.TelegramClient;

import com.iotplatform.notification.client.CoreClient;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Точка входа сервиса уведомлений: читает настройки, собирает все части и запускает бота и HTTP-приёмник. */
public class Main {
    public static void main(String[] args) throws Exception {
        System.setProperty("java.net.preferIPv4Stack", "true");

        Config config = Config.fromEnvironment();
        CoreClient core = new CoreClient(config.coreUrl, config.notificationDataToken);
        HttpCoreData data = new HttpCoreData(core);

        // каналы доставки
        TelegramClient telegram = new TelegramClient(
                config.telegramToken, config.telegramApiUrl, config.telegramProxy);
        SmtpEmailSender sender = new SmtpEmailSender(config);
        if (!telegram.isConfigured()) System.out.println("Telegram выключен: не задан TELEGRAM_BOT_TOKEN");
        if (config.smtpHost == null) {
            System.out.println("Email выключен: не задан SMTP_HOST");
        } else if (!sender.isConfigured()) {
            System.out.println("Email выключен из-за ошибок настройки: " + String.join("; ", config.smtpProblems()));
        }

        ExecutorService pool = Executors.newFixedThreadPool(4, r -> {
            Thread t = new Thread(r, "notification-sender");
            t.setDaemon(true);
            return t;
        });
        Dispatcher dispatcher = new Dispatcher(List.<Channel>of(
                new TelegramChannel(telegram, data),
                new EmailChannel(sender, new EmailRenderer(config), data)), pool, data);   // + очередь

        // раз в 15 секунд отправляет накопленные события общими сводками
        DigestScheduler digests = new DigestScheduler(data, dispatcher, config.zone);


        NotificationService service = new NotificationService(
                data, data, data, data, dispatcher, data);
        TelegramBot bot = new TelegramBot(telegram, service, data, data, config.zone);


        ApiServer api = new ApiServer(config.httpPort, service, sender, config.notificationDataToken);
        var consumer = new RabbitMqConsumer();
        try {
            consumer.start(config.rabbitMqUri, service, dispatcher);
            digests.start();
            bot.start();
            api.start();
        } catch (Exception e) {
            consumer.close();
            bot.stop();
            api.stop();
            digests.stop();
            pool.shutdownNow();
            throw e;
        }
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            consumer.close();
            bot.stop();
            api.stop();
            digests.stop();
            pool.shutdown();
        }));
        System.out.println("Сервис уведомлений запущен на порту " + config.httpPort);
    }
}