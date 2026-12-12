-- Kidsnote Auto-Backup Service - SQLite schema (SPEC.md section 4)
-- All statements are idempotent (IF NOT EXISTS) so re-running is safe.
--
-- SECURITY (AGENTS.md 1.1): kidsnote account credentials (username/email/
-- password) must NEVER be stored. kidsnote_sources only keeps AES-256-GCM
-- encrypted child_id / session_id produced by CryptoService.

-- 4.1 users: service accounts only (invite-code based signup, BCrypt hash)
CREATE TABLE IF NOT EXISTS users (
    user_id         INTEGER PRIMARY KEY AUTOINCREMENT,
    username        TEXT    NOT NULL UNIQUE,
    password_hash   TEXT    NOT NULL,
    role            TEXT    NOT NULL CHECK (role IN ('ADMIN', 'USER')),
    alert_webhook_url TEXT,
    created_at      TEXT    NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now'))
);

-- 4.2 invite_codes: invite-only signup management
CREATE TABLE IF NOT EXISTS invite_codes (
    code        TEXT PRIMARY KEY,
    created_by  INTEGER NOT NULL REFERENCES users (user_id),
    used_by     INTEGER REFERENCES users (user_id),
    expires_at  TEXT,
    created_at  TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now'))
);
CREATE INDEX IF NOT EXISTS idx_invite_codes_used_by ON invite_codes (used_by);

-- 4.3 kidsnote_sources: collection source per child.
-- NOTE: no kidsnote username/email/password columns by design (zero-credential storage).
CREATE TABLE IF NOT EXISTS kidsnote_sources (
    source_id             INTEGER PRIMARY KEY AUTOINCREMENT,
    owner_user_id         INTEGER NOT NULL REFERENCES users (user_id),
    label                 TEXT,
    encrypted_child_id    TEXT    NOT NULL,
    encrypted_session_id  TEXT    NOT NULL,
    status                TEXT    NOT NULL CHECK (status IN ('ACTIVE', 'EXPIRED', 'PAUSED')),
    last_checked_at       TEXT,
    created_at            TEXT    NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now'))
);
CREATE INDEX IF NOT EXISTS idx_kidsnote_sources_owner  ON kidsnote_sources (owner_user_id);
CREATE INDEX IF NOT EXISTS idx_kidsnote_sources_status ON kidsnote_sources (status);

-- 4.4 delivery_targets: per-channel delivery instance (encrypted config only)
CREATE TABLE IF NOT EXISTS delivery_targets (
    target_id              INTEGER PRIMARY KEY AUTOINCREMENT,
    owner_user_id          INTEGER NOT NULL REFERENCES users (user_id),
    label                  TEXT,
    channel_type           TEXT    NOT NULL CHECK (channel_type IN ('SFTP_OUTBOX', 'NAVER_MYBOX', 'ONEDRIVE', 'GOOGLE_DRIVE', 'TELEGRAM')),
    encrypted_config_json  TEXT    NOT NULL,
    status                 TEXT    NOT NULL CHECK (status IN ('ACTIVE', 'AUTH_FAILED', 'QUOTA_FULL', 'PAUSED')),
    created_at             TEXT    NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now'))
);
CREATE INDEX IF NOT EXISTS idx_delivery_targets_owner ON delivery_targets (owner_user_id);
CREATE INDEX IF NOT EXISTS idx_delivery_targets_status ON delivery_targets (status);

-- 4.5 subscriptions: source <-> target N:M mapping
CREATE TABLE IF NOT EXISTS subscriptions (
    source_id  INTEGER NOT NULL REFERENCES kidsnote_sources (source_id),
    target_id  INTEGER NOT NULL REFERENCES delivery_targets (target_id),
    enabled    INTEGER NOT NULL CHECK (enabled IN (0, 1)),
    PRIMARY KEY (source_id, target_id)
);
CREATE INDEX IF NOT EXISTS idx_subscriptions_target ON subscriptions (target_id);

-- 4.6 collected_photos: collected original photos
CREATE TABLE IF NOT EXISTS collected_photos (
    photo_id     INTEGER PRIMARY KEY AUTOINCREMENT,
    source_id    INTEGER NOT NULL REFERENCES kidsnote_sources (source_id),
    report_id    TEXT,
    image_id     TEXT    NOT NULL,
    taken_at     TEXT,
    file_name    TEXT,
    staging_path TEXT,
    created_at   TEXT    NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now')),
    UNIQUE (source_id, image_id)
);
-- UNIQUE(source_id, image_id) already provides the left-prefix index on source_id,
-- so no separate idx_collected_photos_source index is needed.

-- 4.7 delivery_jobs: photo x target delivery queue
CREATE TABLE IF NOT EXISTS delivery_jobs (
    job_id         INTEGER PRIMARY KEY AUTOINCREMENT,
    photo_id       INTEGER NOT NULL REFERENCES collected_photos (photo_id),
    target_id      INTEGER NOT NULL REFERENCES delivery_targets (target_id),
    status         TEXT    NOT NULL CHECK (status IN ('PENDING', 'SUCCESS', 'FAILED', 'EXPIRED')),
    retry_count    INTEGER NOT NULL DEFAULT 0 CHECK (retry_count >= 0),
    next_retry_at  TEXT,
    last_error     TEXT,
    updated_at     TEXT    NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now')),
    UNIQUE (photo_id, target_id)
);
CREATE INDEX IF NOT EXISTS idx_delivery_jobs_status    ON delivery_jobs (status);
CREATE INDEX IF NOT EXISTS idx_delivery_jobs_target    ON delivery_jobs (target_id);
CREATE INDEX IF NOT EXISTS idx_delivery_jobs_next_retry ON delivery_jobs (next_retry_at);
