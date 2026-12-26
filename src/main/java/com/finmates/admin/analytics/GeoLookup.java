package com.finmates.admin.analytics;

import com.maxmind.db.CHMCache;
import com.maxmind.db.Reader;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;

/**
 * City of an IP from DB-IP City Lite (free, CC BY 4.0: pages that show it must link to db-ip.com), kept on disk and
 * replaced monthly. Visitor IPs never leave the server. Without the file visits are still recorded, just without a place.
 */
@Slf4j
@Component
public class GeoLookup {

    public record Place(String country, String region, String city, Double lat, Double lon) {
        static final Place UNKNOWN = new Place(null, null, null, null, null);
    }

    private static final String PREFIX = "dbip-city-lite-";

    private final Path dir;
    private final String urlTemplate;
    private volatile Reader reader;
    private volatile String loaded;

    public GeoLookup(@Value("${fm-admin.analytics.geo-dir:./data/geo}") String dir,
                     @Value("${fm-admin.analytics.geo-url:https://download.db-ip.com/free/dbip-city-lite-%s.mmdb.gz}") String urlTemplate) {
        this.dir = Path.of(dir);
        this.urlTemplate = urlTemplate;
    }

    @PostConstruct
    void start() {
        Thread.ofPlatform().name("geo-db").daemon().start(this::refresh);
    }

    @Scheduled(cron = "0 25 4 * * *")
    void daily() {
        refresh();
    }

    /** Opens the newest file on disk, then fetches this month's (or last month's when there is none at all). */
    synchronized void refresh() {
        try {
            Files.createDirectories(dir);
            openNewest();
            YearMonth now = YearMonth.now(ZoneOffset.UTC);
            if ((PREFIX + now + ".mmdb").equals(loaded)) return;
            boolean ok = !urlTemplate.isBlank()
                    && (download(now) || (loaded == null && download(now.minusMonths(1))));
            if (ok) openNewest();
        } catch (Exception e) {
            log.warn("Location database not refreshed ({}); using {}", e.toString(), loaded == null ? "none" : loaded);
        }
    }

    private void openNewest() throws IOException {
        List<Path> files;
        try (var list = Files.list(dir)) {
            files = list.filter(p -> p.getFileName().toString().matches(PREFIX + "\\d{4}-\\d{2}\\.mmdb"))
                    .sorted(Comparator.comparing((Path p) -> p.getFileName().toString()).reversed()).toList();
        }
        if (files.isEmpty() || files.get(0).getFileName().toString().equals(loaded)) return;
        Reader old = reader;
        reader = new Reader(files.get(0).toFile(), Reader.FileMode.MEMORY_MAPPED, new CHMCache());
        loaded = files.get(0).getFileName().toString();
        log.info("Location database: {}", loaded);
        if (old != null) old.close();
        for (Path p : files.subList(1, files.size())) Files.deleteIfExists(p);
    }

    private boolean download(YearMonth month) throws IOException, InterruptedException {
        Path part = dir.resolve(PREFIX + month + ".part");
        try (HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NORMAL).build()) {
            HttpResponse<java.io.InputStream> res = http.send(
                    HttpRequest.newBuilder(URI.create(urlTemplate.formatted(month))).timeout(Duration.ofMinutes(10)).build(),
                    HttpResponse.BodyHandlers.ofInputStream());
            try (var body = res.body()) {
                if (res.statusCode() != 200) {
                    log.info("Location database for {} not available (HTTP {})", month, res.statusCode());
                    return false;
                }
                try (var gz = new GZIPInputStream(body, 1 << 16)) {
                    Files.copy(gz, part, StandardCopyOption.REPLACE_EXISTING);
                }
            }
            new Reader(part.toFile(), Reader.FileMode.MEMORY_MAPPED).close();   // throws when the file is damaged
            Files.move(part, dir.resolve(PREFIX + month + ".mmdb"), StandardCopyOption.REPLACE_EXISTING);
            return true;
        } finally {
            Files.deleteIfExists(part);
        }
    }

    public boolean ready() {
        return reader != null;
    }

    public Place find(String ip) {
        Reader r = reader;
        if (r == null || ip == null || !ip.matches("[0-9a-fA-F:.]+")) return Place.UNKNOWN;
        try {
            Map<?, ?> m = r.get(InetAddress.getByName(ip), Map.class);
            if (m == null) return Place.UNKNOWN;
            Map<?, ?> loc = m.get("location") instanceof Map<?, ?> l ? l : Map.of();
            Object region = m.get("subdivisions") instanceof List<?> s && !s.isEmpty() ? s.get(0) : null;
            Object iso = m.get("country") instanceof Map<?, ?> c ? c.get("iso_code") : null;
            return new Place(iso instanceof String s && s.length() == 2 ? s : null, name(region), city(name(m.get("city"))),
                    number(loc.get("latitude")), number(loc.get("longitude")));
        } catch (Exception e) {
            return Place.UNKNOWN;   // unreadable address, or the file was swapped during the read
        }
    }

    private static String name(Object part) {
        return part instanceof Map<?, ?> m && m.get("names") instanceof Map<?, ?> n && n.get("en") instanceof String s
                ? VisitRules.cut(s, 120) : null;
    }

    /** "Berlin (Mitte)" and "Berlin" are one city on the map. */
    static String city(String name) {
        return name == null ? null : name.replaceFirst("\\s*\\(.*\\)$", "").trim();
    }

    private static Double number(Object o) {
        return o instanceof Number n ? n.doubleValue() : null;
    }
}
