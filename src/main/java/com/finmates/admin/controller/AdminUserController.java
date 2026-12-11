package com.finmates.admin.controller;

import com.finmates.admin.dto.*;
import com.finmates.admin.service.AdminKeycloakService;
import com.finmates.admin.service.AdminModerationService;
import com.finmates.admin.service.AdminUserFilter;
import com.finmates.admin.service.AdminUserService;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.web.PageableDefault;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/admin/users")
@PreAuthorize("hasRole('ADMIN')")
@RequiredArgsConstructor
public class AdminUserController {

    private final AdminUserService userService;
    private final AdminKeycloakService keycloakService;
    private final AdminModerationService moderationService;
    private final com.finmates.admin.service.AdminUserInsightsService insightsService;

    @GetMapping
    public Page<AdminUserDto> listUsers(
            @RequestParam(required = false) String search,
            @RequestParam(required = false) AdminUserFilter.Status status,
            @RequestParam(required = false) Boolean verified,
            @RequestParam(required = false) Boolean signedIn,
            @RequestParam(required = false) Boolean likelyBot,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate createdFrom,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate createdTo,
            @PageableDefault(size = 20) Pageable pageable) {
        return userService.listUsers(new AdminUserFilter(search, status, verified, signedIn, createdFrom, createdTo),
                likelyBot, pageable);
    }

    /** {all, active, disabled, deleted, verified, unverified} for the same filters, for the tabs. */
    @GetMapping("/counts")
    public Map<String, Long> countUsers(
            @RequestParam(required = false) String search,
            @RequestParam(required = false) Boolean verified,
            @RequestParam(required = false) Boolean signedIn,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate createdFrom,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate createdTo) {
        return userService.countUsers(new AdminUserFilter(search, null, verified, signedIn, createdFrom, createdTo));
    }

    /** Creates missing fm-social profiles for existing users. Idempotent. */
    @PostMapping("/social-profiles/backfill")
    public Map<String, Integer> backfillSocialProfiles() {
        return userService.backfillSocialProfiles();
    }

    @GetMapping("/{id}")
    public AdminUserDetailDto getUser(@PathVariable Long id) {
        return userService.getUser(id);
    }

    /** Keycloak account + sessions, verified wallets and follow counts. Each section null when its source is down. */
    @GetMapping("/{id}/insights")
    public com.finmates.admin.dto.AdminUserInsightsDto getInsights(@PathVariable Long id) {
        return insightsService.getInsights(id);
    }

    @PutMapping("/{id}/enabled")
    public AdminUserDto toggleEnabled(
            @PathVariable Long id,
            @RequestBody Map<String, Boolean> body) {
        boolean enabled = Boolean.TRUE.equals(body.get("enabled"));
        return userService.toggleEnabled(id, enabled);
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> deleteUser(@PathVariable Long id) {
        userService.deleteUser(id);
        return ResponseEntity.noContent().build();
    }

    @PutMapping("/{id}/password")
    public ResponseEntity<Map<String, String>> changePassword(
            @PathVariable Long id,
            @RequestBody ChangePasswordRequest request) {
        // Load user to get keycloakId
        AdminUserDetailDto user = userService.getUser(id);
        String keycloakId = user.getKeycloakId();

        if (keycloakId == null || keycloakId.isBlank()) {
            return ResponseEntity.badRequest()
                    .body(Map.of("error", "User has no Keycloak ID (registration incomplete)"));
        }

        // Change password via Keycloak
        keycloakService.changeUserPassword(keycloakId, request.getNewPassword());

        return ResponseEntity.ok(Map.of("message", "Password updated successfully"));
    }

    // ── Ban management ────────────────────────────────────────────────────────

    @PostMapping("/{id}/ban")
    @ResponseStatus(HttpStatus.CREATED)
    public UserBanResponse banUser(
            @PathVariable Long id,
            @RequestBody BanUserRequest request,
            @AuthenticationPrincipal Jwt jwt) {
        return moderationService.banUser(id, request, jwt);
    }

    @PostMapping("/{id}/unban")
    public UserBanResponse unbanUser(
            @PathVariable Long id,
            @AuthenticationPrincipal Jwt jwt) {
        return moderationService.unbanUser(id, jwt);
    }

    public record EmailVerifiedRequest(Boolean verified) {}

    /** Mark the user's email verified or not verified (Keycloak + main DB, via finmates-main). */
    @PutMapping("/{id}/email-verified")
    public Map<String, Object> setEmailVerified(
            @PathVariable Long id,
            @RequestBody EmailVerifiedRequest request,
            @AuthenticationPrincipal Jwt jwt) {
        if (request == null || request.verified() == null) {
            throw new org.springframework.web.server.ResponseStatusException(HttpStatus.BAD_REQUEST, "verified is required");
        }
        return moderationService.setEmailVerified(id, request.verified(), jwt);
    }

    /** Give back the username the user changed away from (held for 60 days); their mailbox address follows. */
    @PostMapping("/{id}/username/restore")
    public ResponseEntity<Map<String, Object>> restoreUsername(@PathVariable Long id, @AuthenticationPrincipal Jwt jwt) {
        try {
            return ResponseEntity.ok(moderationService.restoreUsername(id, jwt));
        } catch (org.springframework.web.server.ResponseStatusException e) {
            // Spring's error page drops the reason; the admin page shows finmates-main's sentence.
            return ResponseEntity.status(e.getStatusCode()).body(Map.of("message", e.getReason() == null ? "Couldn't restore the username" : e.getReason()));
        }
    }

    @GetMapping("/{id}/ban-history")
    public List<UserBanResponse> banHistory(@PathVariable Long id) {
        return moderationService.getBanHistory(id);
    }

    @GetMapping("/{id}/ban-status")
    public BanStatusResponse banStatus(@PathVariable Long id) {
        return moderationService.getBanStatus(id);
    }
}
