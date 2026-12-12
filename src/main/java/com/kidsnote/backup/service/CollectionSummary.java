package com.kidsnote.backup.service;

/** Counters of one collection run. Contains no sensitive data. */
public record CollectionSummary(int sourcesVisited, int photosCollected, int sourcesExpired) {

    @Override
    public String toString() {
        return "CollectionSummary[sourcesVisited=" + sourcesVisited + ", photosCollected=" + photosCollected
                + ", sourcesExpired=" + sourcesExpired + "]";
    }
}
