package com.iotplatform.notification.exception;

/** Ошибка доставки по одному каналу. */
public class DeliveryException extends Exception {
    public enum Kind { TEMPORARY, PERMANENT, UNCERTAIN }

    private final Kind kind;

    public DeliveryException(String message) {
        this(message, null);
    }

    public DeliveryException(String message, Throwable cause) {
        this(message, cause, Kind.PERMANENT);
    }

    public DeliveryException(String message, Throwable cause, Kind kind) {
        super(message, cause);
        this.kind = kind;
    }

    public Kind kind() {
        return kind;
    }
}
