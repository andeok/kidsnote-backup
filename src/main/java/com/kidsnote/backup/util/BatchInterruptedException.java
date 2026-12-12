package com.kidsnote.backup.util;

/**
 * Raised when the batch thread is interrupted (review H-5). Must NEVER be
 * swallowed by the per-source / per-job isolation catch blocks: it propagates
 * immediately out of the collection/delivery loops so the batch stops at once,
 * without consuming any delivery retry budget.
 */
public class BatchInterruptedException extends RuntimeException {

    public BatchInterruptedException() {
        super("Batch was interrupted");
    }

    public BatchInterruptedException(String message) {
        super(message);
    }
}
