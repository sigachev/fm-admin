package com.finmates.admin.analytics;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

class VisitRulesTest {

    @ParameterizedTest
    @CsvSource({
            "/token/btc?tab=news#x, /token/btc",
            "/markets/, /markets",
            "/, /",
            "/reset-password?token=secret, /reset-password",
            "/f/AbCdEf123, /f/:link",
            "/f/AbCdEf123/watch/4, /f/:link/watch",
            "/share/abc123, /share/:code",
            "/mail/inbox/99, /mail",
            "/strategies/42, /strategies/:id",
            "/strategies/ideas, /strategies/ideas",
            "/positions/uniswap/arbitrum-one/4711, /positions/:id",
            "/administration, /administration",
    })
    void keepsOnlyThePublicPartOfAnAddress(String raw, String clean) {
        assertThat(VisitRules.cleanPath(raw)).isEqualTo(clean);
    }

    @ParameterizedTest
    @CsvSource({"/admin", "/admin/users/5", "/oauth2/callback", "https://evil.example/x", "javascript:alert(1)"})
    void doesNotRecordThese(String raw) {
        assertThat(VisitRules.cleanPath(raw)).isNull();
    }

    @Test
    void titlesOfPrivatePagesAreDropped() {
        assertThat(VisitRules.cleanTitle("(3) Bitcoin price", "/token/btc")).isEqualTo("Bitcoin price");
        assertThat(VisitRules.cleanTitle("Re: my salary", "/mail")).isNull();
        assertThat(VisitRules.cleanTitle("My hedge", "/strategies/:id")).isNull();
    }

    @ParameterizedTest
    @CsvSource({"203.0.113.77, 203.0.113.0", "2001:db8:1234:5678::1, 2001:db8:1234::", "::ffff:203.0.113.77, 203.0.113.0"})
    void ipsAreShortened(String ip, String kept) {
        assertThat(VisitRules.shortIp(ip)).isEqualTo(kept);
    }

    @Test
    void cityDistrictsAreDropped() {
        assertThat(GeoLookup.city("Berlin (Charlottenburg-Wilmersdorf)")).isEqualTo("Berlin");
        assertThat(GeoLookup.city("Austin")).isEqualTo("Austin");
    }

    @Test
    void readsBrowsers() {
        assertThat(VisitRules.device("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/143.0.0.0 Safari/537.36 Edg/143.0", false))
                .isEqualTo(new VisitRules.Device("desktop", "Edge", "143", "Windows", false));
        assertThat(VisitRules.device("Mozilla/5.0 (iPhone; CPU iPhone OS 19_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/19.0 Mobile/15E148 Safari/604.1", false))
                .isEqualTo(new VisitRules.Device("mobile", "Safari", "19", "iOS", false));
        assertThat(VisitRules.device("Mozilla/5.0 (Linux; Android 15; SM-X910) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/143.0.0.0 Safari/537.36", false).type())
                .isEqualTo("tablet");
        assertThat(VisitRules.device("Mozilla/5.0 (compatible; Googlebot/2.1; +http://www.google.com/bot.html)", false).bot()).isTrue();
        assertThat(VisitRules.device("Mozilla/5.0 (X11; Linux x86_64) Chrome/143.0 Safari/537.36", true).bot()).isTrue();
    }

    @ParameterizedTest
    @CsvSource(nullValues = "-", value = {
            "https://www.google.com/, -, -, google.com, Search",
            "https://chatgpt.com/, -, -, chatgpt.com, AI",
            "https://t.co/abc, -, -, t.co, Social",
            "https://some.blog/post, -, -, some.blog, Referral",
            "https://finmates.com/blog, -, -, direct, Direct",
            "-, -, -, direct, Direct",
            "https://www.google.com/, Newsletter, email, newsletter, Email",
            "-, google, cpc, google, Paid",
    })
    void findsTheSource(String referrer, String utmSource, String utmMedium, String source, String channel) {
        assertThat(VisitRules.source(referrer, utmSource, utmMedium)).isEqualTo(new VisitRules.Source(source, channel));
    }

    @ParameterizedTest
    @CsvSource(nullValues = "-", value = {"DE, Berlin, true", "GB, England, true", "MQ, -, true", "BR, -, true", "CA, Quebec, true", "CA, -, true", "-, -, true",
            "CA, Ontario, false", "US, California, false", "AU, -, false", "JP, -, false"})
    void asksOnlyWhereAYesIsNeeded(String country, String region, boolean ask) {
        assertThat(VisitRules.askFirst(new GeoLookup.Place(country, region, null, null, null))).isEqualTo(ask);
    }

    @ParameterizedTest
    @CsvSource(nullValues = "-", value = {"-, Windows, 15.0.0, 11", "-, Windows, 10.0.0, 10", "-, macOS, 26.1.0, 26", "-, Android, <b>, -",
            "Mozilla/5.0 (iPhone; CPU iPhone OS 19_0 like Mac OS X), iOS, -, 19", "Mozilla/5.0 (Android 15; Mobile) Firefox/140, Android, -, 15"})
    void readsTheSystemVersion(String ua, String os, String given, String version) {
        assertThat(VisitRules.osVersion(ua, os, given)).isEqualTo(version);
    }
}
