package com.iotplatform.notification.data;

import com.iotplatform.notification.model.Notification;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * НОВОЕ: частота уведомлений по каналам и очередь накопленных событий.
 * Канал = "email" или "telegram" (то же, что Channel.name()).
 * Частота 0 секунд означает «сразу» (поведение по умолчанию, как было раньше).
 */
public interface DeliveryStore {

    /** Через сколько секунд после первого накопленного события отправлять сводку. 0 = сразу. */
    int intervalSeconds(UUID userId, String channel);

    /** Частота по обоим каналам: ключи "email" и "telegram", отсутствующие равны 0. */
    Map<String, Integer> intervals(UUID userId);

    void saveInterval(UUID userId, String channel, int seconds);

    /** Кладёт уведомление в очередь канала пользователя. */
    void enqueue(String channel, Notification n);

    /** Все пары (пользователь, канал), по которым есть накопленные события. */
    List<Group> pendingGroups();

    /** Накопленные события группы по возрастанию времени постановки в очередь, не больше limit штук. */
    List<Buffered> pending(UUID userId, String channel, int limit);

    /** Удаляет отправленные события. */
    void delete(Collection<Long> ids);

    /** Удаляет события старше cutoff (чтобы очередь не росла бесконечно, если канал давно не работает). */
    void purgeOlderThan(Instant cutoff);

    /** oldest = когда в очередь попало самое старое событие, count = сколько их. */
    record Group(UUID userId, String channel, Instant oldest, int count) {}

    record Buffered(long id, Notification notification) {}
}
