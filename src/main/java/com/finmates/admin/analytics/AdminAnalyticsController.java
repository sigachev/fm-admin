package com.finmates.admin.analytics;

import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import javax.sql.DataSource;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/admin/analytics")
@PreAuthorize("hasRole('ADMIN')")
@RequiredArgsConstructor
public class AdminAnalyticsController {

    private final AnalyticsReports reports;
    private final GeoLookup geo;

    @GetMapping("/overview")
    public Map<String, Object> overview(@ModelAttribute AnalyticsFilter f) {
        Map<String, Object> out = new LinkedHashMap<>(reports.overview(f));
        out.put("locationReady", geo.ready());
        return out;
    }

    @GetMapping("/live")
    public Map<String, Object> live(@ModelAttribute AnalyticsFilter f) {
        return reports.live(f);
    }

    @GetMapping("/places")
    public Map<String, Object> places(@ModelAttribute AnalyticsFilter f) {
        return reports.places(f);
    }

    /** group=page (one row per address) or section (/token/* as one row). */
    @GetMapping("/pages")
    public List<Map<String, Object>> pages(@ModelAttribute AnalyticsFilter f, @RequestParam(defaultValue = "page") String group) {
        return reports.pages(f, "section".equals(group));
    }

    @GetMapping("/breakdown")
    public Map<String, List<Map<String, Object>>> breakdown(@ModelAttribute AnalyticsFilter f) {
        return reports.breakdown(f);
    }

    /** Two funnels and who converted, split by where the visitor first came from: by=channel, source, campaign, country or device. */
    @GetMapping("/conversions")
    public Map<String, Object> conversions(@ModelAttribute AnalyticsFilter f, @RequestParam(defaultValue = "channel") String by) {
        return reports.conversions(f, by);
    }

    /** Who comes back, by week. people=members (one person across devices) or all (one per browser). Has its own window, so from/to are ignored. */
    @GetMapping("/retention")
    public Map<String, Object> retention(@ModelAttribute AnalyticsFilter f, @RequestParam(defaultValue = "members") String people,
                                         @RequestParam(defaultValue = "12") int weeks, @RequestParam(required = false) String asked) {
        String event = asked == null || asked.isBlank() ? null : switch (asked) {
            case "helpChat" -> "asked_help_chat";
            case "myAgent" -> "asked_my_agent";
            default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown asked");
        };
        return reports.retention(f, !"all".equals(people), Math.clamp(weeks, 2, 52), event);
    }

    @GetMapping("/visits")
    public Map<String, Object> visits(@ModelAttribute AnalyticsFilter f, @RequestParam(defaultValue = "0") int page,
                                      @RequestParam(defaultValue = "25") int size) {
        return reports.visits(f, Math.clamp(page, 0, 10_000), Math.clamp(size, 1, 100));
    }

    @GetMapping("/visits/{id}")
    public Map<String, Object> visit(@PathVariable UUID id) {
        return reports.visit(id);
    }
}

/** Shared by every report. Dates are whole days in tz, both included. */
@Data
class AnalyticsFilter {
    @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
    private LocalDate from;
    @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
    private LocalDate to;
    private String tz = "UTC";
    /** member | guest | empty for both. */
    private String who;
    private String country;
    private String city;
    private String device;
    private String source;
    private String channel;
    /** An address, or a section ending in /*. */
    private String path;
    /** Part of a member's username or email. */
    private String q;
    private Long userId;
    private UUID visitorId;
    private boolean team;
    private boolean bots;
}

@Service
class AnalyticsReports {

    /** A visit counts as on the site while its last update is this recent. */
    private static final String ONLINE = "s.last_seen_at > NOW() - INTERVAL '5 minutes'";
    private static final int MAX_DAYS = 400;

    private static final String FIRST_PART = "'/' || split_part(v.path, '/', 2) || '/*'";

    private final NamedParameterJdbcTemplate db;

    @Autowired
    AnalyticsReports(@Qualifier("mainDataSource") DataSource main) {
        this.db = new NamedParameterJdbcTemplate(main);
    }

    private record Scope(String where, MapSqlParameterSource params, Instant start, Instant end, boolean hourly) {
        Scope previous() {
            MapSqlParameterSource p = new MapSqlParameterSource(params.getValues());
            long ms = ChronoUnit.MILLIS.between(start, end.isAfter(Instant.now()) ? Instant.now() : end);
            p.addValue("start", utc(start.minusMillis(end.toEpochMilli() - start.toEpochMilli())));
            p.addValue("end", utc(start.minusMillis(end.toEpochMilli() - start.toEpochMilli()).plusMillis(ms)));
            return new Scope(where, p, start, end, hourly);
        }
    }

    private static OffsetDateTime utc(Instant i) {
        return i.atOffset(ZoneOffset.UTC);
    }

    private static Scope scope(AnalyticsFilter f) {
        ZoneId zone;
        try {
            zone = ZoneId.of(f.getTz() == null || f.getTz().isBlank() ? "UTC" : f.getTz());
        } catch (DateTimeException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown time zone");
        }
        LocalDate to = f.getTo() == null ? LocalDate.now(zone) : f.getTo();
        LocalDate from = f.getFrom() == null ? to.minusDays(6) : f.getFrom();
        long days = ChronoUnit.DAYS.between(from, to) + 1;
        if (days < 1 || days > MAX_DAYS) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Choose 1 to " + MAX_DAYS + " days");
        Instant start = from.atStartOfDay(zone).toInstant();
        Instant end = to.plusDays(1).atStartOfDay(zone).toInstant();

        MapSqlParameterSource p = new MapSqlParameterSource()
                .addValue("start", utc(start)).addValue("end", utc(end)).addValue("tz", zone.getId());
        StringBuilder w = new StringBuilder(counted(f));
        if ("member".equals(f.getWho())) w.append(" AND s.user_id IS NOT NULL");
        if ("guest".equals(f.getWho())) w.append(" AND s.user_id IS NULL");
        if ("??".equals(f.getCountry())) w.append(" AND s.country IS NULL");
        else eq(w, p, "country", f.getCountry());
        eq(w, p, "city", f.getCity());
        eq(w, p, "device", f.getDevice());
        eq(w, p, "source", f.getSource());
        eq(w, p, "channel", f.getChannel());
        eq(w, p, "user_id", f.getUserId());
        eq(w, p, "visitor_id", f.getVisitorId());
        if (set(f.getPath())) {
            boolean section = f.getPath().endsWith("/*");
            w.append(" AND EXISTS (SELECT 1 FROM analytics_page_view x WHERE x.session_id = s.id AND ")
                    .append(section ? "starts_with(x.path, :path)" : "x.path = :path").append(")");
            p.addValue("path", section ? f.getPath().substring(0, f.getPath().length() - 1) : f.getPath());
        }
        if (set(f.getQ())) {
            w.append(" AND s.user_id IN (SELECT user_id FROM users WHERE strpos(lower(username), :q) > 0 OR strpos(lower(email), :q) > 0)");
            p.addValue("q", f.getQ().trim().toLowerCase());
        }
        return new Scope(w.toString(), p, start, end, days <= 2);
    }

    private static String counted(AnalyticsFilter f) {
        return "TRUE" + (f.isBots() ? "" : " AND NOT s.bot") + (f.isTeam() ? "" : " AND NOT s.team");
    }

    private static boolean set(String s) {
        return s != null && !s.isBlank();
    }

    private static void eq(StringBuilder w, MapSqlParameterSource p, String column, Object value) {
        if (value == null || value instanceof String s && s.isBlank()) return;
        w.append(" AND s.").append(column).append(" = :").append(column);
        p.addValue(column, value);
    }

    /** s = the visits in scope, t = the same with their page count and time. */
    private static String with(Scope c) {
        return """
                WITH s AS (SELECT * FROM analytics_session s WHERE s.started_at >= :start AND s.started_at < :end AND %s),
                t AS (SELECT s.*, COALESCE(a.views, 0) AS views, COALESCE(a.active_ms, 0) AS active_ms
                      FROM s LEFT JOIN (SELECT v.session_id, COUNT(*) AS views, SUM(v.active_ms) AS active_ms
                                        FROM analytics_page_view v JOIN s ON s.id = v.session_id GROUP BY v.session_id) a
                      ON a.session_id = s.id)
                """.formatted(c.where());
    }

    Map<String, Object> overview(AnalyticsFilter f) {
        Scope c = scope(f);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("current", totals(c, c));
        out.put("previous", totals(c, c.previous()));
        out.put("bucket", c.hourly() ? "hour" : "day");
        String unit = c.hourly() ? "hour" : "day";
        out.put("series", rows(with(c) + """
                , b AS (SELECT g AS local, g AT TIME ZONE :tz AS at FROM generate_series(
                        CAST(:start AS timestamptz) AT TIME ZONE :tz,
                        (LEAST(CAST(:end AS timestamptz), NOW()) AT TIME ZONE :tz) - INTERVAL '1 second', INTERVAL '1 %1$s') g),
                n AS (SELECT date_trunc('%1$s', started_at AT TIME ZONE :tz) AS local, COUNT(*) AS visits,
                             COUNT(DISTINCT visitor_id) AS visitors, SUM(views) AS views FROM t GROUP BY 1)
                SELECT b.at, COALESCE(n.visitors, 0) AS visitors, COALESCE(n.visits, 0) AS visits, COALESCE(n.views, 0) AS views
                FROM b LEFT JOIN n USING (local) ORDER BY b.local
                """.formatted(unit), c.params()));
        return out;
    }

    private Map<String, Object> totals(Scope c, Scope period) {
        return rows(with(c) + """
                SELECT COUNT(DISTINCT visitor_id) AS visitors, COUNT(*) AS visits, COALESCE(SUM(views), 0) AS views,
                       COUNT(DISTINCT user_id) AS members, COUNT(DISTINCT visitor_id) FILTER (WHERE new_visitor) AS "newVisitors",
                       ROUND(AVG(active_ms)) AS "avgActiveMs",
                       AVG(CASE WHEN views <= 1 AND active_ms < 10000 THEN 1.0 ELSE 0 END) AS "bounceRate"
                FROM t""", period.params()).get(0);
    }

    Map<String, Object> live(AnalyticsFilter f) {
        Scope c = scope(f);
        List<Map<String, Object>> visits = rows("""
                SELECT s.id, s.visitor_id AS "visitorId", s.user_id AS "userId", u.username, s.country, s.city, s.lat, s.lon, s.device, p.path, p.title,
                       s.started_at AS "startedAt"
                FROM analytics_session s LEFT JOIN users u ON u.user_id = s.user_id
                LEFT JOIN LATERAL (SELECT path, title FROM analytics_page_view v WHERE v.session_id = s.id
                                   ORDER BY v.started_at DESC, v.id LIMIT 1) p ON TRUE
                WHERE %s AND %s ORDER BY s.last_seen_at DESC LIMIT 200""".formatted(ONLINE, c.where()), c.params());
        Long count = db.queryForObject("SELECT COUNT(DISTINCT s.visitor_id) FROM analytics_session s WHERE %s AND %s"
                .formatted(ONLINE, c.where()), c.params(), Long.class);
        return Map.of("visitors", count == null ? 0 : count, "visits", visits);
    }

    Map<String, Object> places(AnalyticsFilter f) {
        Scope c = scope(f);
        String numbers = """
                COUNT(DISTINCT visitor_id) AS visitors, COUNT(*) AS visits, COALESCE(SUM(views), 0) AS views,
                ROUND(AVG(active_ms)) AS "avgActiveMs" FROM t""";
        return Map.of(
                "countries", rows(with(c) + "SELECT country, " + numbers
                        + " GROUP BY country ORDER BY visitors DESC, visits DESC, country", c.params()),
                "cities", rows(with(c) + "SELECT country, region, city, AVG(lat) AS lat, AVG(lon) AS lon, " + numbers
                        + " WHERE city IS NOT NULL AND lat IS NOT NULL GROUP BY country, region, city"
                        + " ORDER BY visitors DESC, visits DESC, city LIMIT 500", c.params()));
    }

    List<Map<String, Object>> pages(AnalyticsFilter f, boolean sections) {
        Scope c = scope(f);
        String key = sections ? "CASE WHEN v.path ~ '^/[^/]+/.' THEN " + FIRST_PART + " ELSE v.path END" : "v.path";
        return rows(with(c) + """
                , p AS (SELECT %s AS path, v.title, v.active_ms, v.scroll_pct, v.started_at, s.visitor_id,
                               ROW_NUMBER() OVER (PARTITION BY v.session_id ORDER BY v.started_at, v.id) AS first,
                               ROW_NUMBER() OVER (PARTITION BY v.session_id ORDER BY v.started_at DESC, v.id DESC) AS last
                        FROM analytics_page_view v JOIN s ON s.id = v.session_id)
                SELECT path, %s AS title, COUNT(*) AS views, COUNT(DISTINCT visitor_id) AS visitors,
                       ROUND(AVG(active_ms)) AS "avgActiveMs", SUM(active_ms) AS "totalActiveMs", ROUND(AVG(scroll_pct)) AS "avgScroll",
                       COUNT(*) FILTER (WHERE first = 1) AS entries, COUNT(*) FILTER (WHERE last = 1) AS exits
                FROM p GROUP BY path ORDER BY views DESC, visitors DESC, path LIMIT 500
                """.formatted(key, sections ? "NULL" : "(ARRAY_AGG(title ORDER BY started_at DESC) FILTER (WHERE title IS NOT NULL))[1]"),
                c.params());
    }

    Map<String, List<Map<String, Object>>> breakdown(AnalyticsFilter f) {
        Scope c = scope(f);
        Map<String, List<Map<String, Object>>> out = new LinkedHashMap<>();
        for (String by : List.of("channel", "source", "campaign", "device", "browser", "os", "language", "screen")) {
            out.put(by, rows(with(c) + """
                    SELECT %1$s AS name, COUNT(DISTINCT visitor_id) AS visitors, COUNT(*) AS visits, ROUND(AVG(active_ms)) AS "avgActiveMs"
                    FROM t WHERE %1$s IS NOT NULL GROUP BY 1 ORDER BY visitors DESC, visits DESC, 1 LIMIT 50
                    """.formatted(switch (by) {
                        case "language" -> "lower(split_part(language, '-', 1))";
                        case "screen" -> "(screen_width || ' × ' || screen_height)";
                        default -> by;
                    }), c.params()));
        }
        for (String by : List.of("action", "outbound", "form")) {
            out.put(by, rows(with(c) + """
                    SELECT e.%1$s AS name, COUNT(DISTINCT s.visitor_id) AS visitors, COUNT(DISTINCT s.id) AS visits, NULL AS "avgActiveMs"
                    FROM analytics_event e JOIN s ON s.id = e.session_id WHERE %2$s GROUP BY 1 ORDER BY visitors DESC, visits DESC, 1 LIMIT 50
                    """.formatted("action".equals(by) ? "name" : "detail", switch (by) {
                        case "action" -> "TRUE";
                        case "outbound" -> "e.name = 'outbound' AND e.detail IS NOT NULL";
                        default -> "e.name = 'form_start' AND e.detail IS NOT NULL";
                    }), c.params()));
        }
        return out;
    }

    /** Counted per visitor over the whole period; a step counts only when the ones before it happened too. */
    Map<String, Object> conversions(AnalyticsFilter f, String by) {
        if (!List.of("channel", "source", "campaign", "country", "device").contains(by)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown split");
        }
        Scope c = scope(f);
        String people = with(c) + """
                , p AS (SELECT s.visitor_id, BOOL_OR(v.path IN ('/sign-up', '/sign-in')) AS form, BOOL_OR(v.path = '/swap') AS swap_page
                        FROM analytics_page_view v JOIN s ON s.id = v.session_id GROUP BY 1),
                e AS (SELECT s.visitor_id, BOOL_OR(e.name = 'sign_up') AS signed_up, BOOL_OR(e.name = 'wallet_connected') AS wallet,
                             BOOL_OR(e.name = 'swap') AS swapped, BOOL_OR(e.name = 'strategy_created') AS strategy,
                             BOOL_OR(e.name = 'asked_help_chat') AS help_chat, BOOL_OR(e.name = 'asked_my_agent') AS my_agent
                      FROM analytics_event e JOIN s ON s.id = e.session_id GROUP BY 1),
                g AS (SELECT visitor_id, (ARRAY_AGG(%s ORDER BY started_at, id))[1] AS name, BOOL_OR(user_id IS NOT NULL) AS signed_in
                      FROM s GROUP BY 1),
                w AS (SELECT g.*, COALESCE(p.form, FALSE) AS form, COALESCE(p.swap_page, FALSE) AS swap_page,
                             COALESCE(e.signed_up, FALSE) AS signed_up, COALESCE(e.wallet, FALSE) AS wallet,
                             COALESCE(e.swapped, FALSE) AS swapped, COALESCE(e.strategy, FALSE) AS strategy,
                             COALESCE(e.help_chat, FALSE) AS help_chat, COALESCE(e.my_agent, FALSE) AS my_agent
                      FROM g LEFT JOIN p USING (visitor_id) LEFT JOIN e USING (visitor_id))
                """.formatted(by);
        Map<String, Object> n = rows(people + """
                SELECT COUNT(*) AS visited, COUNT(*) FILTER (WHERE form) AS form, COUNT(*) FILTER (WHERE form AND signed_up) AS account,
                       COUNT(*) FILTER (WHERE form AND signed_up AND signed_in) AS member,
                       COUNT(*) FILTER (WHERE swap_page) AS "swapPage", COUNT(*) FILTER (WHERE swap_page AND wallet) AS wallet,
                       COUNT(*) FILTER (WHERE swap_page AND wallet AND swapped) AS swapped,
                       COUNT(*) FILTER (WHERE help_chat) AS "helpChat", COUNT(*) FILTER (WHERE help_chat AND signed_up) AS "helpChatAccount",
                       COUNT(*) FILTER (WHERE help_chat AND swapped) AS "helpChatSwapped", COUNT(*) FILTER (WHERE my_agent) AS "myAgent",
                       COUNT(*) FILTER (WHERE my_agent AND swapped) AS "myAgentSwapped", COUNT(*) FILTER (WHERE signed_in) AS "signedIn",
                       COUNT(*) FILTER (WHERE signed_up) AS "signedUpAll", COUNT(*) FILTER (WHERE swapped) AS "swappedAll"
                FROM w""", c.params()).get(0);
        return Map.of("steps", n, "by", rows(people + """
                SELECT name, COUNT(*) AS visitors, COUNT(*) FILTER (WHERE signed_up) AS accounts, COUNT(*) FILTER (WHERE wallet) AS wallets,
                       COUNT(*) FILTER (WHERE swapped) AS swaps, COUNT(*) FILTER (WHERE strategy) AS strategies,
                       COUNT(*) FILTER (WHERE help_chat) AS "helpChat", COUNT(*) FILTER (WHERE my_agent) AS "myAgent"
                FROM w GROUP BY name ORDER BY visitors DESC, name LIMIT 100""", c.params()));
    }

    /**
     * Weeks start on Monday in the caller's time zone. Filters pick people by their first visit: someone who came from Google
     * and returns directly still counts as a Google visitor who came back. {@code asked}: only people with that event in the week
     * they started; asking later would already mean they came back.
     */
    Map<String, Object> retention(AnalyticsFilter f, boolean members, int weeks, String asked) {
        f.setFrom(null);
        f.setTo(null);
        f.setWho(null);
        Scope c = scope(f);
        c.params().addValue("weeks", weeks).addValue("asked", asked);
        String people = """
                WITH v AS (SELECT %1$s AS person, s.started_at, s.id, date_trunc('week', s.started_at AT TIME ZONE :tz)::date AS week, (%3$s) AS picked
                           FROM analytics_session s WHERE %1$s IS NOT NULL AND %2$s),
                f AS (SELECT DISTINCT ON (person) person, week AS first, picked FROM v ORDER BY person, started_at, id),
                a AS (SELECT DISTINCT person, v.week, f.first FROM v JOIN f USING (person) WHERE f.picked %4$s),
                w AS (SELECT g::date AS week FROM generate_series(
                        GREATEST((SELECT MIN(first) FROM f), date_trunc('week', NOW() AT TIME ZONE :tz)::date - 7 * (:weeks - 1)),
                        date_trunc('week', NOW() AT TIME ZONE :tz), INTERVAL '7 days') g)
                """.formatted(members ? "s.user_id" : "s.visitor_id", counted(f), c.where(), asked == null ? "" : """
                         AND EXISTS (SELECT 1 FROM v x JOIN analytics_event e ON e.session_id = x.id
                                      WHERE x.person = f.person AND x.week = f.first AND e.name = :asked)""");
        return Map.of(
                "weeks", rows(people + """
                        SELECT to_char(w.week, 'YYYY-MM-DD') AS week, COUNT(a.person) AS active, COUNT(*) FILTER (WHERE a.first = w.week) AS new,
                               COUNT(b.person) AS "cameBack"
                        FROM w LEFT JOIN a ON a.week = w.week LEFT JOIN a b ON b.person = a.person AND b.week = w.week - 7
                        GROUP BY w.week ORDER BY w.week""", c.params()),
                "cohorts", rows(people + """
                        SELECT to_char(a.first, 'YYYY-MM-DD') AS first, (a.week - a.first) / 7 AS after, COUNT(*) AS people
                        FROM a WHERE a.first >= (SELECT MIN(week) FROM w) GROUP BY 1, 2 ORDER BY 1, 2""", c.params()));
    }

    private static final String VISIT_COLUMNS = """
            t.id, t.visitor_id AS "visitorId", t.user_id AS "userId", u.username, t.new_visitor AS "newVisitor",
            t.started_at AS "startedAt", t.last_seen_at AS "lastSeenAt", (t.last_seen_at > NOW() - INTERVAL '5 minutes') AS online,
            t.country, t.region, t.city, t.ip_short AS ip, t.device, t.browser, t.os, t.screen_width AS "screenWidth", t.language,
            t.screen_height AS "screenHeight", t.browser_version AS "browserVersion", t.os_version AS "osVersion", t.device_model AS model, (t.consented_at IS NOT NULL) AS agreed,
            t.timezone, t.source, t.channel, t.campaign, t.bot, t.team, t.views, t.active_ms AS "activeMs",
            (SELECT path FROM analytics_page_view v WHERE v.session_id = t.id ORDER BY v.started_at, v.id LIMIT 1) AS entry,
            (SELECT path FROM analytics_page_view v WHERE v.session_id = t.id ORDER BY v.started_at DESC, v.id DESC LIMIT 1) AS exit
            FROM t LEFT JOIN users u ON u.user_id = t.user_id
            """;

    Map<String, Object> visits(AnalyticsFilter f, int page, int size) {
        Scope c = scope(f);
        Long total = db.queryForObject(with(c) + "SELECT COUNT(*) FROM s", c.params(), Long.class);
        c.params().addValue("limit", size).addValue("offset", (long) page * size);
        return Map.of("total", total == null ? 0 : total, "items",
                rows(with(c) + "SELECT " + VISIT_COLUMNS + " ORDER BY t.started_at DESC, t.id LIMIT :limit OFFSET :offset", c.params()));
    }

    Map<String, Object> visit(UUID id) {
        MapSqlParameterSource p = new MapSqlParameterSource("id", id);
        List<Map<String, Object>> found = rows("""
                WITH t AS (SELECT s.*, (SELECT COUNT(*) FROM analytics_page_view v WHERE v.session_id = s.id) AS views,
                                  (SELECT COALESCE(SUM(active_ms), 0) FROM analytics_page_view v WHERE v.session_id = s.id) AS active_ms
                           FROM analytics_session s WHERE s.id = :id)
                SELECT (SELECT COUNT(*) FROM analytics_session o WHERE o.visitor_id = t.visitor_id) AS "visitorVisits",
                """ + VISIT_COLUMNS, p);
        if (found.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Visit not found");
        Map<String, Object> out = new LinkedHashMap<>(found.get(0));
        out.put("pages", rows("""
                SELECT id, path, title, started_at AS "startedAt", active_ms AS "activeMs", scroll_pct AS scroll
                FROM analytics_page_view WHERE session_id = :id ORDER BY started_at, id LIMIT 500""", p));
        out.put("events", rows("SELECT id, name, detail, at FROM analytics_event WHERE session_id = :id ORDER BY at, id LIMIT 100", p));
        return out;
    }

    private List<Map<String, Object>> rows(String sql, MapSqlParameterSource params) {
        return db.query(sql, params, (rs, i) -> {
            var meta = rs.getMetaData();
            Map<String, Object> row = new LinkedHashMap<>();
            for (int k = 1; k <= meta.getColumnCount(); k++) {
                Object v = rs.getObject(k);
                row.put(meta.getColumnLabel(k), v instanceof java.sql.Timestamp t ? t.toInstant() : v);
            }
            return row;
        });
    }
}
