package com.finmates.admin.client;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class FmMainClientRestoreUsernameTest {

    private MockRestServiceServer server;
    private FmMainClient client;

    @BeforeEach
    void setUp() {
        RestTemplate restTemplate = new RestTemplate();
        server = MockRestServiceServer.bindTo(restTemplate).build();
        client = new FmMainClient("http://main", "s3cret", restTemplate);
    }

    @Test
    void restore_sendsSecretAndAdminId() {
        server.expect(requestTo("http://main/api/internal/users/7/username/restore"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("X-Internal-Secret", "s3cret"))
                .andExpect(header("X-Admin-User-Id", "3"))
                .andRespond(withSuccess("{\"userId\":7,\"username\":\"alice\"}", MediaType.APPLICATION_JSON));

        Map<String, Object> result = client.restoreUsername(7L, 3L);

        assertThat(result).containsEntry("username", "alice");
        server.verify();
    }

    @Test
    void conflict_keepsStatusAndMainsReason() {
        server.expect(requestTo("http://main/api/internal/users/7/username/restore"))
                .andRespond(withStatus(HttpStatus.CONFLICT).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"error\":\"Someone else uses that name now\"}"));

        assertThatThrownBy(() -> client.restoreUsername(7L, null))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(e -> {
                    ResponseStatusException r = (ResponseStatusException) e;
                    assertThat(r.getStatusCode().value()).isEqualTo(409);
                    assertThat(r.getReason()).isEqualTo("Someone else uses that name now");
                });
    }

    @Test
    void notFound_withoutBody() {
        server.expect(requestTo("http://main/api/internal/users/9/username/restore"))
                .andRespond(withStatus(HttpStatus.NOT_FOUND));

        assertThatThrownBy(() -> client.restoreUsername(9L, null))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("User not found");
    }
}
