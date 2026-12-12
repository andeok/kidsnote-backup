package com.kidsnote.backup.service;

/** Counters of one collection run. Contains no sensitive data. */
public record CollectionSummary(int sourcesVisited, int photosCollected, int sourcesExpired, int sourcesFailed) {

    /** Legacy 3-arg constructor: no failures recorded ({@code sourcesFailed = 0}). */
    public CollectionSummary(int sourcesVisited, int photosCollected, int sourcesExpired) {
        this(sourcesVisited, photosCollected, sourcesExpired, 0);
    }

    @Override
    public String toString() {
        return "CollectionSummary[sourcesVisited=" + sourcesVisited + ", photosCollected=" + photosCollected
                + ", sourcesExpired=" + sourcesExpired + ", sourcesFailed=" + sourcesFailed + "]";
    }
}
