package com.finmates.admin.analytics;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Receives visits from finmates.com (src/lib/visits.ts there). Requests only go into a queue; one thread writes them, so
 * visitors never wait on the database and analytics takes at most one connection of the small main pool.
 */
@Slf4j
@RestController
@RequestMapping("/public/visits")
@RequiredArgsConstructor
public class VisitCollector {

    static final int MAX_BYTES = 16 * 1024;
    static final int MAX_VIEWS = 20;
    static final int MAX_PER_MINUTE = 240;
    static final int KEEP_DAYS = 396;

    @JsonIgnoreProperties(ignoreUnknown = true)
    record PageIn(UUID id, String path, String title, long ago, long active, int scroll) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record EventIn(UUID id, String name, long ago, String detail) {
    }

    /** The steps the funnels count, and links to other sites and files, searches and forms. Anything else is ignored. */
    static final Set<String> EVENTS = Set.of("sign_up", "wallet_connected", "swap", "strategy_created", "asked_help_chat", "asked_my_agent",
            "outbound", "download", "search", "form_start");

    /** ago / active are milliseconds, counted in the browser, so its clock doesn't matter. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record VisitIn(UUID visitor, UUID session, List<PageIn> pages, String referrer, String utmSource, String utmMedium,
                   String utmCampaign, String timezone, String language, Integer width, Integer height, String osVersion, String model, boolean team, boolean webdriver,
                   Integer consentVersion, Instant consentedAt, List<EventIn> events) {
    }

    private final VisitStore store;
    private final GeoLookup geo;
    private final ObjectMapper json;

    private final BlockingQueue<Runnable> queue = new ArrayBlockingQueue<>(5000);
    private final Map<String, Integer> perMinute = new ConcurrentHashMap<>();
    private volatile boolean running = true;
    private Thread writer;

    @PostConstruct
    void start() {
        writer = Thread.ofPlatform().name("visit-writer").daemon().start(() -> {
            while (running || !queue.isEmpty()) {
                try {
                    Runnable job = queue.poll(500, TimeUnit.MILLISECONDS);
                    if (job != null) job.run();
                } catch (InterruptedException e) {
                    return;
                } catch (Exception e) {
                    log.warn("Visit not saved: {}", e.toString());
                }
            }
        });
    }

    @PreDestroy
    void stop() throws InterruptedException {
        running = false;
        writer.join(5000);
    }

    /** Body is JSON sent as text/plain: that needs no CORS preflight, so it also works while a tab is closing. */
    @PostMapping
    public ResponseEntity<Void> collect(HttpServletRequest request) throws IOException {
        if (request.getHeader(HttpHeaders.ORIGIN) == null) return ResponseEntity.badRequest().build();
        String ip = clientIp(request);
        if (perMinute.merge(ip, 1, Integer::sum) > MAX_PER_MINUTE) return ResponseEntity.status(429).build();
        byte[] body = request.getInputStream().readNBytes(MAX_BYTES + 1);
        if (body.length > MAX_BYTES) return ResponseEntity.status(413).build();
        VisitIn in;
        try {
            in = json.readValue(body, VisitIn.class);
        } catch (IOException e) {
            return ResponseEntity.badRequest().build();
        }
        if (in == null || in.visitor() == null || in.session() == null || in.pages() == null) return ResponseEntity.badRequest().build();
        GeoLookup.Place place = geo.find(ip);
        // Where the law asks for a yes first, a visit without one is never stored, whatever sends it.
        boolean agreed = in.consentVersion() != null && in.consentedAt() != null;
        if (!agreed && VisitRules.askFirst(place)) return ResponseEntity.status(403).build();
        VisitStore.Hit hit = toHit(in, place, ip, request.getHeader(HttpHeaders.USER_AGENT), Instant.now());
        if (hit.views().isEmpty() && hit.events().isEmpty()) return ResponseEntity.noContent().build();
        return accepted(queue.offer(() -> store.save(hit)));
    }

    /** Does this visitor have to be asked before counting? Decided here because the browser doesn't know where it is. */
    @GetMapping("/rule")
    public ResponseEntity<Map<String, Object>> rule(HttpServletRequest request) {
        String ip = clientIp(request);
        if (perMinute.merge(ip, 1, Integer::sum) > MAX_PER_MINUTE) return ResponseEntity.status(429).build();
        GeoLookup.Place place = geo.find(ip);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of("ask", VisitRules.askFirst(place),
                "country", place == null || place.country() == null ? "" : place.country()));
    }

    /** Ties the visit to the signed-in member. Called once per visit, after the first page was accepted. */
    @PostMapping("/me")
    public ResponseEntity<Void> me(@RequestParam UUID session, Authentication auth) {
        Jwt jwt = (Jwt) auth.getPrincipal();
        boolean admin = auth.getAuthorities().stream().anyMatch(a -> a.getAuthority().equals("ROLE_ADMIN"));
        return accepted(queue.offer(() -> store.setMember(session, jwt.getSubject(), admin)));
    }

    private static ResponseEntity<Void> accepted(boolean queued) {
        return ResponseEntity.status(queued ? 204 : 503).build();
    }

    VisitStore.Hit toHit(VisitIn in, GeoLookup.Place place, String ip, String userAgent, Instant now) {
        long day = TimeUnit.DAYS.toMillis(1);
        List<VisitStore.View> views = in.pages().stream().filter(Objects::nonNull).limit(MAX_VIEWS).map(p -> {
            String path = VisitRules.cleanPath(p.path());
            if (path == null || p.id() == null) return null;
            long ago = Math.clamp(p.ago(), 0, day);
            return new VisitStore.View(p.id(), path, VisitRules.cleanTitle(p.title(), path), now.minusMillis(ago),
                    Math.clamp(p.active(), 0, ago), Math.clamp(p.scroll(), 0, 100));
        }).filter(Objects::nonNull).toList();
        List<VisitStore.Event> events = in.events() == null ? List.of() : in.events().stream()
                .filter(e -> e != null && e.id() != null && e.name() != null && EVENTS.contains(e.name())).limit(MAX_VIEWS)
                .map(e -> new VisitStore.Event(e.id(), e.name(), detail(e), now.minusMillis(Math.clamp(e.ago(), 0, day)))).toList();
        VisitRules.Device device = VisitRules.device(userAgent, in.webdriver());
        return new VisitStore.Hit(in.session(), in.visitor(), now, place, VisitRules.shortIp(ip),
                device, in.width() == null ? null : Math.clamp(in.width(), 0, 20000),
                in.height() == null ? null : Math.clamp(in.height(), 0, 20000),
                VisitRules.osVersion(userAgent, device.os(), in.osVersion()), VisitRules.cut(in.model(), 60),
                VisitRules.cut(in.language(), 20), VisitRules.cut(in.timezone(), 60),
                VisitRules.source(in.referrer(), in.utmSource(), in.utmMedium()), VisitRules.cut(in.utmCampaign(), 100),
                in.team(), in.consentVersion() == null || in.consentedAt() == null ? null
                : new VisitStore.Consent(Math.clamp(in.consentVersion(), 0, 999), in.consentedAt()), views, events);
    }

    /** The site a link went to, or a file's type, or the page a form is on. Never a whole address: it can hold something private. */
    private static String detail(EventIn e) {
        return switch (e.name()) {
            case "outbound" -> VisitRules.host(e.detail());
            case "form_start" -> VisitRules.cut(VisitRules.cleanPath(e.detail()), 100);
            case "download" -> e.detail() != null && e.detail().matches("[a-z0-9]{1,8}") ? e.detail() : null;
            default -> null;
        };
    }

    @Scheduled(fixedRate = 60_000)
    void resetLimits() {
        perMinute.clear();
    }

    @Scheduled(cron = "0 40 4 * * *")
    void purge() {
        int gone = store.purge(Instant.now().minus(KEEP_DAYS, ChronoUnit.DAYS));
        if (gone > 0) log.info("Removed {} visits older than {} days", gone, KEEP_DAYS);
    }

    /** ingress-nginx sets X-Real-IP. */
    private static String clientIp(HttpServletRequest request) {
        String real = request.getHeader("X-Real-IP");
        return real != null && !real.isBlank() ? real.trim() : request.getRemoteAddr();
    }
}
