package com.kidsnote.backup.service;

/** Counters of one staging cleanup run. Contains no sensitive data. */
public record CleanupSummary(int stagingFilesDeleted, int photosForceExpired) {

    @Override
    public String toString() {
        return "CleanupSummary[stagingFilesDeleted=" + stagingFilesDeleted + ", photosForceExpired="
                + photosForceExpired + "]";
    }
}
