package com.finmates.admin.analytics;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** What is kept from a visit: clean page addresses, shortened IPs, browser names and traffic sources. */
final class VisitRules {

    record Device(String type, String browser, String version, String os, boolean bot) {
    }

    record Source(String source, String channel) {
    }

    private VisitRules() {
    }

    /**
     * Places where counting visits needs a yes first: EU/EEA with its territories, UK, Switzerland, and others whose law
     * asks for prior consent or where the sources disagree. Canada: only Quebec. Reviewed 2026-12-26; laws change.
     */
    private static final Set<String> ASK_FIRST = Set.of((
            "AT BE BG HR CY CZ DK EE FI FR DE GR HU IE IT LV LT LU MT NL PL PT RO SK SI ES SE IS LI NO "
            + "AX GF GP MQ RE YT MF GB GI GG JE IM CH "
            + "BR CN CO IN KR NG SA TH TR VN ZA").split(" "));

    /** Also true when the place is unknown: better one question too many than counting someone we had to ask. */
    static boolean askFirst(GeoLookup.Place p) {
        if (p == null || p.country() == null) return true;
        if (p.country().equals("CA")) return p.region() == null || p.region().matches("(?i)qu[eé]bec.*");
        return ASK_FIRST.contains(p.country());
    }

    // Addresses that hold a secret or something private: only the kind of page is kept.
    private static final Map<Pattern, String> MASKED = new LinkedHashMap<>();

    static {
        MASKED.put(Pattern.compile("^/f/[^/]+/watch/.*"), "/f/:link/watch");
        MASKED.put(Pattern.compile("^/f/.+"), "/f/:link");
        MASKED.put(Pattern.compile("^/share/.+"), "/share/:code");
        MASKED.put(Pattern.compile("^/mail/.+"), "/mail");
        MASKED.put(Pattern.compile("^/messages/.+"), "/messages");
        MASKED.put(Pattern.compile("^/(strategies|carts)/(?!ideas$|new$).+"), "/strategies/:id");
        MASKED.put(Pattern.compile("^/positions/.+"), "/positions/:id");
        MASKED.put(Pattern.compile("^/crypto/(uniswap/)?positions/.+"), "/crypto/positions/:id");
        MASKED.put(Pattern.compile("^/portfolios/.+"), "/portfolios/:id");
    }

    private static final Set<String> NOT_RECORDED = Set.of("admin", "oauth2", "logout");

    /** Path without query, hash or private parts; null = don't record this page. */
    static String cleanPath(String raw) {
        if (raw == null || !raw.startsWith("/")) return null;
        String path = raw.split("[?#]", 2)[0].replaceAll("/{2,}", "/");
        if (path.length() > 1 && path.endsWith("/")) path = path.substring(0, path.length() - 1);
        if (path.length() > 1 && NOT_RECORDED.contains(path.substring(1).split("/", 2)[0])) return null;
        for (var rule : MASKED.entrySet()) {
            if (rule.getKey().matcher(path).matches()) return rule.getValue();
        }
        return cut(path, 300);
    }

    /** Page title without an unread count; null for private pages, whose titles can hold a subject or a name. */
    static String cleanTitle(String title, String cleanPath) {
        if (title == null || title.isBlank() || cleanPath == null) return null;
        if (cleanPath.contains("/:") || cleanPath.equals("/mail") || cleanPath.equals("/messages")) return null;
        return cut(title.replaceFirst("^\\(\\d+\\+?\\)\\s*", "").trim(), 200);
    }

    /** a.b.c.0 for IPv4, the first 48 bits for IPv6. */
    static String shortIp(String ip) {
        if (ip == null) return null;
        if (ip.contains(".") && !ip.contains(":")) {
            int dot = ip.lastIndexOf('.');
            return dot > 0 ? cut(ip.substring(0, dot) + ".0", 45) : null;
        }
        try {
            byte[] b = java.net.InetAddress.getByName(ip.replaceAll("[^0-9a-fA-F:.]", "")).getAddress();
            if (b.length == 4) return (b[0] & 255) + "." + (b[1] & 255) + "." + (b[2] & 255) + ".0";
            return String.format("%x:%x:%x::", (b[0] & 255) << 8 | b[1] & 255, (b[2] & 255) << 8 | b[3] & 255,
                    (b[4] & 255) << 8 | b[5] & 255);
        } catch (Exception e) {
            return null;
        }
    }

    private static final Pattern BOT = Pattern.compile("bot\\b|bot/|crawl|spider|slurp|headless|lighthouse|pagespeed|"
            + "phantomjs|puppeteer|playwright|selenium|python|curl|wget|okhttp|java/|go-http|facebookexternalhit|preview|"
            + "monitor|scan", Pattern.CASE_INSENSITIVE);

    // In this order: Edge, Opera and others also say "Chrome", and Safari's version sits behind "Version".
    private static final Pattern VERSION = Pattern.compile("^(?:.*(?:Edg|EdgA|EdgiOS|OPR|OPT|SamsungBrowser|YaBrowser)/|"
            + "(?!.*(?:Edg|EdgA|EdgiOS|OPR|OPT|SamsungBrowser|YaBrowser)/).*(?:Firefox|FxiOS|Chrome|CriOS|Version)/)(\\d{1,4})");

    static Device device(String ua, boolean webdriver) {
        if (ua == null || ua.isBlank()) return new Device("desktop", "Unknown", null, "Unknown", true);
        String type = ua.matches("(?i).*(ipad|tablet).*") || (ua.contains("Android") && !ua.contains("Mobile")) ? "tablet"
                : ua.matches("(?i).*(mobi|iphone|ipod|android).*") ? "mobile" : "desktop";
        String browser = ua.matches(".*(Edg|EdgA|EdgiOS)/.*") ? "Edge"
                : ua.contains("OPR/") || ua.contains("OPT/") ? "Opera"
                : ua.contains("SamsungBrowser/") ? "Samsung Internet"
                : ua.contains("YaBrowser/") ? "Yandex"
                : ua.contains("Firefox/") || ua.contains("FxiOS/") ? "Firefox"
                : ua.contains("Chrome/") || ua.contains("CriOS/") ? "Chrome"
                : ua.contains("Safari/") || ua.contains("iPhone") ? "Safari" : "Other";
        String os = ua.contains("Windows") ? "Windows"
                : ua.matches(".*(iPhone|iPad|iPod).*") ? "iOS"
                : ua.contains("Android") ? "Android"
                : ua.contains("CrOS") ? "ChromeOS"
                : ua.contains("Mac OS X") ? "macOS"
                : ua.contains("Linux") ? "Linux" : "Other";
        var version = VERSION.matcher(ua);
        return new Device(type, browser, version.find() ? version.group(1) : null, os, webdriver || BOT.matcher(ua).find());
    }

    private static final Pattern OS_VERSION = Pattern.compile("(?:iPhone OS|CPU OS|Android) (\\d{1,3})");

    /** Main version of the system. From the browser's own answer (given: "15.0.0") or, on iPhone and Firefox, the user agent. */
    static String osVersion(String ua, String os, String given) {
        if (given != null && given.matches("\\d{1,3}(\\.\\d+)*")) {
            int major = Integer.parseInt(given.split("\\.")[0]);
            // Windows 11 answers 13 and up, Windows 10 answers 1 to 10.
            return "Windows".equals(os) ? (major >= 13 ? "11" : major >= 1 ? "10" : null) : String.valueOf(major);
        }
        var found = OS_VERSION.matcher(ua == null ? "" : ua);
        return found.find() ? found.group(1) : null;
    }

    private static final Pattern SEARCH = Pattern.compile("(^|\\.)(google|bing|duckduckgo|yahoo|yandex|baidu|ecosia|brave|startpage|qwant)\\.");
    private static final Pattern AI = Pattern.compile("(^|\\.)(chatgpt\\.com|openai\\.com|claude\\.ai|perplexity\\.ai|gemini\\.google\\.com|copilot\\.microsoft\\.com)$");
    private static final Pattern SOCIAL = Pattern.compile("(^|\\.)(t\\.co|x\\.com|twitter\\.com|facebook\\.com|instagram\\.com|linkedin\\.com|lnkd\\.in|"
            + "reddit\\.com|youtube\\.com|t\\.me|telegram\\.org|discord\\.com|tiktok\\.com|threads\\.net|farcaster\\.xyz|warpcast\\.com)$");

    /** utm tags win over the referrer. Channel: Direct, Search, AI, Social, Email, Paid, Campaign or Referral. */
    static Source source(String referrer, String utmSource, String utmMedium) {
        String host = host(referrer);
        String medium = utmMedium == null ? "" : utmMedium.toLowerCase();
        if (utmSource != null && !utmSource.isBlank()) {
            String channel = medium.matches(".*(cpc|ppc|paid|ads?|display).*") ? "Paid"
                    : medium.contains("mail") ? "Email" : medium.contains("social") ? "Social" : "Campaign";
            return new Source(cut(utmSource.trim().toLowerCase(), 100), channel);
        }
        if (host == null) return new Source("direct", "Direct");
        String channel = AI.matcher(host).find() ? "AI" : SEARCH.matcher(host).find() ? "Search"
                : SOCIAL.matcher(host).find() ? "Social" : host.contains("mail.") ? "Email" : "Referral";
        return new Source(host, channel);
    }

    /** Host of an outside page; null for our own pages and anything unreadable. */
    static String host(String url) {
        if (url == null || url.isBlank()) return null;
        try {
            String h = URI.create(url.trim()).getHost();
            if (h == null) return null;
            h = h.toLowerCase().replaceFirst("^www\\.", "");
            return h.equals("finmates.com") || h.endsWith(".finmates.com") ? null : cut(h, 100);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    static String cut(String s, int max) {
        if (s == null) return null;
        s = s.replace("\u0000", "");
        return s.length() <= max ? s : s.substring(0, max);
    }
}
