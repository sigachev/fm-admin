package com.finmates.admin.client;

import com.finmates.admin.dto.AdminUserInsightsDto;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class UserInsightsClientTest {

    private MockRestServiceServer server;
    private UserInsightsClient client;

    @BeforeEach
    void setUp() {
        RestTemplate restTemplate = new RestTemplate();
        server = MockRestServiceServer.bindTo(restTemplate).build();
        client = new UserInsightsClient(restTemplate, "http://crypto", "http://social", "s3cret");
    }

    @Test
    void linkedWallets_parsesAddressesAndVerifiedAt() {
        server.expect(requestTo("http://crypto/api/internal/wallets/7/linked"))
                .andExpect(header("X-Internal-Secret", "s3cret"))
                .andRespond(withSuccess("""
                        {"userId":7,"wallets":[
                          {"address":"0xabc","verifiedAt":"2026-11-20T10:00:00Z"},
                          {"address":"0xdef","verifiedAt":null}]}""", MediaType.APPLICATION_JSON));

        List<AdminUserInsightsDto.Wallet> wallets = client.linkedWallets(7L);

        assertThat(wallets).containsExactly(
                new AdminUserInsightsDto.Wallet("0xabc", Instant.parse("2026-11-20T10:00:00Z")),
                new AdminUserInsightsDto.Wallet("0xdef", null));
        server.verify();
    }

    @Test
    void followCounts_combinesThreeCalls() {
        server.expect(requestTo("http://social/api/internal/follows/followers-summary?userId=7"))
                .andExpect(header("X-Internal-Secret", "s3cret"))
                .andRespond(withSuccess("{\"totalCount\":12,\"recent\":[]}", MediaType.APPLICATION_JSON));
        server.expect(requestTo("http://social/api/internal/follows/following?userId=7"))
                .andRespond(withSuccess("[1,2,3]", MediaType.APPLICATION_JSON));
        server.expect(requestTo("http://social/api/internal/follows/mates?userId=7"))
                .andRespond(withSuccess("[2]", MediaType.APPLICATION_JSON));

        assertThat(client.followCounts(7L)).isEqualTo(new AdminUserInsightsDto.Social(12, 3, 1));
        server.verify();
    }
}
