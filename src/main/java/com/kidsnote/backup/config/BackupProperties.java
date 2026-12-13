package com.kidsnote.backup.config;

import java.nio.file.Path;
import java.nio.file.Paths;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Runtime configuration of the collection / delivery / cleanup engine
 * (SPEC.md 5.1-5.3), bound from {@code app.backup.*}.
 *
 * <p>Environment bindings (application.yml / docker-compose.yml):
 * {@code APP_STAGING_DIR} -> stagingDir, {@code APP_OUTBOX_DIR} -> outboxBaseDir.
 * No field here ever holds credentials; the class only carries paths, base
 * URLs, pacing delays and retry policy.</p>
 */
@ConfigurationProperties(prefix = "app.backup")
public class BackupProperties {

    /** Local staging directory for downloaded photos (default ./staging, env APP_STAGING_DIR). */
    private Path stagingDir = Paths.get("./staging");

    /** Base directory every SFTP_OUTBOX target directory must stay inside (default ./outbox, env APP_OUTBOX_DIR). */
    private Path outboxBaseDir = Paths.get("./outbox");

    /** Kidsnote API base URL. */
    private String kidsnoteBaseUrl = "https://www.kidsnote.com";

    /** Naver MYBOX API base URL. */
    private String naverMyboxBaseUrl = "https://mybox.naver.com";

    /**
     * Microsoft identity platform OAuth 2.0 token endpoint used to refresh
     * OneDrive access tokens (channel 3-B).
     */
    private String onedriveOauthTokenUrl = "https://login.microsoftonline.com/common/oauth2/v2.0/token";

    /** Microsoft Graph API v1.0 base URL (channel 3-B). */
    private String onedriveGraphBaseUrl = "https://graph.microsoft.com/v1.0";

    /** Random pause between two collection sources, lower bound (ms). */
    private long sourceDelayMinMs = 15_000L;

    /** Random pause between two collection sources, upper bound (ms). */
    private long sourceDelayMaxMs = 45_000L;

    /** Random jitter before each image download, lower bound (ms). */
    private long imageDelayMinMs = 500L;

    /** Random jitter before each image download, upper bound (ms). */
    private long imageDelayMaxMs = 1_500L;

    /** Forced-cleanup age of unfinished photos (days, SPEC.md 5.3). */
    private int stagingRetentionDays = 14;

    /** Maximum retry attempts for a retryable delivery failure (SPEC.md 5.2). */
    private int maxRetryCount = 10;

    /** Whether the @Scheduled batch triggers are active (tests override to false). */
    private boolean schedulingEnabled = true;

    /**
     * SSRF guard (H-6): when {@code false} (production default) only
     * {@code https} URLs whose host does NOT resolve to a loopback / any-local /
     * site-local / link-local / multicast / unique-local address are allowed for
     * external downloads and upload URLs. Local {@code HttpServer} unit tests
     * override this to {@code true}.
     */
    private boolean allowLocalUrls = false;

    /**
     * Maximum accepted size of one downloaded media file (bytes, default
     * 200 MiB = 209,715,200). The larger cap covers kidsnote videos
     * ({@code attached_video}/{@code attached_videos}), which are typically
     * far bigger than photos.
     */
    private long maxDownloadBytes = 200L * 1024L * 1024L;

    /**
     * Whether kidsnote videos ({@code attached_video} / {@code attached_videos})
     * are collected in addition to photos (default {@code true},
     * {@code kidsnote-include-videos}). Video entries get their own
     * {@code report_vid_} / {@code album_vid_} id namespace so they can
     * never collide with image ids.
     */
    private boolean kidsnoteIncludeVideos = true;

    /**
     * Safety cap for DRF-style {@code next} pagination: maximum number of
     * pages fetched per feed (reports / albums) in one collection run
     * (default 3, {@code kidsnote-max-pages-per-feed}).
     */
    private int kidsnoteMaxPagesPerFeed = 3;

    /**
     * Backfill safety cap: maximum pages fetched per feed (reports / albums)
     * when a manual batch runs with an explicit {@code sinceDate}
     * (default 50 = up to 1,000 report + 1,000 album entries at page_size 20,
     * {@code kidsnote-backfill-max-pages-per-feed}). The incremental run
     * keeps using {@link #kidsnoteMaxPagesPerFeed}.
     */
    private int kidsnoteBackfillMaxPagesPerFeed = 50;

    /**
     * Whether the outbox drain monitor ({@code @Scheduled} poll over ACTIVE
     * {@code SFTP_OUTBOX} targets that alerts when a device synced the outbox
     * empty) is active. Default {@code true}
     * ({@code app.backup.outbox-monitor-enabled}).
     */
    private boolean outboxMonitorEnabled = true;

    /**
     * Poll interval AND initial delay of the outbox drain monitor (ms,
     * default 60,000 = {@code app.backup.outbox-monitor-delay-ms}).
     */
    private long outboxMonitorDelayMs = 60_000L;

    /**
     * Per-source cooldown (seconds) between two user-triggered manual backups
     * of the same source ({@code app.backup.manual-source-backup-cooldown-seconds},
     * default 300 = 5 minutes). {@code 0} or less disables the cooldown.
     */
    private long manualSourceBackupCooldownSeconds = 300L;

    public Path getStagingDir() {
        return stagingDir;
    }

    public void setStagingDir(Path stagingDir) {
        this.stagingDir = stagingDir;
    }

    public Path getOutboxBaseDir() {
        return outboxBaseDir;
    }

    public void setOutboxBaseDir(Path outboxBaseDir) {
        this.outboxBaseDir = outboxBaseDir;
    }

    public String getKidsnoteBaseUrl() {
        return kidsnoteBaseUrl;
    }

    public void setKidsnoteBaseUrl(String kidsnoteBaseUrl) {
        this.kidsnoteBaseUrl = kidsnoteBaseUrl;
    }

    public String getNaverMyboxBaseUrl() {
        return naverMyboxBaseUrl;
    }

    public void setNaverMyboxBaseUrl(String naverMyboxBaseUrl) {
        this.naverMyboxBaseUrl = naverMyboxBaseUrl;
    }

    public String getOnedriveOauthTokenUrl() {
        return onedriveOauthTokenUrl;
    }

    public void setOnedriveOauthTokenUrl(String onedriveOauthTokenUrl) {
        this.onedriveOauthTokenUrl = onedriveOauthTokenUrl;
    }

    public String getOnedriveGraphBaseUrl() {
        return onedriveGraphBaseUrl;
    }

    public void setOnedriveGraphBaseUrl(String onedriveGraphBaseUrl) {
        this.onedriveGraphBaseUrl = onedriveGraphBaseUrl;
    }

    public long getSourceDelayMinMs() {
        return sourceDelayMinMs;
    }

    public void setSourceDelayMinMs(long sourceDelayMinMs) {
        this.sourceDelayMinMs = sourceDelayMinMs;
    }

    public long getSourceDelayMaxMs() {
        return sourceDelayMaxMs;
    }

    public void setSourceDelayMaxMs(long sourceDelayMaxMs) {
        this.sourceDelayMaxMs = sourceDelayMaxMs;
    }

    public long getImageDelayMinMs() {
        return imageDelayMinMs;
    }

    public void setImageDelayMinMs(long imageDelayMinMs) {
        this.imageDelayMinMs = imageDelayMinMs;
    }

    public long getImageDelayMaxMs() {
        return imageDelayMaxMs;
    }

    public void setImageDelayMaxMs(long imageDelayMaxMs) {
        this.imageDelayMaxMs = imageDelayMaxMs;
    }

    public int getStagingRetentionDays() {
        return stagingRetentionDays;
    }

    public void setStagingRetentionDays(int stagingRetentionDays) {
        this.stagingRetentionDays = stagingRetentionDays;
    }

    public int getMaxRetryCount() {
        return maxRetryCount;
    }

    public void setMaxRetryCount(int maxRetryCount) {
        this.maxRetryCount = maxRetryCount;
    }

    public boolean isSchedulingEnabled() {
        return schedulingEnabled;
    }

    public void setSchedulingEnabled(boolean schedulingEnabled) {
        this.schedulingEnabled = schedulingEnabled;
    }

    public boolean isAllowLocalUrls() {
        return allowLocalUrls;
    }

    public void setAllowLocalUrls(boolean allowLocalUrls) {
        this.allowLocalUrls = allowLocalUrls;
    }

    public long getMaxDownloadBytes() {
        return maxDownloadBytes;
    }

    public void setMaxDownloadBytes(long maxDownloadBytes) {
        this.maxDownloadBytes = maxDownloadBytes;
    }

    public boolean isKidsnoteIncludeVideos() {
        return kidsnoteIncludeVideos;
    }

    public void setKidsnoteIncludeVideos(boolean kidsnoteIncludeVideos) {
        this.kidsnoteIncludeVideos = kidsnoteIncludeVideos;
    }

    public int getKidsnoteMaxPagesPerFeed() {
        return kidsnoteMaxPagesPerFeed;
    }

    public void setKidsnoteMaxPagesPerFeed(int kidsnoteMaxPagesPerFeed) {
        this.kidsnoteMaxPagesPerFeed = kidsnoteMaxPagesPerFeed;
    }

    public int getKidsnoteBackfillMaxPagesPerFeed() {
        return kidsnoteBackfillMaxPagesPerFeed;
    }

    public void setKidsnoteBackfillMaxPagesPerFeed(int kidsnoteBackfillMaxPagesPerFeed) {
        this.kidsnoteBackfillMaxPagesPerFeed = kidsnoteBackfillMaxPagesPerFeed;
    }

    public boolean isOutboxMonitorEnabled() {
        return outboxMonitorEnabled;
    }

    public void setOutboxMonitorEnabled(boolean outboxMonitorEnabled) {
        this.outboxMonitorEnabled = outboxMonitorEnabled;
    }

    public long getOutboxMonitorDelayMs() {
        return outboxMonitorDelayMs;
    }

    public void setOutboxMonitorDelayMs(long outboxMonitorDelayMs) {
        this.outboxMonitorDelayMs = outboxMonitorDelayMs;
    }

    public long getManualSourceBackupCooldownSeconds() {
        return manualSourceBackupCooldownSeconds;
    }

    public void setManualSourceBackupCooldownSeconds(long manualSourceBackupCooldownSeconds) {
        this.manualSourceBackupCooldownSeconds = manualSourceBackupCooldownSeconds;
    }

    @Override
    public String toString() {
        return "BackupProperties[stagingDir=" + stagingDir + ", outboxBaseDir=" + outboxBaseDir
                + ", kidsnoteBaseUrl=" + kidsnoteBaseUrl + ", naverMyboxBaseUrl=" + naverMyboxBaseUrl
                + ", onedriveOauthTokenUrl=" + onedriveOauthTokenUrl + ", onedriveGraphBaseUrl=" + onedriveGraphBaseUrl
                + ", sourceDelayMs=[" + sourceDelayMinMs + "," + sourceDelayMaxMs + "]"
                + ", imageDelayMs=[" + imageDelayMinMs + "," + imageDelayMaxMs + "]"
                + ", stagingRetentionDays=" + stagingRetentionDays + ", maxRetryCount=" + maxRetryCount
                + ", schedulingEnabled=" + schedulingEnabled + "]";
    }
}
