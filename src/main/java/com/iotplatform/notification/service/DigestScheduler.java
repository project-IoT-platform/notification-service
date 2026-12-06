package com.iotplatform.notification.service;

import com.iotplatform.notification.channel.Channel;
import com.iotplatform.notification.channel.Dispatcher;
import com.iotplatform.notification.data.DeliveryStore;
import com.iotplatform.notification.model.Digests;
import com.iotplatform.notification.model.Notification;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Раз в TICK_SECONDS смотрит очередь накопленных событий и отправляет сводки.
 * Правило: сводка уходит, когда с момента ПЕРВОГО накопленного события прошло не меньше выбранного интервала
 * (то есть событие ждёт не дольше интервала, а всё, что пришло за это время, едет одним письмом).
 * Один тик за раз (один поток), поэтому одну и ту же группу дважды не отправить.
 * Если отправка не удалась (SMTP или Telegram недоступны), события остаются в очереди и повторяются через минуту.
 */
public class DigestScheduler {
    private static final System.Logger LOG = System.getLogger(DigestScheduler.class.getName());

    static final int TICK_SECONDS = 15;
    static final int BATCH = 500;
    static final Duration RETENTION = Duration.ofDays(7);
    static final Duration RETRY_DELAY = Duration.ofMinutes(1);

    private final DeliveryStore store;
    private final Dispatcher dispatcher;
    private final ZoneId zone;
    private final Map<String, Instant> retryAfter = new HashMap<>();
    private ScheduledExecutorService scheduler;

    public DigestScheduler(DeliveryStore store, Dispatcher dispatcher, ZoneId zone) {
        this.store = store;
        this.dispatcher = dispatcher;
        this.zone = zone;
    }

    public void start() {
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "digest-scheduler");
            t.setDaemon(true);
            return t;
        });
        scheduler.scheduleWithFixedDelay(() -> {
            try {
                tick(Instant.now());
            } catch (Exception t) {   // планировщик не должен умирать от одной ошибки
                LOG.log(System.Logger.Level.ERROR, "Ошибка планировщика сводок", t);
            }
        }, TICK_SECONDS, TICK_SECONDS, TimeUnit.SECONDS);
    }

    public void stop() {
        if (scheduler != null) scheduler.shutdownNow();
    }

    /** Один проход. Открыт для тестов: время передаётся снаружи. */
    public synchronized void tick(Instant now) {
        List<DeliveryStore.Group> groups;
        try {
            groups = store.pendingGroups();
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.ERROR, "Не удалось прочитать очередь уведомлений: " + e.getMessage());
            return;
        }
        for (DeliveryStore.Group g : groups) {
            try {
                flushIfDue(g, now);
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.ERROR, "Сводка для " + g.userId() + "/" + g.channel() + ": " + e);
            }
        }
        try {
            store.purgeOlderThan(now.minus(RETENTION));
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "Не удалось очистить старые события: " + e.getMessage());
        }
    }

    private void flushIfDue(DeliveryStore.Group g, Instant now) {
        String key = g.userId() + "/" + g.channel();
        Instant retryAt = retryAfter.get(key);
        if (retryAt != null && retryAt.isAfter(now)) return;

        int interval = store.intervalSeconds(g.userId(), g.channel());   // актуальная настройка, а не на момент постановки
        if (g.oldest().plusSeconds(interval).isAfter(now)) return;       // ещё не время

        List<DeliveryStore.Buffered> items = store.pending(g.userId(), g.channel(), BATCH);
        if (items.isEmpty()) return;
        List<Notification> events = new ArrayList<>();
        List<Long> ids = new ArrayList<>();
        for (DeliveryStore.Buffered b : items) {
            if (!Dispatcher.suppressed(b.notification())) events.add(b.notification());
            ids.add(b.id());
        }
        // одно событие уходит как есть (привычный вид письма), несколько — общей сводкой
        if (events.isEmpty()) { store.delete(ids); return; }
        Notification toSend = Digests.build(g.userId(), events, zone, now);

        Dispatcher.Result result = dispatcher.deliverVia(g.channel(), toSend);
        if (result.status() == Channel.Status.FAILED) {
            retryAfter.put(key, now.plus(RETRY_DELAY));
            LOG.log(System.Logger.Level.WARNING, "Сводка " + key + " не отправлена, повтор через "
                    + RETRY_DELAY.toSeconds() + " с: " + result.error());
            return;
        }
        retryAfter.remove(key);
        store.delete(ids);
        LOG.log(System.Logger.Level.INFO, "Сводка " + key + ": событий " + events.size() + ", итог " + result.status());
    }
}
