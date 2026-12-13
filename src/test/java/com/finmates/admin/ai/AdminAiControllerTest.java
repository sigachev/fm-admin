package com.finmates.admin.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.finmates.admin.entity.main.AdminUser;
import com.finmates.admin.repository.main.AdminUserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyIterable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class AdminAiControllerTest {

    MockRestServiceServer server;
    AdminUserRepository users = mock(AdminUserRepository.class);
    AdminAiController controller;

    @BeforeEach
    void setUp() {
        RestTemplate rt = new RestTemplate();
        server = MockRestServiceServer.bindTo(rt).build();
        controller = new AdminAiController(rt, users, "http://agent", "s3cret");
    }

    @Test
    void reportAddsUsernamesAndClampsDays() {
        AdminUser alice = new AdminUser();
        alice.setId(7L);
        alice.setUsername("alice");
        when(users.findAllById(anyIterable())).thenReturn(List.of(alice));
        server.expect(requestTo("http://agent/api/internal/agent/report?days=365"))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("X-Internal-Secret", "s3cret"))
                .andRespond(withSuccess("{\"topUsers\":[{\"userId\":7},{\"userId\":8}]}", MediaType.APPLICATION_JSON));

        ResponseEntity<Object> r = controller.report(9999);

        JsonNode top = ((JsonNode) r.getBody()).path("topUsers");
        assertThat(top.get(0).path("username").asText()).isEqualTo("alice");
        assertThat(top.get(1).has("username")).isFalse();
        server.verify();
    }

    @Test
    void anEvalConflictKeepsTheAgentsReason() {
        server.expect(requestTo("http://agent/api/internal/agent/eval/run"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withStatus(HttpStatus.CONFLICT).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"error\":\"An eval run is already going.\"}"));

        ResponseEntity<Object> r = controller.runEval(null);

        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(r.getBody()).isEqualTo(Map.of("message", "An eval run is already going."));
    }

    @Test
    void anUnreachableAgentIs502() {
        server.expect(requestTo("http://agent/api/internal/agent/report?days=30"))
                .andRespond(req -> { throw new java.net.ConnectException("refused"); });
        assertThat(controller.report(30).getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY);
    }

    @Test
    void springPicksTheSharedRestTemplate() {
        // The app has two RestTemplate beans; without @Qualifier the service fails to start.
        RestTemplate shared = new RestTemplate();
        try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext()) {
            ctx.registerBean("restTemplate", RestTemplate.class, () -> shared);
            ctx.registerBean("healthRestTemplate", RestTemplate.class, () -> new RestTemplate());
            ctx.registerBean(AdminUserRepository.class, () -> mock(AdminUserRepository.class));
            ctx.registerBean(AdminAiController.class);
            ctx.refresh();
            assertThat(ctx.getBean(AdminAiController.class)).extracting("http").isSameAs(shared);
        }
    }
}
