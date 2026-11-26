package com.iotplatform.notification.channel;

import com.iotplatform.notification.data.DeliveryStore;
import com.iotplatform.notification.exception.DeliveryException;
import com.iotplatform.notification.model.Notification;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/**
 * Рассылает уведомление по всем каналам. Ошибка одного канала не мешает другим: она пишется в лог.
 * send() работает в фоне (SMTP медленный, нельзя задерживать ответ IoT Core).
 * Executor передаётся снаружи: в Main это пул потоков, в тестах Runnable::run (всё выполняется сразу).
 *
 * DeliveryStore учитывает выбранная пользователем частота. Для канала с частотой > 0
 * уведомления типов batchable не отправляются, а кладутся в очередь; сводку из очереди отправляет DigestScheduler
 * через deliverVia().
 */
public class Dispatcher {
    private static final System.Logger LOG = System.getLogger(Dispatcher.class.getName());

    public record Result(String channel, Channel.Status status, String error) {}

    private final List<Channel> channels;
    private final Executor executor;
    private final DeliveryStore store;

    public Dispatcher(List<Channel> channels, Executor executor, DeliveryStore store) {
        this.channels = List.copyOf(channels);
        this.executor = executor;
        this.store = Objects.requireNonNull(store);
    }

    private final ThreadLocal<Boolean> synchronous = new ThreadLocal<>();

    public void processSynchronously(Runnable action) {
        synchronous.set(true);
        try { action.run(); } finally { synchronous.remove(); }
    }

    public void send(Notification n) {
        if (Boolean.TRUE.equals(synchronous.get())) {
            if (deliver(n).stream().anyMatch(r -> r.status() == Channel.Status.FAILED))
                throw new IllegalStateException("Notification delivery failed");
            return;
        }
        try {
            executor.execute(() -> deliver(n));
        } catch (RejectedExecutionException e) {
            LOG.log(System.Logger.Level.WARNING, "Уведомление не отправлено: сервис останавливается");
        }
    }

    /** Синхронная доставка; никогда не бросает исключений, результат по каждому каналу в списке. */
    public List<Result> deliver(Notification n) {
        List<Result> results = new ArrayList<>();
        for (Channel channel : channels) {
            // канал настроен на сводки -> событие уходит в очередь, а не в канал
            if (channel.enabled() && shouldQueue(channel, n)) {
                try {
                    store.enqueue(channel.name(), n);
                    results.add(new Result(channel.name(), Channel.Status.SKIPPED, "в очереди на сводку"));
                    continue;
                } catch (RuntimeException e) {
                    // очередь недоступна: лучше отправить сразу, чем потерять событие
                    LOG.log(System.Logger.Level.ERROR, "Не удалось поставить в очередь, шлём сразу: " + e);
                }
            }
            results.add(sendVia(channel, n));
        }
        StringBuilder line = new StringBuilder("Уведомление " + n.type() + " для пользователя " + n.userId() + ":");
        for (Result r : results) line.append(' ').append(r.channel()).append('=').append(r.status());
        LOG.log(System.Logger.Level.INFO, line.toString());
        return results;
    }

    /** синхронная отправка в один канал по имени, минуя очередь (для DigestScheduler). Не бросает исключений. */
    public Result deliverVia(String channelName, Notification n) {
        for (Channel channel : channels) {
            if (channel.name().equals(channelName)) return sendVia(channel, n);
        }
        return new Result(channelName, Channel.Status.DISABLED, "канал не найден");
    }

    private boolean shouldQueue(Channel channel, Notification n) {
        if (!n.type().batchable()) return false;
        // в почту идут не все типы; те, что в неё не идут, копить незачем
        if (channel.name().equals("email") && !n.type().byEmail()) return false;
        try {
            return store.intervalSeconds(n.userId(), channel.name()) > 0;
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.ERROR, "Не удалось прочитать частоту уведомлений, шлём сразу: " + e);
            return false;
        }
    }

    private Result sendVia(Channel channel, Notification n) {
        try {
            if (!channel.enabled()) {
                return new Result(channel.name(), Channel.Status.DISABLED, null);
            }
            return new Result(channel.name(), channel.send(n), null);
        } catch (DeliveryException e) {
            LOG.log(System.Logger.Level.ERROR, "Не удалось отправить " + n.type()
                    + " по каналу " + channel.name() + ": " + e.getMessage());
            return new Result(channel.name(), Channel.Status.FAILED, e.getMessage());
        } catch (Exception e) {
            LOG.log(System.Logger.Level.ERROR, "Непредвиденная ошибка канала " + channel.name(), e);
            return new Result(channel.name(), Channel.Status.FAILED, String.valueOf(e));
        }
    }
}