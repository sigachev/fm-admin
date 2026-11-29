package com.finmates.admin.dto;

import java.time.Instant;
import java.util.List;

/**
 * Extra facts about a user from other systems, for the admin user page. Each section is null when that system could
 * not be reached (the page shows "unavailable"), so one slow service never hides the rest.
 */
public record AdminUserInsightsDto(Keycloak keycloak, List<Wallet> wallets, Social social) {

    /** Keycloak's view of the account. Sessions are the live ones; IPs are the client IP Keycloak saw. */
    public record Keycloak(boolean found, Boolean enabled, Boolean emailVerified, Instant createdAt,
                           List<String> requiredActions, List<String> credentialTypes,
                           List<LinkedLogin> linkedLogins, List<Session> sessions) {
        public static Keycloak notFound() {
            return new Keycloak(false, null, null, null, List.of(), List.of(), List.of(), List.of());
        }
    }

    public record LinkedLogin(String provider, String username) {}

    public record Session(String ipAddress, Instant started, Instant lastAccess, List<String> clients) {}

    /** Verified (owner) wallet from finmates-crypto. */
    public record Wallet(String address, Instant verifiedAt) {}

    /** Follow graph counts from fm-social. */
    public record Social(Integer followers, Integer following, Integer mates) {}
}
