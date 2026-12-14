package com.finmates.admin.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Kubernetes calls the liveness and readiness probes without a token. If security answered 401 the pod would
 * never become ready, and a rollout would hang. Other health details stay closed.
 */
@WebMvcTest(controllers = ProbePathsSecurityTest.class)
@Import(SecurityConfig.class)
@TestPropertySource(properties = "spring.security.oauth2.resourceserver.jwt.issuer-uri=https://auth.example.test/realms/finmates")
class ProbePathsSecurityTest {

    @Autowired MockMvc mockMvc;

    @MockBean JwtDecoder jwtDecoder;

    @Test
    void probePathsNeedNoToken() throws Exception {
        for (String path : List.of("/actuator/health/liveness", "/actuator/health/readiness")) {
            int status = mockMvc.perform(get(path)).andReturn().getResponse().getStatus();
            assertThat(status).as(path).isNotIn(401, 403);
        }
    }

    @Test
    void otherHealthDetailsStayClosed() throws Exception {
        int status = mockMvc.perform(get("/actuator/health/db")).andReturn().getResponse().getStatus();
        assertThat(status).isIn(401, 403);
    }
}
