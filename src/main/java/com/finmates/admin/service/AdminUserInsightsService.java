package com.finmates.admin.service;

import com.finmates.admin.client.UserInsightsClient;
import com.finmates.admin.config.KeycloakAdminProvider;
import com.finmates.admin.dto.AdminUserInsightsDto;
import com.finmates.admin.entity.main.AdminUser;
import com.finmates.admin.repository.main.AdminUserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.keycloak.admin.client.Keycloak;
import org.keycloak.admin.client.resource.UserResource;
import org.keycloak.representations.idm.CredentialRepresentation;
import org.keycloak.representations.idm.UserRepresentation;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import jakarta.ws.rs.NotFoundException;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Gathers the extra facts for the admin user page from Keycloak, finmates-crypto and fm-social, in parallel.
 * Every source is best-effort: a failure or timeout leaves that section null and is logged, never thrown.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AdminUserInsightsService {

    private static final String REALM = "finmates";
    private static final long SOURCE_TIMEOUT_SECONDS = 8;

    private final AdminUserRepository userRepository;
    private final KeycloakAdminProvider keycloakProvider;
    private final UserInsightsClient insightsClient;

    public AdminUserInsightsDto getInsights(Long userId) {
        AdminUser user = userRepository.findById(userId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "User not found: " + userId));

        CompletableFuture<AdminUserInsightsDto.Keycloak> keycloak =
                async("keycloak", userId, () -> keycloak(user.getKeycloakId()));
        CompletableFuture<List<AdminUserInsightsDto.Wallet>> wallets =
                async("wallets", userId, () -> insightsClient.linkedWallets(userId));
        CompletableFuture<AdminUserInsightsDto.Social> social =
                async("social", userId, () -> insightsClient.followCounts(userId));

        return new AdminUserInsightsDto(keycloak.join(), wallets.join(), social.join());
    }

    AdminUserInsightsDto.Keycloak keycloak(String keycloakId) {
        if (keycloakId == null || keycloakId.isBlank()) return AdminUserInsightsDto.Keycloak.notFound();
        try (Keycloak kc = keycloakProvider.newKeycloakAdminClient()) {
            UserResource resource = kc.realm(REALM).users().get(keycloakId);
            UserRepresentation rep;
            try {
                rep = resource.toRepresentation();
            } catch (NotFoundException e) {
                return AdminUserInsightsDto.Keycloak.notFound();
            }
            List<String> credentialTypes = resource.credentials().stream()
                    .map(CredentialRepresentation::getType).filter(Objects::nonNull).distinct().toList();
            List<AdminUserInsightsDto.LinkedLogin> linked = resource.getFederatedIdentity().stream()
                    .map(f -> new AdminUserInsightsDto.LinkedLogin(f.getIdentityProvider(), f.getUserName()))
                    .toList();
            List<AdminUserInsightsDto.Session> sessions = resource.getUserSessions().stream()
                    .map(s -> new AdminUserInsightsDto.Session(
                            s.getIpAddress(),
                            Instant.ofEpochMilli(s.getStart()),
                            Instant.ofEpochMilli(s.getLastAccess()),
                            s.getClients() == null ? List.of() : List.copyOf(s.getClients().values())))
                    .sorted(Comparator.comparing(AdminUserInsightsDto.Session::lastAccess).reversed())
                    .toList();
            return new AdminUserInsightsDto.Keycloak(true, rep.isEnabled(), rep.isEmailVerified(),
                    rep.getCreatedTimestamp() == null ? null : Instant.ofEpochMilli(rep.getCreatedTimestamp()),
                    rep.getRequiredActions() == null ? List.of() : rep.getRequiredActions(),
                    credentialTypes, linked, sessions);
        }
    }

    private static <T> CompletableFuture<T> async(String source, Long userId, Supplier<T> call) {
        return CompletableFuture.supplyAsync(call)
                .orTimeout(SOURCE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .exceptionally(e -> {
                    log.warn("User insights: {} unavailable for user {}: {}", source, userId, e.toString());
                    return null;
                });
    }
}
