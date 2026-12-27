package com.finmates.admin.analytics;

import com.finmates.admin.config.SecurityConfig;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.never;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = {VisitCollector.class, AdminAnalyticsController.class})
@Import(SecurityConfig.class)
@TestPropertySource(properties = "spring.security.oauth2.resourceserver.jwt.issuer-uri=https://auth.example.test/realms/finmates")
class VisitCollectorTest {

    static final UUID SESSION = UUID.randomUUID();

    @Autowired MockMvc mvc;
    @MockBean VisitStore store;
    @MockBean GeoLookup geo;
    @MockBean AnalyticsReports reports;
    @MockBean JwtDecoder jwtDecoder;

    private static MockHttpServletRequestBuilder visit(String ip, String pages) {
        return visit("https://finmates.com", ip, pages);
    }

    private static MockHttpServletRequestBuilder visit(String origin, String ip, String pages) {
        return post("/public/visits").contentType(MediaType.TEXT_PLAIN).header("Origin", origin)
                .header("X-Real-IP", ip).header("User-Agent", "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) Firefox/140.0")
                .content("{\"visitor\":\"" + UUID.randomUUID() + "\",\"session\":\"" + SESSION + "\",\"consentVersion\":1,\"consentedAt\":\"2026-12-26T10:00:00Z\",\"pages\":" + pages + "}");
    }

    private static String page(String path, long ago, long active) {
        return "[{\"id\":\"" + UUID.randomUUID() + "\",\"path\":\"" + path + "\",\"title\":\"T\",\"ago\":" + ago
                + ",\"active\":" + active + ",\"scroll\":400}]";
    }

    @Test
    void savesACleanedVisit() throws Exception {
        when(geo.find("203.0.113.9")).thenReturn(new GeoLookup.Place("DE", "Berlin", "Berlin", 52.5, 13.4));
        mvc.perform(visit("203.0.113.9", page("/token/btc?x=1", 20_000, 90_000))).andExpect(status().isNoContent());

        ArgumentCaptor<VisitStore.Hit> hit = ArgumentCaptor.forClass(VisitStore.Hit.class);
        verify(store, timeout(3000)).save(hit.capture());
        assertThat(hit.getValue().ip()).isEqualTo("203.0.113.0");
        assertThat(hit.getValue().place().city()).isEqualTo("Berlin");
        VisitStore.View v = hit.getValue().views().get(0);
        assertThat(v.path()).isEqualTo("/token/btc");
        assertThat(v.activeMs()).as("never longer than the page was open").isEqualTo(20_000);
        assertThat(v.scrollPct()).isEqualTo(100);
        assertThat(Duration.between(v.startedAt(), Instant.now())).isBetween(Duration.ofSeconds(20), Duration.ofSeconds(25));
    }

    private static GeoLookup.Place in(String country, String region) {
        return new GeoLookup.Place(country, region, null, null, null);
    }

    private static MockHttpServletRequestBuilder noConsent(String ip) {
        return post("/public/visits").header("Origin", "https://finmates.com").header("X-Real-IP", ip).header("User-Agent", "Firefox/140.0")
                .content("{\"visitor\":\"" + UUID.randomUUID() + "\",\"session\":\"" + SESSION + "\",\"pages\":" + page("/", 0, 0) + "}");
    }

    @Test
    void withoutAYesOnlyWhereTheLawAllowsIt() throws Exception {
        when(geo.find("192.0.2.1")).thenReturn(in("DE", "Berlin"));
        when(geo.find("192.0.2.2")).thenReturn(GeoLookup.Place.UNKNOWN);
        when(geo.find("192.0.2.3")).thenReturn(in("US", "Texas"));
        mvc.perform(noConsent("192.0.2.1")).andExpect(status().isForbidden());
        mvc.perform(noConsent("192.0.2.2")).andExpect(status().isForbidden());
        verify(store, after(300).never()).save(any());
        mvc.perform(noConsent("192.0.2.3")).andExpect(status().isNoContent());
        ArgumentCaptor<VisitStore.Hit> hit = ArgumentCaptor.forClass(VisitStore.Hit.class);
        verify(store, timeout(3000)).save(hit.capture());
        assertThat(hit.getValue().consent()).isNull();
    }

    @Test
    void tellsTheBrowserWhetherToAsk() throws Exception {
        when(geo.find("192.0.2.1")).thenReturn(in("FR", null));
        when(geo.find("192.0.2.3")).thenReturn(in("US", "Texas"));
        mvc.perform(get("/public/visits/rule").header("Origin", "https://finmates.com").header("X-Real-IP", "192.0.2.1"))
                .andExpect(jsonPath("$.ask").value(true)).andExpect(header().string("Cache-Control", "no-store"));
        mvc.perform(get("/public/visits/rule").header("Origin", "https://finmates.com").header("X-Real-IP", "192.0.2.3"))
                .andExpect(jsonPath("$.ask").value(false)).andExpect(jsonPath("$.country").value("US"));
        mvc.perform(get("/public/visits/rule").header("X-Real-IP", "192.0.2.9")).andExpect(jsonPath("$.ask").value(true));
    }

    @Test
    void keepsOnlyKnownEvents() throws Exception {
        when(geo.find(any())).thenReturn(GeoLookup.Place.UNKNOWN);
        String events = "[],\"events\":[{\"id\":\"" + UUID.randomUUID() + "\",\"name\":\"sign_up\",\"ago\":5},{\"id\":\""
                + UUID.randomUUID() + "\",\"name\":\"<script>\",\"ago\":5},{\"id\":\"" + UUID.randomUUID()
                + "\",\"name\":\"outbound\",\"ago\":5,\"detail\":\"https://arbiscan.io/address/0xabc\"},{\"id\":\""
                + UUID.randomUUID() + "\",\"name\":\"form_start\",\"ago\":5,\"detail\":\"/messages/anna?x=1\"}]";
        mvc.perform(visit("203.0.113.10", events)).andExpect(status().isNoContent());
        ArgumentCaptor<VisitStore.Hit> hit = ArgumentCaptor.forClass(VisitStore.Hit.class);
        verify(store, timeout(3000)).save(hit.capture());
        assertThat(hit.getValue().events()).extracting(VisitStore.Event::name).containsExactly("sign_up", "outbound", "form_start");
        assertThat(hit.getValue().events().get(2).detail()).as("private pages stay masked").isEqualTo("/messages");
        assertThat(hit.getValue().events().get(1).detail()).as("only the site, never the address").isEqualTo("arbiscan.io");
        assertThat(hit.getValue().consent().at()).isEqualTo("2026-12-26T10:00:00Z");
    }

    @Test
    void refusesOtherSitesJunkAndFloods() throws Exception {
        mvc.perform(visit("https://evil.example", "198.51.100.1", page("/", 0, 0))).andExpect(status().isForbidden());
        mvc.perform(post("/public/visits").contentType(MediaType.TEXT_PLAIN).content("{}")).andExpect(status().isBadRequest());
        mvc.perform(post("/public/visits").header("Origin", "https://finmates.com").content("not json")).andExpect(status().isBadRequest());
        mvc.perform(post("/public/visits").header("Origin", "https://finmates.com").content("x".repeat(20_000)))
                .andExpect(status().isPayloadTooLarge());
        for (int i = 0; i < VisitCollector.MAX_PER_MINUTE; i++) mvc.perform(visit("198.51.100.2", page("/admin", 0, 0)));
        mvc.perform(visit("198.51.100.2", page("/", 0, 0))).andExpect(status().isTooManyRequests());
        verify(store, after(300).never()).save(any());
    }

    @Test
    void onlyASignedInMemberCanBeLinked() throws Exception {
        mvc.perform(post("/public/visits/me").param("session", SESSION.toString())).andExpect(status().isUnauthorized());
        verify(store, never()).setMember(any(), anyString(), org.mockito.ArgumentMatchers.anyBoolean());

        token("member", List.of());
        mvc.perform(post("/public/visits/me").param("session", SESSION.toString()).header("Authorization", "Bearer member"))
                .andExpect(status().isNoContent());
        verify(store, timeout(3000)).setMember(SESSION, "kc-member", false);

        token("boss", List.of("admin"));
        mvc.perform(post("/public/visits/me").param("session", SESSION.toString()).header("Authorization", "Bearer boss"))
                .andExpect(status().isNoContent());
        verify(store, timeout(3000)).setMember(SESSION, "kc-boss", true);
    }

    @Test
    void reportsAreForAdminsOnly() throws Exception {
        token("member", List.of());
        token("boss", List.of("admin"));
        mvc.perform(get("/api/admin/analytics/pages")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/admin/analytics/pages").header("Authorization", "Bearer member")).andExpect(status().isForbidden());
        mvc.perform(get("/api/admin/analytics/pages").header("Authorization", "Bearer boss")).andExpect(status().isOk());
    }

    private void token(String name, List<String> roles) {
        when(jwtDecoder.decode(name)).thenReturn(Jwt.withTokenValue(name).header("alg", "none").subject("kc-" + name)
                .claim("realm_access", Map.of("roles", roles)).build());
    }
}
