package com.kidsnote.backup.channel;

/**
 * Wraps every channel-handler failure with an {@link ErrorCategory}
 * (AGENTS.md 2.3). Messages must be static/safe by contract: handlers must
 * never embed PATs, session ids, signed URLs or decrypted config values.
 */
public class DeliveryException extends RuntimeException {

    private final ErrorCategory category;

    public DeliveryException(ErrorCategory category, String message) {
        super(message);
        this.category = category;
    }

    public DeliveryException(ErrorCategory category, String message, Throwable cause) {
        super(message, cause);
        this.category = category;
    }

    public ErrorCategory category() {
        return category;
    }

    @Override
    public String toString() {
        return "DeliveryException[category=" + category + ", message=" + getMessage() + "]";
    }
}
