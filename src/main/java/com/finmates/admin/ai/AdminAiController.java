package com.finmates.admin.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.finmates.admin.entity.main.AdminUser;
import com.finmates.admin.repository.main.AdminUserRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Admin › AI: My agent's cost per user and day, and the nightly eval results. The numbers live in fm-agent
 * ({@code /api/internal/agent/report}); this adds usernames from the main DB. No message text passes through.
 */
@Slf4j
@RestController
@RequestMapping("/api/admin/ai")
@PreAuthorize("hasRole('ADMIN')")
public class AdminAiController {

    private final RestTemplate http;
    private final AdminUserRepository users;
    private final String agentUrl;
    private final String secret;

    public AdminAiController(@Qualifier("restTemplate") RestTemplate http, AdminUserRepository users,
                             @Value("${fm-admin.fm-agent.base-url:http://localhost:8099}") String agentUrl,
                             @Value("${fm-admin.internal-secret:dev-local-secret}") String secret) {
        this.http = http;
        this.users = users;
        this.agentUrl = agentUrl;
        this.secret = secret;
    }

    @GetMapping("/report")
    public ResponseEntity<Object> report(@RequestParam(defaultValue = "30") int days) {
        int d = Math.max(1, Math.min(365, days));
        ResponseEntity<Object> r = call(HttpMethod.GET, "/api/internal/agent/report?days=" + d);
        if (r.getStatusCode().is2xxSuccessful() && r.getBody() instanceof ObjectNode body) {
            addUsernames(body.path("topUsers"));
        }
        return r;
    }

    @PostMapping("/eval/run")
    public ResponseEntity<Object> runEval(@AuthenticationPrincipal Jwt jwt) {
        log.info("event=agent_eval_run_requested by={}", jwt == null ? null : jwt.getClaimAsString("preferred_username"));
        return call(HttpMethod.POST, "/api/internal/agent/eval/run");
    }

    void addUsernames(JsonNode topUsers) {
        if (!topUsers.isArray() || topUsers.isEmpty()) return;
        List<Long> ids = new ArrayList<>();
        topUsers.forEach(u -> ids.add(u.path("userId").asLong()));
        Map<Long, String> names = new HashMap<>();
        for (AdminUser u : users.findAllById(ids)) names.put(u.getId(), u.getUsername());
        topUsers.forEach(u -> {
            String name = names.get(u.path("userId").asLong());
            if (name != null && u instanceof ObjectNode o) o.put("username", name);
        });
    }

    private ResponseEntity<Object> call(HttpMethod method, String path) {
        HttpHeaders h = new HttpHeaders();
        h.set("X-Internal-Secret", secret);
        try {
            ResponseEntity<JsonNode> r = http.exchange(agentUrl + path, method, new HttpEntity<>(h), JsonNode.class);
            return ResponseEntity.status(r.getStatusCode()).body(r.getBody());
        } catch (HttpStatusCodeException e) {
            Object body;
            try {
                body = e.getResponseBodyAs(Map.class);
            } catch (RuntimeException ignored) {
                body = null;
            }
            if (body instanceof Map<?, ?> m && m.get("error") != null) body = Map.of("message", m.get("error"));
            if (body == null || !(body instanceof Map<?, ?> m2 && m2.containsKey("message"))) {
                body = Map.of("message", "My agent answered " + e.getStatusCode().value());
            }
            return ResponseEntity.status(e.getStatusCode()).body(body);
        } catch (ResourceAccessException e) {
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(Map.of("message", "My agent can't be reached."));
        }
    }
}
