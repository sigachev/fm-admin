package com.finmates.admin.analytics;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** The report SQL against a real, EMPTY scratch Postgres: ANALYTICS_TEST_DB=jdbc:postgresql://localhost/scratch?user=..&password=.. */
@EnabledIfEnvironmentVariable(named = "ANALYTICS_TEST_DB", matches = ".+")
class AnalyticsReportsDbTest {

    static final GeoLookup.Place BERLIN = new GeoLookup.Place("DE", "Berlin", "Berlin", 52.5, 13.4);
    static final GeoLookup.Place AUSTIN = new GeoLookup.Place("US", "Texas", "Austin", 30.3, -97.7);

    DriverManagerDataSource db = new DriverManagerDataSource(System.getenv("ANALYTICS_TEST_DB"));
    JdbcTemplate jdbc = new JdbcTemplate(db);
    VisitStore store = new VisitStore(db);
    AnalyticsReports reports = new AnalyticsReports(db);
    UUID anna = UUID.randomUUID(), bob = UUID.randomUUID(), annaVisit = UUID.randomUUID();
    Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);

    @BeforeEach
    void seed() {
        jdbc.execute("CREATE TABLE IF NOT EXISTS users (user_id BIGINT PRIMARY KEY, username TEXT, email TEXT, keycloak_id TEXT, deleted_at TIMESTAMPTZ)");
        store.createSchema();
        store.createSchema();
        jdbc.execute("TRUNCATE analytics_session, analytics_page_view, analytics_event, users");
        jdbc.update("INSERT INTO users VALUES (7, 'anna', 'anna@example.com', 'kc-anna', NULL)");

        visit(UUID.randomUUID(), anna, now.minus(2, ChronoUnit.DAYS), BERLIN, "Mozilla/5.0 (Windows) Chrome/1", false, List.of(page("/", 4_000, 0)));
        visit(annaVisit, anna, now.minusSeconds(5), BERLIN, "Mozilla/5.0 (Windows) Chrome/1", false,
                List.of(page("/", 5_000, 200), page("/token/btc", 60_000, 100), page("/token/eth", 30_000, 50)));
        store.setMember(annaVisit, "kc-anna", false);
        visit(UUID.randomUUID(), bob, now.minusSeconds(30), AUSTIN, "Mozilla/5.0 (iPhone) Safari/1", false, List.of(page("/token/btc", 20_000, 90)));
        visit(UUID.randomUUID(), UUID.randomUUID(), now.minusSeconds(30), AUSTIN, "Googlebot/2.1", false, List.of(page("/", 0, 90)));
        visit(UUID.randomUUID(), UUID.randomUUID(), now.minusSeconds(30), AUSTIN, "Mozilla/5.0 Firefox/1", true, List.of(page("/", 0, 90)));
    }

    VisitStore.View page(String path, long active, long ago) {
        return new VisitStore.View(UUID.randomUUID(), path, "Title " + path, now.minusSeconds(ago), active, 50);
    }

    void visit(UUID id, UUID visitor, Instant at, GeoLookup.Place place, String ua, boolean team, List<VisitStore.View> views) {
        long shift = ChronoUnit.SECONDS.between(at, now);
        var moved = shift < 60 ? views : views.stream().map(v -> new VisitStore.View(v.id(), v.path(), v.title(), at, v.activeMs(), v.scrollPct())).toList();
        store.save(new VisitStore.Hit(id, visitor, at, place, "203.0.113.0", VisitRules.device(ua, false), 1440, 900, null, null, "en-US", "UTC",
                VisitRules.source("https://www.google.com", null, null), null, team,
                new VisitStore.Consent(1, at), moved, List.of()));
    }

    AnalyticsFilter filter() {
        AnalyticsFilter f = new AnalyticsFilter();
        f.setFrom(LocalDate.now(ZoneOffset.UTC).minusDays(6));
        f.setTo(LocalDate.now(ZoneOffset.UTC).plusDays(1));
        return f;
    }

    static long n(Object o) {
        return ((Number) o).longValue();
    }

    @Test
    @SuppressWarnings("unchecked")
    void overviewLeavesOutBotsAndTheTeam() {
        var out = reports.overview(filter());
        var c = (Map<String, Object>) out.get("current");
        assertThat(n(c.get("visitors"))).isEqualTo(2);
        assertThat(n(c.get("visits"))).isEqualTo(3);
        assertThat(n(c.get("views"))).isEqualTo(5);
        assertThat(n(c.get("members"))).isEqualTo(1);
        assertThat(n(c.get("newVisitors"))).isEqualTo(2);
        assertThat(n(c.get("avgActiveMs"))).isEqualTo(39_667);
        assertThat(((Number) c.get("bounceRate")).doubleValue()).isBetween(0.33, 0.34);
        assertThat(n(((Map<String, Object>) out.get("previous")).get("visits"))).isZero();
        var series = (List<Map<String, Object>>) out.get("series");
        assertThat(series).hasSize(7);
        assertThat(series.stream().mapToLong(r -> n(r.get("views"))).sum()).isEqualTo(5);

        AnalyticsFilter all = filter();
        all.setBots(true);
        all.setTeam(true);
        assertThat(n(((Map<String, Object>) reports.overview(all).get("current")).get("visits"))).isEqualTo(5);
    }

    @Test
    void hourlySeriesFollowsTheAskedTimeZone() {
        AnalyticsFilter f = filter();
        f.setTz("America/New_York");
        f.setFrom(LocalDate.now(java.time.ZoneId.of("America/New_York")).minusDays(1));
        f.setTo(f.getFrom());
        @SuppressWarnings("unchecked") var series = (List<Map<String, Object>>) reports.overview(f).get("series");
        assertThat(series.size()).isBetween(23, 25);
        assertThat(series.get(0).get("at")).isEqualTo(f.getFrom().atStartOfDay(java.time.ZoneId.of(f.getTz())).toInstant());
    }

    @Test
    void ranksPagesAndSections() {
        var pages = reports.pages(filter(), false);
        assertThat(pages).extracting(p -> p.get("path")).containsExactly("/token/btc", "/", "/token/eth");
        var btc = pages.get(0);
        assertThat(n(btc.get("views"))).isEqualTo(2);
        assertThat(n(btc.get("avgActiveMs"))).isEqualTo(40_000);
        assertThat(n(btc.get("entries"))).isEqualTo(1);
        assertThat(n(btc.get("exits"))).isEqualTo(1);
        assertThat(btc.get("title")).isEqualTo("Title /token/btc");
        var sections = reports.pages(filter(), true);
        assertThat(sections.get(0).get("path")).isEqualTo("/token/*");
        assertThat(n(sections.get(0).get("views"))).isEqualTo(3);
    }

    @Test
    @SuppressWarnings("unchecked")
    void filtersByPlacePageAndPerson() {
        AnalyticsFilter f = filter();
        var places = reports.places(f);
        assertThat((List<Map<String, Object>>) places.get("countries")).hasSize(2);
        f.setCountry("DE");
        f.setCity("Berlin");
        assertThat(n(reports.visits(f, 0, 10).get("total"))).isEqualTo(2);
        f = filter();
        f.setPath("/token/*");
        assertThat(n(reports.visits(f, 0, 10).get("total"))).isEqualTo(2);
        f.setQ("ANNA@");
        var items = (List<Map<String, Object>>) reports.visits(f, 0, 10).get("items");
        assertThat(items).hasSize(1);
        assertThat(items.get(0)).containsEntry("username", "anna").containsEntry("entry", "/").containsEntry("exit", "/token/eth")
                .containsEntry("online", true).containsEntry("newVisitor", false);
        f = filter();
        f.setUserId(7L);
        f.setWho("member");
        assertThat(n(reports.visits(f, 0, 10).get("total"))).isEqualTo(1);
        f.setQ("%");
        assertThat(n(reports.visits(f, 0, 10).get("total"))).as("wildcards are plain text").isZero();
        assertThat(n(reports.live(filter()).get("visitors"))).isEqualTo(2);
        assertThat(reports.breakdown(filter()).get("device")).hasSize(2);
        var one = reports.visit(annaVisit);
        assertThat((List<?>) one.get("pages")).hasSize(3);
        assertThat(n(one.get("visitorVisits"))).isEqualTo(2);
    }

    void event(UUID session, UUID visitor, String name) {
        event(session, visitor, name, null);
    }

    void event(UUID session, UUID visitor, String name, String detail) {
        store.save(new VisitStore.Hit(session, visitor, now, AUSTIN, null, VisitRules.device("Mozilla/5.0 Firefox/1", false), 1440, 900, null, null, "en", "UTC",
                VisitRules.source("https://t.co/x", null, null), null, false, null, List.of(),
                List.of(new VisitStore.Event(UUID.randomUUID(), name, detail, now))));
    }

    @Test
    void actionsLinksAndScreensAreRanked() {
        event(annaVisit, anna, "outbound", "arbiscan.io");
        event(annaVisit, anna, "outbound", "arbiscan.io");
        UUID carl = UUID.randomUUID(), visit = UUID.randomUUID();
        event(visit, carl, "outbound", "arbiscan.io");
        event(visit, carl, "outbound", "x.com");
        var b = reports.breakdown(filter());
        assertThat(b.get("outbound")).extracting(r -> r.get("name") + " " + r.get("visitors")).containsExactly("arbiscan.io 2", "x.com 1");
        assertThat(b.get("action")).extracting(r -> r.get("name")).containsExactly("outbound");
        assertThat(b.get("screen")).extracting(r -> r.get("name")).containsExactly("1440 × 900");
        assertThat(reports.visit(annaVisit)).containsEntry("agreed", true);
        assertThat(reports.visit(visit)).as("counted by default, no consent on record").containsEntry("agreed", false);
    }

    @Test
    @SuppressWarnings("unchecked")
    void funnelCountsVisitorsAndNeedsEveryStep() {
        UUID carl = UUID.randomUUID(), first = UUID.randomUUID(), later = UUID.randomUUID();
        visit(first, carl, now.minus(1, ChronoUnit.DAYS), AUSTIN, "Mozilla/5.0 Firefox/1", false, List.of(page("/sign-up", 9_000, 0), page("/swap", 9_000, 0)));
        event(later, carl, "sign_up");            // came back another way: still credited to the first visit's channel
        event(later, carl, "wallet_connected");
        event(later, carl, "swap");
        event(later, carl, "swap");
        event(first, carl, "asked_help_chat");
        event(annaVisit, anna, "asked_help_chat");
        event(annaVisit, anna, "asked_my_agent");
        event(annaVisit, anna, "wallet_connected");  // never opened the swap page
        var out = reports.conversions(filter(), "channel");
        var steps = (Map<String, Object>) out.get("steps");
        assertThat(List.of(n(steps.get("visited")), n(steps.get("form")), n(steps.get("account")), n(steps.get("member")))).containsExactly(3L, 1L, 1L, 0L);
        assertThat(List.of(n(steps.get("swapPage")), n(steps.get("wallet")), n(steps.get("swapped")))).containsExactly(1L, 1L, 1L);
        assertThat(List.of(n(steps.get("helpChat")), n(steps.get("helpChatAccount")), n(steps.get("helpChatSwapped")))).containsExactly(2L, 1L, 1L);
        assertThat(List.of(n(steps.get("myAgent")), n(steps.get("myAgentSwapped")), n(steps.get("signedIn")), n(steps.get("signedUpAll")), n(steps.get("swappedAll")))).containsExactly(1L, 0L, 1L, 1L, 1L);
        var by = (List<Map<String, Object>>) out.get("by");
        assertThat(by).hasSize(1);
        assertThat(n(by.get(0).get("helpChat"))).isEqualTo(2);
        assertThat(n(by.get(0).get("myAgent"))).isEqualTo(1);
        assertThat(by.get(0).get("name")).isEqualTo("Search");
        assertThat(n(by.get(0).get("wallets"))).isEqualTo(2);
        assertThat(n(by.get(0).get("swaps"))).isEqualTo(1);
        assertThat((List<?>) reports.visit(later).get("events")).hasSize(4);
    }

    @Test
    void repeatsAndForeignIdsChangeNothing() {
        var v = page("/swap", 10_000, 20);
        UUID s = UUID.randomUUID();
        visit(s, bob, now.minusSeconds(1), AUSTIN, "Mozilla/5.0 Firefox/1", false, List.of(v));
        visit(s, bob, now, AUSTIN, "Mozilla/5.0 Firefox/1", false, List.of(new VisitStore.View(v.id(), v.path(), null, v.startedAt(), 3_000, 10)));
        visit(s, UUID.randomUUID(), now, BERLIN, "Mozilla/5.0 Firefox/1", false, List.of(page("/fake", 1, 1)));
        assertThat(jdbc.queryForList("SELECT path, title, active_ms FROM analytics_page_view WHERE session_id = ?", s))
                .containsExactly(Map.of("path", "/swap", "title", "Title /swap", "active_ms", 10_000L));
    }

    @Test
    void purgeRemovesOldVisitsAndUnlinksDeletedAccounts() {
        jdbc.update("UPDATE users SET deleted_at = NOW() - INTERVAL '31 days'");
        assertThat(store.purge(now.minus(1, ChronoUnit.DAYS))).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM analytics_session WHERE user_id IS NOT NULL", Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM analytics_page_view WHERE session_id = ?", Long.class, annaVisit)).isEqualTo(3);
    }

    @Test
    @SuppressWarnings("unchecked")
    void retentionCountsPeopleByTheWeekTheyFirstCame() {
        jdbc.execute("TRUNCATE analytics_session, analytics_page_view, analytics_event");
        jdbc.update("INSERT INTO users VALUES (8, 'bob', 'bob@example.com', 'kc-bob', NULL)");
        java.time.ZoneId tokyo = java.time.ZoneId.of("Asia/Tokyo");
        LocalDate monday = LocalDate.now(tokyo).with(java.time.temporal.TemporalAdjusters.previousOrSame(java.time.DayOfWeek.MONDAY));
        // Half past midnight on Monday in Tokyo is still Sunday, the week before, in UTC.
        Instant threeAgo = monday.minusWeeks(3).atTime(0, 30).atZone(tokyo).toInstant();
        UUID annasPhone = UUID.randomUUID();
        member(anna, threeAgo, BERLIN, "kc-anna");
        member(annasPhone, threeAgo.plus(7, ChronoUnit.DAYS), AUSTIN, "kc-anna");
        member(anna, threeAgo.plus(8, ChronoUnit.DAYS), BERLIN, "kc-anna");
        member(bob, threeAgo.plus(1, ChronoUnit.DAYS), AUSTIN, "kc-bob");
        member(bob, threeAgo.plus(14, ChronoUnit.DAYS), AUSTIN, "kc-bob");
        visit(UUID.randomUUID(), UUID.randomUUID(), threeAgo, AUSTIN, "Mozilla/5.0 Firefox/1", false, List.of(page("/", 1_000, 0)));

        AnalyticsFilter f = new AnalyticsFilter();
        f.setTz("Asia/Tokyo");
        var out = reports.retention(f, true, 12, null);
        String first = monday.minusWeeks(3).toString();
        assertThat((List<Map<String, Object>>) out.get("cohorts")).extracting(r -> r.get("first") + " +" + r.get("after") + " " + r.get("people"))
                .containsExactly(first + " +0 2", first + " +1 1", first + " +2 1");
        // Weeks before anyone was counted aren't listed; a quiet week is.
        assertThat((List<Map<String, Object>>) out.get("weeks")).extracting(r -> r.get("active") + "/" + r.get("new") + "/" + r.get("cameBack"))
                .containsExactly("2/2/0", "1/0/1", "1/0/0", "0/0/0");

        // Filters look at the first visit: Anna started in Berlin, her later visit from Austin still counts as hers.
        f.setCountry("DE");
        assertThat((List<Map<String, Object>>) reports.retention(f, true, 12, null).get("cohorts")).extracting(r -> n(r.get("after"))).containsExactly(0L, 1L);
        f.setCountry("US");
        assertThat((List<Map<String, Object>>) reports.retention(f, true, 12, null).get("cohorts")).extracting(r -> n(r.get("after"))).containsExactly(0L, 2L);

        // Per browser: Anna's phone is someone new, and the guest counts.
        f.setCountry(null);
        assertThat((List<Map<String, Object>>) reports.retention(f, false, 12, null).get("weeks")).extracting(r -> r.get("active") + "/" + r.get("new") + "/" + r.get("cameBack"))
                .containsExactly("3/3/0", "2/1/1", "1/0/0", "0/0/0");

        // Bob asked the help chat in the week he started; Anna only later, which doesn't count.
        jdbc.update("""
                INSERT INTO analytics_event (id, session_id, name, at)
                SELECT gen_random_uuid(), id, 'asked_help_chat', started_at FROM analytics_session
                WHERE (visitor_id = ? AND started_at < ?) OR visitor_id = ?""", bob, java.sql.Timestamp.from(threeAgo.plus(2, ChronoUnit.DAYS)), annasPhone);
        assertThat((List<Map<String, Object>>) reports.retention(f, true, 12, "asked_help_chat").get("cohorts")).extracting(r -> r.get("after") + " " + r.get("people"))
                .containsExactly("0 1", "2 1");
        assertThat((List<?>) reports.retention(f, true, 12, "asked_my_agent").get("cohorts")).isEmpty();

        // A short window starts later but still knows who isn't new.
        assertThat((List<Map<String, Object>>) reports.retention(f, true, 2, null).get("weeks")).extracting(r -> r.get("active") + "/" + r.get("new")).containsExactly("1/0", "0/0");
        jdbc.execute("TRUNCATE analytics_session, analytics_page_view, analytics_event");
        assertThat((List<?>) reports.retention(f, true, 12, null).get("cohorts")).isEmpty();
    }

    void member(UUID visitor, Instant at, GeoLookup.Place place, String keycloakId) {
        UUID id = UUID.randomUUID();
        visit(id, visitor, at, place, "Mozilla/5.0 (Windows) Chrome/1", false, List.of(page("/", 1_000, 0)));
        store.setMember(id, keycloakId, false);
    }
}
