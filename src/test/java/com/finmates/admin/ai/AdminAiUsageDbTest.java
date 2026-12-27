package com.finmates.admin.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.finmates.admin.entity.main.AdminUser;
import com.finmates.admin.repository.main.AdminUserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.web.client.ExpectedCount;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.hamcrest.Matchers.startsWith;
import static org.mockito.ArgumentMatchers.anyIterable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/** Both services put together, with the budget in a real scratch Postgres (see AnalyticsReportsDbTest). */
@EnabledIfEnvironmentVariable(named = "ANALYTICS_TEST_DB", matches = ".+")
class AdminAiUsageDbTest {

    static final LocalDate TODAY = LocalDate.now(ZoneOffset.UTC);
    static final String AGENT = """
            {"totals":{"questions":4},"rows":[{"day":"%s","userId":7,"purpose":"chat","model":"claude-sonnet-5-5","calls":2,"output":100000}]}""".formatted(TODAY);
    static final String CONTENT = """
            {"recordedSince":"%1$s","chatPeople":2,"chat":[{"day":"%1$s","conversations":2,"questions":3,"unanswered":1}],"articles":[],
             "rows":[{"day":"%1$s","userId":0,"product":"help_chat","purpose":"answer","model":"claude-haiku-5-5","calls":3,"output":1000000}]}""".formatted(TODAY);

    RestTemplate rt = new RestTemplate();
    MockRestServiceServer server = MockRestServiceServer.bindTo(rt).ignoreExpectOrder(true).build();
    DriverManagerDataSource db = new DriverManagerDataSource(System.getenv("ANALYTICS_TEST_DB"));
    AdminUserRepository users = mock(AdminUserRepository.class);
    AdminAiUsageController controller = new AdminAiUsageController(rt, users, db, new ObjectMapper().registerModule(new JavaTimeModule()),
            "http://agent", "http://content", "s3cret");

    @BeforeEach
    void setUp() {
        controller.createSchema();
        controller.createSchema();
        new JdbcTemplate(db).update("DELETE FROM admin_ai_budget");
        AdminUser anna = new AdminUser();
        anna.setId(7L);
        anna.setUsername("anna");
        when(users.findAllById(anyIterable())).thenReturn(List.of(anna));
    }

    @Test
    void addsUpBothServicesAndTheBudget() {
        server.expect(ExpectedCount.manyTimes(), requestTo(startsWith("http://agent/"))).andExpect(header("X-Internal-Secret", "s3cret"))
                .andRespond(withSuccess(AGENT, MediaType.APPLICATION_JSON));
        server.expect(ExpectedCount.manyTimes(), requestTo(startsWith("http://content/"))).andExpect(header("X-Internal-Secret", "s3cret"))
                .andRespond(withSuccess(CONTENT, MediaType.APPLICATION_JSON));
        assertThat(controller.setBudget(new AdminAiUsageController.Budget(new BigDecimal("1.60")), null).getStatusCode().value()).isEqualTo(204);

        var u = controller.usage(7);

        assertThat(u.missing()).isEmpty();
        assertThat(u.total().costUsd()).isCloseTo(1.5, within(1e-9));
        assertThat(u.total().users()).singleElement().satisfies(x -> assertThat(x.username()).isEqualTo("anna"));
        assertThat(u.month().spentUsd()).isCloseTo(1.5, within(1e-9));
        assertThat(u.month().level()).isEqualTo("near");
        assertThat(u.agent().report().has("rows")).isFalse();
        assertThat(u.agent().report().path("totals").path("questions").asInt()).isEqualTo(4);
        assertThat(u.helpChat().numbers().costPerConversation()).isCloseTo(0.25, within(1e-9));

        controller.setBudget(new AdminAiUsageController.Budget(null), null);
        assertThat(controller.usage(7).month().budgetUsd()).isNull();
        assertThat(controller.setBudget(new AdminAiUsageController.Budget(BigDecimal.ZERO), null).getStatusCode().value()).isEqualTo(400);
    }

    @Test
    void aServiceThatIsDownIsNamedAndTheRestStillShows() {
        server.expect(ExpectedCount.manyTimes(), requestTo(startsWith("http://agent/"))).andRespond(withSuccess(AGENT, MediaType.APPLICATION_JSON));
        server.expect(ExpectedCount.manyTimes(), requestTo(startsWith("http://content/"))).andRespond(withServerError());

        var u = controller.usage(30);

        assertThat(u.missing()).containsExactly("content");
        assertThat(u.helpChat()).isNull();
        assertThat(u.newsroom()).isNull();
        assertThat(u.total().costUsd()).isCloseTo(1.0, within(1e-9));
    }
}
