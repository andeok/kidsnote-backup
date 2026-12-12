package com.kidsnote.backup.service;

/** Counters of one delivery run. Contains no sensitive data. */
public record DeliverySummary(int processed, int succeeded, int failed, int skippedShortCircuited) {

    @Override
    public String toString() {
        return "DeliverySummary[processed=" + processed + ", succeeded=" + succeeded + ", failed=" + failed
                + ", skippedShortCircuited=" + skippedShortCircuited + "]";
    }
}
