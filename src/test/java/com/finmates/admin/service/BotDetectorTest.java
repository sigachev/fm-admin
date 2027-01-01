package com.finmates.admin.service;

import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

class BotDetectorTest {

    private static final LocalDateTime SIGNED_IN = LocalDateTime.of(2026, 11, 20, 10, 0);

    @Test
    void randomNameUnrelatedToEmail_neverVerified_isLikelyBot() {
        var r = BotDetector.evaluate("someone", "Znjtricc", "Xkopgbaw", "lisa.kunzelmann@suhner.com", false, null);
        assertThat(r.likelyBot()).isTrue();
        assertThat(r.reasons()).contains("Random-looking name", "Name doesn't match the email",
                "Email not verified", "Never signed in");
    }

    @Test
    void gmailPaddedWithDots_unverified_isLikelyBot() {
        var r = BotDetector.evaluate("someone", "Anna", "Berg", "a.n.na.ber.g@gmail.com", false, null);
        assertThat(r.likelyBot()).isTrue();
        assertThat(r.reasons()).contains("Gmail address padded with dots");
    }

    @Test
    void realVerifiedUser_isClean() {
        var r = BotDetector.evaluate("someone", "Mike", "Sigachev", "mike.sigachev@gmail.com", true, SIGNED_IN);
        assertThat(r.score()).isZero();
        assertThat(r.reasons()).isEmpty();
    }

    @Test
    void realUserWithUnrelatedEmail_notYetVerified_isNotFlagged() {
        var r = BotDetector.evaluate("someone", "John", "Doe", "cryptoking88@gmail.com", false, null);
        assertThat(r.likelyBot()).isFalse();
    }

    @Test
    void realNamesWithConsonantClusters_areNotGibberish() {
        assertThat(BotDetector.isGibberish("schmidt")).isFalse();
        assertThat(BotDetector.isGibberish("schwarzkopf")).isFalse();
        assertThat(BotDetector.isGibberish("krzysztof")).isFalse();
        assertThat(BotDetector.isGibberish("glynn")).isFalse();
        assertThat(BotDetector.isGibberish("znjtricc")).isTrue();
        assertThat(BotDetector.isGibberish("bcdfgkl")).isTrue();
    }

    @Test
    void placeholderNameUser_doesNotCountAsMismatch() {
        var r = BotDetector.evaluate("someone", "User", "", "whatever@example.com", true, SIGNED_IN);
        assertThat(r.reasons()).doesNotContain("Name doesn't match the email");
    }

    @Test
    void missingFields_doNotThrow() {
        var r = BotDetector.evaluate(null, null, null, null, null, null);
        assertThat(r.reasons()).containsExactly("Email not verified", "Never signed in");
    }

    @Test
    void randomUsernameNeverVerified_isLikelyBot() {
        var r = BotDetector.evaluate("wxjilrbcfqwrbxvxceiuocol", "Kwhj", "Luwokkk", "tclarkmd@example.com", false, null);
        assertThat(r.likelyBot()).isTrue();
        assertThat(r.reasons()).contains("Random-looking username");
        assertThat(BotDetector.isRandomUsername("sxpblzefvvmkjgoqdglhdhk")).isTrue();
        assertThat(BotDetector.isRandomUsername("johnschwartz")).isFalse();
        assertThat(BotDetector.isRandomUsername("maxhirschsprung")).isFalse();
    }
}
