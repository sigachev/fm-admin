package com.finmates.admin.analytics;

import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import javax.sql.DataSource;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Writes visits to the main DB. Plain JDBC with its own idempotent schema, like FileShareStore. */
@Repository
public class VisitStore {

    public record View(UUID id, String path, String title, Instant startedAt, long activeMs, int scrollPct) {
    }

    public record Event(UUID id, String name, String detail, Instant at) {
    }

    /** What the visitor agreed to, and when (kept with the visit as proof). Null on a visit from a place where no yes is needed. */
    public record Consent(int version, Instant at) {
    }

    public record Hit(UUID sessionId, UUID visitorId, Instant at, GeoLookup.Place place, String ip, VisitRules.Device device,
                      Integer screenWidth, Integer screenHeight, String osVersion, String model, String language, String timezone, VisitRules.Source source, String campaign,
                      boolean team, Consent consent, List<View> views, List<Event> events) {
    }

    private static final String SCHEMA = """
            CREATE TABLE IF NOT EXISTS analytics_session (
                id UUID PRIMARY KEY,
                visitor_id UUID NOT NULL,
                user_id BIGINT,
                started_at TIMESTAMPTZ NOT NULL,
                last_seen_at TIMESTAMPTZ NOT NULL,
                new_visitor BOOLEAN NOT NULL,
                country CHAR(2),
                region VARCHAR(120),
                city VARCHAR(120),
                lat DOUBLE PRECISION,
                lon DOUBLE PRECISION,
                ip_short VARCHAR(45),
                device VARCHAR(10) NOT NULL,
                browser VARCHAR(40) NOT NULL,
                os VARCHAR(40) NOT NULL,
                screen_width INT,
                language VARCHAR(20),
                timezone VARCHAR(60),
                source VARCHAR(100) NOT NULL,
                channel VARCHAR(20) NOT NULL,
                campaign VARCHAR(100),
                bot BOOLEAN NOT NULL DEFAULT FALSE,
                team BOOLEAN NOT NULL DEFAULT FALSE,
                consent_version SMALLINT,
                consented_at TIMESTAMPTZ
            );
            CREATE TABLE IF NOT EXISTS analytics_page_view (
                id UUID PRIMARY KEY,
                session_id UUID NOT NULL REFERENCES analytics_session(id) ON DELETE CASCADE,
                path VARCHAR(300) NOT NULL,
                title VARCHAR(200),
                started_at TIMESTAMPTZ NOT NULL,
                active_ms BIGINT NOT NULL DEFAULT 0,
                scroll_pct SMALLINT NOT NULL DEFAULT 0
            );
            CREATE TABLE IF NOT EXISTS analytics_event (
                id UUID PRIMARY KEY,
                session_id UUID NOT NULL REFERENCES analytics_session(id) ON DELETE CASCADE,
                name VARCHAR(40) NOT NULL,
                at TIMESTAMPTZ NOT NULL
            );
            ALTER TABLE analytics_session ALTER COLUMN consent_version DROP NOT NULL;
            ALTER TABLE analytics_session ALTER COLUMN consented_at DROP NOT NULL;
            ALTER TABLE analytics_session ADD COLUMN IF NOT EXISTS screen_height INT;
            ALTER TABLE analytics_session ADD COLUMN IF NOT EXISTS browser_version VARCHAR(10);
            ALTER TABLE analytics_session ADD COLUMN IF NOT EXISTS os_version VARCHAR(10);
            ALTER TABLE analytics_session ADD COLUMN IF NOT EXISTS device_model VARCHAR(60);
            ALTER TABLE analytics_event ADD COLUMN IF NOT EXISTS detail VARCHAR(100);
            CREATE INDEX IF NOT EXISTS idx_analytics_event_session ON analytics_event (session_id);
            CREATE INDEX IF NOT EXISTS idx_analytics_session_started ON analytics_session (started_at);
            CREATE INDEX IF NOT EXISTS idx_analytics_session_seen ON analytics_session (last_seen_at);
            CREATE INDEX IF NOT EXISTS idx_analytics_session_visitor ON analytics_session (visitor_id);
            CREATE INDEX IF NOT EXISTS idx_analytics_session_user ON analytics_session (user_id);
            CREATE INDEX IF NOT EXISTS idx_analytics_page_view_session ON analytics_page_view (session_id, started_at);
            CREATE INDEX IF NOT EXISTS idx_analytics_page_view_path ON analytics_page_view (path, started_at)
            """;

    private final JdbcTemplate jdbc;

    public VisitStore(@Qualifier("mainDataSource") DataSource mainDataSource) {
        this.jdbc = new JdbcTemplate(mainDataSource);
    }

    @PostConstruct
    void createSchema() {
        for (String sql : SCHEMA.split(";")) {
            if (!sql.isBlank()) jdbc.execute(sql);
        }
    }

    /** Safe to repeat: a page's totals only ever grow, and a visit keeps its first source and place. */
    public void save(Hit h) {
        Instant start = h.views().stream().map(View::startedAt).min(Instant::compareTo).orElse(h.at());
        jdbc.update("""
                INSERT INTO analytics_session AS s (id, visitor_id, started_at, last_seen_at, new_visitor, country, region, city,
                    lat, lon, ip_short, device, browser, os, screen_width, language, timezone, source, channel, campaign, bot, team,
                    consent_version, consented_at, screen_height, browser_version, os_version, device_model)
                VALUES (?, ?, ?, ?, NOT EXISTS (SELECT 1 FROM analytics_session o WHERE o.visitor_id = ? AND o.id <> ?),
                    ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (id) DO UPDATE SET
                    last_seen_at = GREATEST(s.last_seen_at, EXCLUDED.last_seen_at),
                    started_at = LEAST(s.started_at, EXCLUDED.started_at),
                    country = COALESCE(s.country, EXCLUDED.country),
                    region = CASE WHEN s.country IS NULL THEN EXCLUDED.region ELSE s.region END,
                    city = CASE WHEN s.country IS NULL THEN EXCLUDED.city ELSE s.city END,
                    lat = CASE WHEN s.country IS NULL THEN EXCLUDED.lat ELSE s.lat END,
                    lon = CASE WHEN s.country IS NULL THEN EXCLUDED.lon ELSE s.lon END,
                    team = s.team OR EXCLUDED.team,
                    os_version = COALESCE(EXCLUDED.os_version, s.os_version),
                    device_model = COALESCE(s.device_model, EXCLUDED.device_model)
                WHERE s.visitor_id = EXCLUDED.visitor_id
                """,
                h.sessionId(), h.visitorId(), Timestamp.from(start), Timestamp.from(h.at()), h.visitorId(), h.sessionId(),
                h.place().country(), h.place().region(), h.place().city(), h.place().lat(), h.place().lon(), h.ip(),
                h.device().type(), h.device().browser(), h.device().os(), h.screenWidth(), h.language(), h.timezone(),
                h.source().source(), h.source().channel(), h.campaign(), h.device().bot(), h.team(),
                h.consent() == null ? null : h.consent().version(), h.consent() == null ? null : Timestamp.from(h.consent().at()),
                h.screenHeight(), h.device().version(), h.osVersion(), h.model());
        jdbc.batchUpdate("""
                INSERT INTO analytics_page_view AS v (id, session_id, path, title, started_at, active_ms, scroll_pct)
                SELECT ?, s.id, ?, ?, ?, ?, ? FROM analytics_session s WHERE s.id = ? AND s.visitor_id = ?
                ON CONFLICT (id) DO UPDATE SET
                    active_ms = GREATEST(v.active_ms, EXCLUDED.active_ms),
                    scroll_pct = GREATEST(v.scroll_pct, EXCLUDED.scroll_pct),
                    title = COALESCE(EXCLUDED.title, v.title)
                WHERE v.session_id = EXCLUDED.session_id
                """,
                h.views().stream().map(v -> new Object[]{v.id(), v.path(), v.title(), Timestamp.from(v.startedAt()),
                        v.activeMs(), v.scrollPct(), h.sessionId(), h.visitorId()}).toList());
        jdbc.batchUpdate("""
                INSERT INTO analytics_event (id, session_id, name, detail, at)
                SELECT ?, s.id, ?, ?, ? FROM analytics_session s WHERE s.id = ? AND s.visitor_id = ? ON CONFLICT (id) DO NOTHING
                """, h.events().stream().map(e -> new Object[]{e.id(), e.name(), e.detail(), Timestamp.from(e.at()), h.sessionId(), h.visitorId()}).toList());
    }

    public void setMember(UUID sessionId, String keycloakId, boolean team) {
        jdbc.update("""
                UPDATE analytics_session SET user_id = (SELECT user_id FROM users WHERE keycloak_id = ? LIMIT 1), team = team OR ?
                WHERE id = ?""", keycloakId, team, sessionId);
    }

    /** Removes old visits, and the link to accounts deleted more than 30 days ago (privacy policy). */
    public int purge(Instant before) {
        jdbc.update("""
                UPDATE analytics_session s SET user_id = NULL WHERE s.user_id IS NOT NULL AND NOT EXISTS (
                    SELECT 1 FROM users u WHERE u.user_id = s.user_id
                        AND (u.deleted_at IS NULL OR u.deleted_at > NOW() - INTERVAL '30 days'))""");
        return jdbc.update("DELETE FROM analytics_session WHERE started_at < ?", Timestamp.from(before));
    }
}
