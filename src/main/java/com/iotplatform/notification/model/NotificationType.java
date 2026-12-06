package com.iotplatform.notification.model;

/**
 * Тип уведомления: заголовок, бейдж и цвет акцента в письме, нужно ли слать письмо.
 * В Telegram идут все типы. По почте: регистрация устройства, регистрация пользователя,
 * низкий заряд батареи, отклонение показателей и сводка.
 * Чтобы добавить новый тип, добавьте константу сюда и метод в Notifications.
 *
 * ИЗМЕНЕНО: добавлен признак batchable. Если пользователь выбрал частоту «раз в N минут/часов/дней»,
 * копятся только batchable-типы. Остальные всегда уходят сразу: ID для подтверждения регистрации
 * нельзя задерживать, а статус пользователь запрашивает кнопкой и ждёт ответа.
 */
public enum NotificationType {
    DEVICE_PENDING("Обнаружено новое устройство!", "Регистрация", "#1e88e5", true, false),
    DEVICE_REGISTERED("Устройство зарегистрировано", "Регистрация", "#1e88e5", true, true),
    USER_REGISTERED("ID для подтверждения регистрации", "Аккаунт", "#5e35b1", true, false),
    LOW_BATTERY("Низкий заряд батареи", "Батарея", "#f9a825", true, true),
    TELEMETRY_ALERT("Отклонение показателей", "Предупреждение", "#e53935", true, true),
    DEVICE_STATUS("Статус устройства", "Статус", "#43a047", false, false),
    // НОВОЕ: общая сводка событий за период (собирается из накопленных уведомлений, сама не копится)
    DIGEST("Уведомления", "Уведомления", "#00acc1", true, false);

    private final String title;
    private final String badge;
    private final String accentColor;
    private final boolean byEmail;
    private final boolean batchable;

    NotificationType(String title, String badge, String accentColor, boolean byEmail, boolean batchable) {
        this.title = title;
        this.badge = badge;
        this.accentColor = accentColor;
        this.byEmail = byEmail;
        this.batchable = batchable;
    }

    public String title() { return title; }
    public String badge() { return badge; }
    public String accentColor() { return accentColor; }
    public boolean byEmail() { return byEmail; }
    /** Можно ли задерживать уведомление и отправлять в общей сводке. */
    public boolean batchable() { return batchable; }
}