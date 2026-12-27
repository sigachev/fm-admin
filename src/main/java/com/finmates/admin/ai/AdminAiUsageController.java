package com.finmates.admin.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.finmates.admin.ai.AiUsageReport.Costs;
import com.finmates.admin.ai.AiUsageReport.Row;
import com.finmates.admin.ai.AiUsageReport.UserCost;
import com.finmates.admin.entity.main.AdminUser;
import com.finmates.admin.repository.main.AdminUserRepository;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestTemplate;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Admin › AI usage: My agent (fm-agent) plus the help chat and newsroom (fm-content), priced here. A service that doesn't
 * answer leaves its sections null and is named in {@code missing}; the totals are then too low.
 */
@Slf4j
@RestController
@RequestMapping("/api/admin/ai")
@PreAuthorize("hasRole('ADMIN')")
public class AdminAiUsageController {

    /** {@code agent}: fm-agent's own numbers (questions, answers, nightly check); its costs are in {@code costs}. */
    record Agent(Costs costs, JsonNode report) {
    }

    record HelpChat(Costs costs, AiUsageReport.HelpChat numbers) {
    }

    record Newsroom(Costs costs, AiUsageReport.Newsroom numbers) {
    }

    /** {@code contentSince}: first day fm-content recorded costs; null = none yet. */
    record Usage(int days, LocalDate from, Costs total, AiUsageReport.Month month, List<String> missing, LocalDate contentSince,
                 Agent agent, HelpChat helpChat, Newsroom newsroom) {
    }

    record Budget(BigDecimal usd) {
    }

    private final RestTemplate http;
    private final AdminUserRepository users;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final String agentUrl;
    private final String contentUrl;
    private final String secret;

    public AdminAiUsageController(@Qualifier("healthRestTemplate") RestTemplate http, AdminUserRepository users,
                                  @Qualifier("mainDataSource") DataSource main, ObjectMapper json,
                                  @Value("${fm-admin.fm-agent.base-url:http://localhost:8099}") String agentUrl,
                                  @Value("${fm-admin.fm-content.base-url:http://localhost:8096}") String contentUrl,
                                  @Value("${fm-admin.internal-secret:dev-local-secret}") String secret) {
        this.http = http;
        this.users = users;
        this.jdbc = new JdbcTemplate(main);
        this.json = json;
        this.agentUrl = agentUrl;
        this.contentUrl = contentUrl;
        this.secret = secret;
    }

    @PostConstruct
    void createSchema() {
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS admin_ai_budget (
                    id INT PRIMARY KEY CHECK (id = 1),
                    monthly_usd NUMERIC(10,2),
                    updated_by VARCHAR(100),
                    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
                )""");
    }

    @GetMapping("/usage")
    public Usage usage(@RequestParam(defaultValue = "30") int days) {
        int d = Math.clamp(days, 1, 365);
        LocalDate today = LocalDate.now(Clock.systemUTC()), from = today.minusDays(d - 1L), monthStart = today.withDayOfMonth(1);
        // A short period doesn't reach back to the 1st, so the month's spending is asked for separately.
        int monthDays = today.getDayOfMonth();
        boolean askMonth = monthDays > d;
        var agentCall = ask(agentUrl + "/api/internal/agent/report?days=" + d);
        var contentCall = ask(contentUrl + "/api/internal/content/ai-usage?days=" + d);
        var agentMonth = askMonth ? ask(agentUrl + "/api/internal/agent/report?days=" + monthDays) : agentCall;
        var contentMonth = askMonth ? ask(contentUrl + "/api/internal/content/ai-usage?days=" + monthDays) : contentCall;

        JsonNode agent = agentCall.join(), content = contentCall.join();
        List<String> missing = Stream.of(agent == null || agentMonth.join() == null ? AiUsageReport.AGENT : null,
                content == null || contentMonth.join() == null ? "content" : null).filter(Objects::nonNull).toList();
        List<Row> rows = all(agent, content);
        LocalDate since = content == null || content.path("recordedSince").isNull() ? null : LocalDate.parse(content.path("recordedSince").asText());
        double month = AiUsageReport.costs(all(agentMonth.join(), contentMonth.join()), monthStart, today, Row::product).costUsd();

        return new Usage(d, from, named(AiUsageReport.costs(rows, from, today, Row::product)),
                AiUsageReport.month(month, budget()), missing, since,
                agent == null ? null : agent(rows, from, today, agent),
                content == null ? null : helpChat(rows, from, today, content, since),
                content == null ? null : newsroom(rows, from, today, content, since));
    }

    /** {usd: null} removes the budget. */
    @PutMapping("/budget")
    public ResponseEntity<Object> setBudget(@RequestBody Budget in, @AuthenticationPrincipal Jwt jwt) {
        if (in.usd() != null && (in.usd().signum() <= 0 || in.usd().compareTo(BigDecimal.valueOf(100_000)) > 0)) {
            return ResponseEntity.badRequest().body(Map.of("message", "The budget must be between $1 and $100,000."));
        }
        jdbc.update("""
                INSERT INTO admin_ai_budget (id, monthly_usd, updated_by) VALUES (1, ?, ?)
                ON CONFLICT (id) DO UPDATE SET monthly_usd = EXCLUDED.monthly_usd, updated_by = EXCLUDED.updated_by, updated_at = NOW()""",
                in.usd(), jwt == null ? null : jwt.getClaimAsString("preferred_username"));
        return ResponseEntity.noContent().build();
    }

    private Agent agent(List<Row> rows, LocalDate from, LocalDate to, JsonNode report) {
        ((ObjectNode) report).remove("rows");
        return new Agent(named(AiUsageReport.costs(of(rows, AiUsageReport.AGENT), from, to, Row::purpose)), report);
    }

    private HelpChat helpChat(List<Row> rows, LocalDate from, LocalDate to, JsonNode content, LocalDate since) {
        Costs c = named(AiUsageReport.costs(of(rows, AiUsageReport.HELP_CHAT), from, to, Row::purpose));
        return new HelpChat(c, AiUsageReport.helpChat(content, c.costUsd(), since));
    }

    private Newsroom newsroom(List<Row> rows, LocalDate from, LocalDate to, JsonNode content, LocalDate since) {
        Costs c = AiUsageReport.costs(of(rows, AiUsageReport.NEWSROOM), from, to, Row::purpose);
        return new Newsroom(c, AiUsageReport.newsroom(content, c, since));
    }

    private Double budget() {
        return jdbc.query("SELECT monthly_usd FROM admin_ai_budget WHERE id = 1", (rs, i) -> rs.getBigDecimal(1)).stream()
                .filter(Objects::nonNull).findFirst().map(BigDecimal::doubleValue).orElse(null);
    }

    private static List<Row> of(List<Row> rows, String product) {
        return rows.stream().filter(r -> product.equals(r.product())).toList();
    }

    private List<Row> all(JsonNode agent, JsonNode content) {
        List<Row> out = new ArrayList<>();
        if (agent != null) agent.path("rows").forEach(r -> out.add(json.convertValue(r, Row.class).of(AiUsageReport.AGENT)));
        if (content != null) content.path("rows").forEach(r -> out.add(json.convertValue(r, Row.class)));
        return out;
    }

    private Costs named(Costs c) {
        Map<Long, String> names = users.findAllById(c.users().stream().map(UserCost::userId).toList()).stream()
                .filter(u -> u.getUsername() != null).collect(Collectors.toMap(AdminUser::getId, AdminUser::getUsername));
        return new Costs(c.costUsd(), c.parts(), c.byDay(), c.models(), c.users().stream().map(u -> u.named(names.get(u.userId()))).toList(),
                c.members(), c.cacheShare());
    }

    /** The report, or null when the service is down or too old to send its raw counts. */
    private CompletableFuture<JsonNode> ask(String url) {
        HttpHeaders h = new HttpHeaders();
        h.set("X-Internal-Secret", secret);
        return CompletableFuture.supplyAsync(() -> {
            try {
                JsonNode body = http.exchange(url, HttpMethod.GET, new HttpEntity<>(h), JsonNode.class).getBody();
                if (body != null && body.path("rows").isArray()) return body;
                log.warn("event=ai_usage_missing url={} reason=no_rows", url);
            } catch (RuntimeException e) {
                log.warn("event=ai_usage_missing url={} reason={}", url, e.getClass().getSimpleName());
            }
            return null;
        });
    }
}
