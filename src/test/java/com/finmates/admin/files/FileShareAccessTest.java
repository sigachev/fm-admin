package com.finmates.admin.files;

import com.finmates.admin.files.FileShareStore.Share;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FileShareAccessTest {

    static class MovableClock extends Clock {
        Instant now = Instant.parse("2026-12-11T12:00:00Z");

        @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId z) { return this; }
        @Override public Instant instant() { return now; }
    }

    MovableClock clock = new MovableClock();
    FileShareAccess access = new FileShareAccess("secret", clock);

    Share share(String hash) {
        return new Share(1, "tok123", "T", null, false, null, Instant.now(), hash);
    }

    static HttpStatus status(Throwable e) {
        return (HttpStatus) ((ResponseStatusException) e).getStatusCode();
    }

    @Test
    void storesOnlyAHashAndChecksIt() {
        String hash = access.hashOrNull("open sesame");
        assertThat(hash).startsWith("$2").doesNotContain("open sesame");
        Share s = share(hash);
        assertThat(access.open(s, null)).isFalse();
        String key = access.unlock(s, "open sesame", "1.2.3.4");
        assertThat(access.open(s, key)).isTrue();
        assertThatThrownBy(() -> access.unlock(s, "nope", "1.2.3.4")).satisfies(e -> assertThat(status(e)).isEqualTo(HttpStatus.FORBIDDEN));
    }

    @Test
    void sharesWithoutAPasswordAreOpen() {
        assertThat(access.hashOrNull("")).isNull();
        assertThat(access.hashOrNull(null)).isNull();
        assertThat(access.open(share(null), null)).isTrue();
    }

    @Test
    void keysExpireAndDieWithThePassword() {
        Share s = share(access.hashOrNull("first"));
        String key = access.unlock(s, "first", "ip");
        clock.now = clock.now.plus(Duration.ofHours(11));
        assertThat(access.open(s, key)).isTrue();
        clock.now = clock.now.plus(Duration.ofHours(2));
        assertThat(access.open(s, key)).isFalse();

        String fresh = access.unlock(s, "first", "ip");
        Share changed = share(access.hashOrNull("second"));
        assertThat(access.open(changed, fresh)).isFalse();
        assertThat(access.open(new Share(2, "other", "T", null, false, null, Instant.now(), s.passwordHash()), fresh)).isFalse();
        assertThat(access.open(s, "123.forged")).isFalse();
        assertThat(access.open(s, "garbage")).isFalse();
    }

    @Test
    void tooManyWrongGuessesAreSlowedDownPerShareAndAddress() {
        Share s = share(access.hashOrNull("right"));
        for (int i = 0; i < FileShareAccess.MAX_FAILURES; i++) {
            assertThatThrownBy(() -> access.unlock(s, "wrong", "6.6.6.6")).satisfies(e -> assertThat(status(e)).isEqualTo(HttpStatus.FORBIDDEN));
        }
        assertThatThrownBy(() -> access.unlock(s, "right", "6.6.6.6"))
                .satisfies(e -> assertThat(status(e)).isEqualTo(HttpStatus.TOO_MANY_REQUESTS));
        assertThat(access.unlock(s, "right", "7.7.7.7")).isNotBlank();
        clock.now = clock.now.plus(FileShareAccess.WINDOW).plusSeconds(1);
        assertThat(access.unlock(s, "right", "6.6.6.6")).isNotBlank();
    }

    @Test
    void refusesTooShortOrTooLongPasswords() {
        assertThatThrownBy(() -> access.hashOrNull("abc")).satisfies(e -> assertThat(status(e)).isEqualTo(HttpStatus.BAD_REQUEST));
        assertThatThrownBy(() -> access.hashOrNull("x".repeat(73))).satisfies(e -> assertThat(status(e)).isEqualTo(HttpStatus.BAD_REQUEST));
        assertThat(access.hashOrNull("abcd")).isNotNull();
    }
}
