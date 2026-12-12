package com.finmates.admin.controller;

import com.finmates.admin.client.FmMainClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

/**
 * Admin › Mail › Accounts: every verified account should have a username that works as an address and a mailbox.
 * The work happens in finmates-main (users, usernames, Keycloak); this only passes it through.
 */
@Slf4j
@RestController
@RequestMapping("/api/admin/mail-accounts")
@PreAuthorize("hasRole('ADMIN')")
@RequiredArgsConstructor
public class AdminMailAccountsController {

    private final FmMainClient main;

    @GetMapping("/check")
    public ResponseEntity<Object> check() {
        return main.mailAccounts(HttpMethod.GET, "check");
    }

    @GetMapping("/fix")
    public ResponseEntity<Object> progress() {
        return main.mailAccounts(HttpMethod.GET, "fix");
    }

    @PostMapping("/fix")
    public ResponseEntity<Object> fix(@AuthenticationPrincipal Jwt jwt) {
        log.info("event=mail_accounts_fix_started by={}", jwt == null ? null : jwt.getClaimAsString("preferred_username"));
        return main.mailAccounts(HttpMethod.POST, "fix");
    }
}
