package com.finmates.admin.client;

import com.finmates.admin.dto.AdminUserInsightsDto;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * Read-only lookups for the admin user page: verified wallets (finmates-crypto) and follow counts (fm-social).
 * Uses the short-timeout healthRestTemplate (2 s connect, 5 s read) so a slow service can't stall the page.
 * Callers treat any exception as "unavailable".
 */
@Component
public class UserInsightsClient {

    private final RestTemplate restTemplate;
    private final String cryptoUrl;
    private final String socialUrl;
    private final String internalSecret;

    public UserInsightsClient(@Qualifier("healthRestTemplate") RestTemplate restTemplate,
                              @Value("${fm-admin.fm-crypto.base-url:http://localhost:8087}") String cryptoUrl,
                              @Value("${fm-admin.fm-social.base-url:http://localhost:8091}") String socialUrl,
                              @Value("${fm-admin.internal-secret:dev-local-secret}") String internalSecret) {
        this.restTemplate = restTemplate;
        this.cryptoUrl = cryptoUrl;
        this.socialUrl = socialUrl;
        this.internalSecret = internalSecret;
    }

    /** finmates-crypto GET /api/internal/wallets/{userId}/linked: owner (SIWE-verified) wallets only. */
    public List<AdminUserInsightsDto.Wallet> linkedWallets(Long userId) {
        Map<String, Object> body = get(cryptoUrl + "/api/internal/wallets/" + userId + "/linked",
                new ParameterizedTypeReference<Map<String, Object>>() {});
        Object wallets = body == null ? null : body.get("wallets");
        if (!(wallets instanceof List<?> list)) return List.of();
        return list.stream()
                .filter(Map.class::isInstance)
                .map(w -> (Map<?, ?>) w)
                .map(w -> new AdminUserInsightsDto.Wallet(
                        (String) w.get("address"),
                        w.get("verifiedAt") == null ? null : Instant.parse(w.get("verifiedAt").toString())))
                .toList();
    }

    /** fm-social follow graph counts (internal follows API). */
    public AdminUserInsightsDto.Social followCounts(Long userId) {
        Map<String, Object> summary = get(socialUrl + "/api/internal/follows/followers-summary?userId=" + userId,
                new ParameterizedTypeReference<Map<String, Object>>() {});
        Collection<?> following = get(socialUrl + "/api/internal/follows/following?userId=" + userId,
                new ParameterizedTypeReference<List<Object>>() {});
        Collection<?> mates = get(socialUrl + "/api/internal/follows/mates?userId=" + userId,
                new ParameterizedTypeReference<List<Object>>() {});
        Object followers = summary == null ? null : summary.get("totalCount");
        return new AdminUserInsightsDto.Social(
                followers instanceof Number n ? n.intValue() : null,
                following == null ? null : following.size(),
                mates == null ? null : mates.size());
    }

    private <T> T get(String url, ParameterizedTypeReference<T> type) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Internal-Secret", internalSecret);
        return restTemplate.exchange(url, HttpMethod.GET, new HttpEntity<>(headers), type).getBody();
    }
}
