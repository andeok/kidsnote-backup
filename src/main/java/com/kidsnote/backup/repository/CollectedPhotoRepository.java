package com.kidsnote.backup.repository;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import com.kidsnote.backup.domain.CollectedPhoto;

/**
 * JDBC repository for {@code collected_photos} (SPEC.md 4.6).
 *
 * <p>Pure {@link JdbcTemplate} over SQLite. {@code staging_path} is nullable
 * in schema.sql on purpose (no {@code NOT NULL}): {@link #clearStagingPath}
 * sets it back to {@code NULL} after the staging file was removed, so a
 * cleaned photo is no longer a cleanup candidate.</p>
 */
@Repository
public class CollectedPhotoRepository {

    private static final String COLUMNS =
            "photo_id, source_id, report_id, image_id, taken_at, file_name, staging_path, created_at";

    private static final RowMapper<CollectedPhoto> ROW_MAPPER = (rs, rowNum) -> new CollectedPhoto(
            rs.getLong("photo_id"),
            rs.getLong("source_id"),
            rs.getString("report_id"),
            rs.getString("image_id"),
            TimestampCodec.parse(rs.getString("taken_at")),
            rs.getString("file_name"),
            rs.getString("staging_path"),
            TimestampCodec.parse(rs.getString("created_at")));

    private final JdbcTemplate jdbcTemplate;

    public CollectedPhotoRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * Idempotent insert on the UNIQUE {@code (source_id, image_id)} constraint.
     *
     * <p>Uses {@code ON CONFLICT(source_id, image_id) DO NOTHING} (not
     * {@code INSERT OR IGNORE}) so that ONLY the unique conflict is swallowed:
     * FK / NOT NULL / CHECK violations still fail immediately with a
     * {@code DataIntegrityViolationException}.</p>
     *
     * @return the persisted record (with generated {@code photo_id} and
     *         {@code created_at}) when a new row was inserted;
     *         {@link Optional#empty()} when the pair already existed
     *         (the existing row is left untouched)
     */
    public Optional<CollectedPhoto> insertOrIgnore(CollectedPhoto photo) {
        int inserted = jdbcTemplate.update(
                "INSERT INTO collected_photos"
                        + " (source_id, report_id, image_id, taken_at, file_name, staging_path)"
                        + " VALUES (?, ?, ?, ?, ?, ?)"
                        + " ON CONFLICT(source_id, image_id) DO NOTHING",
                photo.sourceId(),
                photo.reportId(),
                photo.imageId(),
                photo.takenAt() == null ? null : TimestampCodec.format(photo.takenAt()),
                photo.fileName(),
                photo.stagingPath());
        if (inserted == 0) {
            return Optional.empty();
        }
        return findBySourceIdAndImageId(photo.sourceId(), photo.imageId());
    }

    public Optional<CollectedPhoto> findById(long photoId) {
        List<CollectedPhoto> result = jdbcTemplate.query(
                "SELECT " + COLUMNS + " FROM collected_photos WHERE photo_id = ?", ROW_MAPPER, photoId);
        return result.stream().findFirst();
    }

    public Optional<CollectedPhoto> findBySourceIdAndImageId(long sourceId, String imageId) {
        List<CollectedPhoto> result = jdbcTemplate.query(
                "SELECT " + COLUMNS + " FROM collected_photos WHERE source_id = ? AND image_id = ?",
                ROW_MAPPER, sourceId, imageId);
        return result.stream().findFirst();
    }

    /**
     * Photos whose staging file can be deleted now: {@code staging_path} is
     * still set, at least one delivery job exists, and NO job is in a
     * non-SUCCESS state (i.e. every job succeeded). A photo with one SUCCESS
     * and one FAILED job is NOT cleanable — the failed channel must still be
     * able to retry from the staging file (AGENTS.md 4, scenario 2).
     */
    public List<CollectedPhoto> findCleanablePhotos() {
        return jdbcTemplate.query(
                "SELECT p.photo_id, p.source_id, p.report_id, p.image_id, p.taken_at, p.file_name,"
                        + " p.staging_path, p.created_at"
                        + " FROM collected_photos p"
                        + " WHERE p.staging_path IS NOT NULL"
                        + "   AND EXISTS (SELECT 1 FROM delivery_jobs j WHERE j.photo_id = p.photo_id)"
                        + "   AND NOT EXISTS (SELECT 1 FROM delivery_jobs j"
                        + "                   WHERE j.photo_id = p.photo_id AND j.status <> 'SUCCESS')"
                        + " ORDER BY p.photo_id",
                ROW_MAPPER);
    }

    /**
     * Photos eligible for the 14-day forced cleanup (SPEC.md 5.3):
     * {@code staging_path} is still set, {@code created_at} is older than
     * {@code cutoff}, and the photo is unfinished — either at least one job is
     * still non-SUCCESS, or the photo has no delivery jobs at all.
     */
    public List<CollectedPhoto> findExpiredUnfinishedPhotos(Instant cutoff) {
        Objects.requireNonNull(cutoff, "cutoff must not be null");
        return jdbcTemplate.query(
                "SELECT p.photo_id, p.source_id, p.report_id, p.image_id, p.taken_at, p.file_name,"
                        + " p.staging_path, p.created_at"
                        + " FROM collected_photos p"
                        + " WHERE p.staging_path IS NOT NULL"
                        + "   AND p.created_at < ?"
                        + "   AND (NOT EXISTS (SELECT 1 FROM delivery_jobs j WHERE j.photo_id = p.photo_id)"
                        + "        OR EXISTS (SELECT 1 FROM delivery_jobs j"
                        + "                    WHERE j.photo_id = p.photo_id AND j.status <> 'SUCCESS'))"
                        + " ORDER BY p.photo_id",
                ROW_MAPPER, TimestampCodec.format(cutoff));
    }

    /**
     * Clears {@code staging_path} after the staging file was deleted.
     * Allowed because schema.sql declares {@code staging_path TEXT} without
     * {@code NOT NULL}.
     *
     * @return number of affected rows (1 on success, 0 when the photo does not exist)
     */
    public int clearStagingPath(long photoId) {
        return jdbcTemplate.update(
                "UPDATE collected_photos SET staging_path = NULL WHERE photo_id = ?", photoId);
    }

    /**
     * Owner-scoped count of photos collected since {@code since} (dashboard
     * "recent photos", SPEC.md 6.2) — joined through {@code kidsnote_sources}
     * so only the owner's own photos are ever counted (parameter binding only).
     */
    public long countByOwnerUserIdSince(long ownerUserId, Instant since) {
        Objects.requireNonNull(since, "since must not be null");
        Long count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM collected_photos p"
                        + " JOIN kidsnote_sources s ON s.source_id = p.source_id"
                        + " WHERE s.owner_user_id = ? AND p.created_at >= ?",
                Long.class, ownerUserId, TimestampCodec.format(since));
        return count == null ? 0 : count;
    }

    /** Staging file paths of all photos of one source (safe source deletion). */
    public List<String> findStagingPathsBySourceId(long sourceId) {
        return jdbcTemplate.queryForList(
                "SELECT staging_path FROM collected_photos WHERE source_id = ? AND staging_path IS NOT NULL",
                String.class, sourceId);
    }

    /** @return number of affected rows (FK-safe cascade for source deletion) */
    public int deleteBySourceId(long sourceId) {
        return jdbcTemplate.update("DELETE FROM collected_photos WHERE source_id = ?", sourceId);
    }
}
