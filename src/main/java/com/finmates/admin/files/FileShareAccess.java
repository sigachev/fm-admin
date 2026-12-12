package com.finmates.admin.files;

import com.finmates.admin.files.FileShareStore.Share;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Base64;
import java.util.Deque;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Password-protected shares. The password is stored as a BCrypt hash. A visitor who types it gets an access key
 * (expiry + HMAC over the share token, expiry and current password hash), valid 12 hours; it goes in {@code ?key=}
 * because downloads are plain links. Changing or removing the password invalidates old keys.
 * Wrong guesses: at most {@value #MAX_FAILURES} per share and IP in {@link #WINDOW}, then 429.
 */
@Component
public class FileShareAccess {

    static final Duration KEY_TTL = Duration.ofHours(12);
    static final int MAX_FAILURES = 10;
    static final Duration WINDOW = Duration.ofMinutes(15);
    static final int PASSWORD_MIN = 4;
    static final int PASSWORD_MAX = 72; // BCrypt only reads 72 bytes

    private final BCryptPasswordEncoder bcrypt = new BCryptPasswordEncoder();
    private final byte[] secret;
    private final Clock clock;
    private final ConcurrentHashMap<String, Deque<Instant>> failures = new ConcurrentHashMap<>();

    @Autowired
    public FileShareAccess(@Value("${fm-admin.internal-secret}") String internalSecret) {
        this(internalSecret, Clock.systemUTC());
    }

    FileShareAccess(String internalSecret, Clock clock) {
        this.clock = clock;
        try {
            this.secret = MessageDigest.getInstance("SHA-256")
                    .digest(("fm-admin file share keys|" + internalSecret).getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** BCrypt hash of a new password, or null to remove it. */
    public String hashOrNull(String password) {
        if (password == null || password.isEmpty()) return null;
        int bytes = password.getBytes(StandardCharsets.UTF_8).length;
        if (password.length() < PASSWORD_MIN || bytes > PASSWORD_MAX) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "The password must be " + PASSWORD_MIN + " to " + PASSWORD_MAX + " characters");
        }
        return bcrypt.encode(password);
    }

    public boolean open(Share s, String key) {
        return s.passwordHash() == null || validKey(s, key);
    }

    /** Checks the password and returns an access key; 403 on a wrong one, 429 after too many. */
    public String unlock(Share s, String password, String clientIp) {
        if (s.passwordHash() == null) return "";
        String who = s.token() + "|" + (clientIp == null ? "" : clientIp);
        Deque<Instant> recent = failures.computeIfAbsent(who, k -> new ArrayDeque<>());
        synchronized (recent) {
            Instant cutoff = clock.instant().minus(WINDOW);
            while (!recent.isEmpty() && recent.peekFirst().isBefore(cutoff)) recent.pollFirst();
            if (recent.size() >= MAX_FAILURES) {
                throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Too many wrong tries. Wait 15 minutes and try again.");
            }
            if (password == null || !bcrypt.matches(password, s.passwordHash())) {
                recent.addLast(clock.instant());
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Wrong password.");
            }
            failures.remove(who);
        }
        return issueKey(s);
    }

    String issueKey(Share s) {
        long exp = clock.instant().plus(KEY_TTL).getEpochSecond();
        return exp + "." + mac(s, exp);
    }

    boolean validKey(Share s, String key) {
        if (key == null) return false;
        int dot = key.indexOf('.');
        if (dot <= 0) return false;
        long exp;
        try {
            exp = Long.parseLong(key.substring(0, dot));
        } catch (NumberFormatException e) {
            return false;
        }
        if (Instant.ofEpochSecond(exp).isBefore(clock.instant())) return false;
        return MessageDigest.isEqual(mac(s, exp).getBytes(StandardCharsets.US_ASCII),
                key.substring(dot + 1).getBytes(StandardCharsets.US_ASCII));
    }

    private String mac(Share s, long exp) {
        try {
            Mac m = Mac.getInstance("HmacSHA256");
            m.init(new SecretKeySpec(secret, "HmacSHA256"));
            byte[] out = m.doFinal((s.token() + "|" + exp + "|" + s.passwordHash()).getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(out);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
