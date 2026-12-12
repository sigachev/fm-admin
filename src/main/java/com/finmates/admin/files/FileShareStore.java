package com.finmates.admin.files;

import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;

import javax.sql.DataSource;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Shares and their files, in the main DB. Plain JDBC with its own idempotent schema: the main EMF runs
 * ddl-auto=validate outside dev, so a JPA entity would need the table to exist first.
 */
@Repository
public class FileShareStore {

    public record Share(long id, String token, String title, Instant expiresAt, boolean disabled,
                        String createdBy, Instant createdAt, String passwordHash) {
        public boolean openAt(Instant now) {
            return !disabled && (expiresAt == null || expiresAt.isAfter(now));
        }
    }

    public record ShareSummary(Share share, int fileCount, long totalBytes, long downloads) {
    }

    /**
     * videoStatus (videos only, else null): PENDING / RUNNING while the MP4 copy is being made, READY (an MP4 copy,
     * or the original when it already plays everywhere), UNSUPPORTED (can't be made without re-encoding), FAILED.
     */
    public record SharedFile(long id, long shareId, String title, String fileName, String contentType,
                             long sizeBytes, String storageName, int position, long downloads,
                             Instant lastDownloadAt, Instant createdAt,
                             String videoStatus, String videoNote, Long videoBytes) {
        public SharedFile(long id, long shareId, String title, String fileName, String contentType, long sizeBytes,
                          String storageName, int position, long downloads, Instant lastDownloadAt, Instant createdAt) {
            this(id, shareId, title, fileName, contentType, sizeBytes, storageName, position, downloads,
                    lastDownloadAt, createdAt, null, null, null);
        }
    }

    private static final String SCHEMA = """
            CREATE TABLE IF NOT EXISTS admin_file_share (
                id BIGSERIAL PRIMARY KEY,
                token VARCHAR(40) NOT NULL UNIQUE,
                title VARCHAR(200) NOT NULL,
                expires_at TIMESTAMPTZ,
                disabled BOOLEAN NOT NULL DEFAULT FALSE,
                created_by VARCHAR(100),
                created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
            );
            CREATE TABLE IF NOT EXISTS admin_file_share_file (
                id BIGSERIAL PRIMARY KEY,
                share_id BIGINT NOT NULL REFERENCES admin_file_share(id) ON DELETE CASCADE,
                title VARCHAR(200) NOT NULL,
                file_name VARCHAR(255) NOT NULL,
                content_type VARCHAR(150),
                size_bytes BIGINT NOT NULL,
                storage_name VARCHAR(64) NOT NULL,
                position INT NOT NULL DEFAULT 0,
                downloads BIGINT NOT NULL DEFAULT 0,
                last_download_at TIMESTAMPTZ,
                created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
            );
            CREATE INDEX IF NOT EXISTS idx_admin_file_share_file_share ON admin_file_share_file (share_id);
            ALTER TABLE admin_file_share ADD COLUMN IF NOT EXISTS password_hash VARCHAR(100);
            ALTER TABLE admin_file_share_file ADD COLUMN IF NOT EXISTS video_status VARCHAR(20);
            ALTER TABLE admin_file_share_file ADD COLUMN IF NOT EXISTS video_note VARCHAR(300);
            ALTER TABLE admin_file_share_file ADD COLUMN IF NOT EXISTS video_bytes BIGINT;
            """;

    private final JdbcTemplate jdbc;

    public FileShareStore(@Qualifier("mainDataSource") DataSource mainDataSource) {
        this.jdbc = new JdbcTemplate(mainDataSource);
    }

    @PostConstruct
    void createSchema() {
        for (String sql : SCHEMA.split(";")) {
            if (!sql.isBlank()) jdbc.execute(sql);
        }
    }

    private static final RowMapper<Share> SHARE = (rs, i) -> new Share(
            rs.getLong("id"), rs.getString("token"), rs.getString("title"), instant(rs.getTimestamp("expires_at")),
            rs.getBoolean("disabled"), rs.getString("created_by"), instant(rs.getTimestamp("created_at")),
            rs.getString("password_hash"));

    private static final RowMapper<SharedFile> FILE = (rs, i) -> new SharedFile(
            rs.getLong("id"), rs.getLong("share_id"), rs.getString("title"), rs.getString("file_name"),
            rs.getString("content_type"), rs.getLong("size_bytes"), rs.getString("storage_name"), rs.getInt("position"),
            rs.getLong("downloads"), instant(rs.getTimestamp("last_download_at")), instant(rs.getTimestamp("created_at")),
            rs.getString("video_status"), rs.getString("video_note"), (Long) rs.getObject("video_bytes", Long.class));

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }

    private static Timestamp ts(Instant i) {
        return i == null ? null : Timestamp.from(i);
    }

    public List<ShareSummary> listShares() {
        return jdbc.query("""
                SELECT s.*, COUNT(f.id) AS file_count, COALESCE(SUM(f.size_bytes), 0) AS total_bytes,
                       COALESCE(SUM(f.downloads), 0) AS downloads
                FROM admin_file_share s LEFT JOIN admin_file_share_file f ON f.share_id = s.id
                GROUP BY s.id ORDER BY s.created_at DESC, s.id DESC
                """, (rs, i) -> new ShareSummary(SHARE.mapRow(rs, i), rs.getInt("file_count"),
                rs.getLong("total_bytes"), rs.getLong("downloads")));
    }

    public Optional<Share> share(long id) {
        return jdbc.query("SELECT * FROM admin_file_share WHERE id = ?", SHARE, id).stream().findFirst();
    }

    public Optional<Share> shareByToken(String token) {
        return jdbc.query("SELECT * FROM admin_file_share WHERE token = ?", SHARE, token).stream().findFirst();
    }

    public Share createShare(String token, String title, Instant expiresAt, String createdBy, String passwordHash) {
        var keys = new GeneratedKeyHolder();
        jdbc.update(c -> {
            PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO admin_file_share (token, title, expires_at, created_by, password_hash) VALUES (?, ?, ?, ?, ?)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, token);
            ps.setString(2, title);
            ps.setTimestamp(3, ts(expiresAt));
            ps.setString(4, createdBy);
            ps.setString(5, passwordHash);
            return ps;
        }, keys);
        return share(((Number) keys.getKeys().get("id")).longValue()).orElseThrow();
    }

    public void updateShare(long id, String title, Instant expiresAt, boolean disabled) {
        jdbc.update("UPDATE admin_file_share SET title = ?, expires_at = ?, disabled = ? WHERE id = ?",
                title, ts(expiresAt), disabled, id);
    }

    public void setPassword(long id, String passwordHash) {
        jdbc.update("UPDATE admin_file_share SET password_hash = ? WHERE id = ?", passwordHash, id);
    }

    public void deleteShare(long id) {
        jdbc.update("DELETE FROM admin_file_share WHERE id = ?", id);
    }

    public List<SharedFile> files(long shareId) {
        return jdbc.query("SELECT * FROM admin_file_share_file WHERE share_id = ? ORDER BY position, id", FILE, shareId);
    }

    public Optional<SharedFile> file(long shareId, long fileId) {
        return jdbc.query("SELECT * FROM admin_file_share_file WHERE share_id = ? AND id = ?", FILE, shareId, fileId)
                .stream().findFirst();
    }

    public SharedFile addFile(long shareId, String title, String fileName, String contentType, long size, String storageName) {
        var keys = new GeneratedKeyHolder();
        jdbc.update(c -> {
            PreparedStatement ps = c.prepareStatement("""
                    INSERT INTO admin_file_share_file (share_id, title, file_name, content_type, size_bytes, storage_name, position)
                    VALUES (?, ?, ?, ?, ?, ?, (SELECT COALESCE(MAX(position), 0) + 1 FROM admin_file_share_file WHERE share_id = ?))
                    """, Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1, shareId);
            ps.setString(2, title);
            ps.setString(3, fileName);
            ps.setString(4, contentType);
            ps.setLong(5, size);
            ps.setString(6, storageName);
            ps.setLong(7, shareId);
            return ps;
        }, keys);
        return file(shareId, ((Number) keys.getKeys().get("id")).longValue()).orElseThrow();
    }

    public void renameFile(long shareId, long fileId, String title) {
        jdbc.update("UPDATE admin_file_share_file SET title = ? WHERE share_id = ? AND id = ?", title, shareId, fileId);
    }

    /** Moves a file up (-1) or down (+1) by swapping positions with its neighbour. */
    public void moveFile(long shareId, long fileId, int direction) {
        List<SharedFile> list = files(shareId);
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).id() != fileId) continue;
            int j = i + direction;
            if (j < 0 || j >= list.size()) return;
            List<SharedFile> reordered = new java.util.ArrayList<>(list);
            reordered.set(i, list.get(j));
            reordered.set(j, list.get(i));
            for (int p = 0; p < reordered.size(); p++) {
                jdbc.update("UPDATE admin_file_share_file SET position = ? WHERE id = ?", p + 1, reordered.get(p).id());
            }
            return;
        }
    }

    public void deleteFile(long shareId, long fileId) {
        jdbc.update("DELETE FROM admin_file_share_file WHERE share_id = ? AND id = ?", shareId, fileId);
    }

    public Optional<SharedFile> fileById(long fileId) {
        return jdbc.query("SELECT * FROM admin_file_share_file WHERE id = ?", FILE, fileId).stream().findFirst();
    }

    public void setVideo(long fileId, String status, String note, Long bytes) {
        jdbc.update("UPDATE admin_file_share_file SET video_status = ?, video_note = ?, video_bytes = ? WHERE id = ?",
                status, note == null ? null : note.substring(0, Math.min(300, note.length())), bytes, fileId);
    }

    /** Files that may still need an MP4 copy: never looked at, or cut off by a restart. */
    public List<SharedFile> filesAwaitingVideo() {
        return jdbc.query("""
                SELECT * FROM admin_file_share_file
                WHERE video_status IS NULL OR video_status IN ('PENDING', 'RUNNING') ORDER BY id
                """, FILE);
    }

    public void countDownload(long fileId) {
        jdbc.update("UPDATE admin_file_share_file SET downloads = downloads + 1, last_download_at = NOW() WHERE id = ?", fileId);
    }
}
