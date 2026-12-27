package com.finmates.admin.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.finmates.admin.ai.AiUsageReport.Costs;
import com.finmates.admin.ai.AiUsageReport.Row;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class AiUsageReportTest {

    static final LocalDate D1 = LocalDate.parse("2026-12-01"), D2 = D1.plusDays(1), D3 = D1.plusDays(2);

    static Row row(LocalDate day, long user, String product, String purpose, String model, long in, long out) {
        return new Row(day, user, product, purpose, model, 1, in, 0, 0, out, 0, 0, 0);
    }

    @Test
    void everythingIsPricedFromOneList() {
        Row all = new Row(D1, 0, "newsroom", "sources", "claude-sonnet-5-5", 1, 1_000_000, 1_000_000, 1_000_000, 1_000_000, 3, 0, 0);
        assertThat(all.cost()).isCloseTo(2 + 0.10 + 2.50 + 10 + 0.03, within(1e-9));
        Row picture = new Row(D1, 0, "newsroom", "pictures", "gemini-nano-banana-2.1", 1, 0, 0, 0, 0, 0, 4, 0.15);
        assertThat(picture.cost()).isEqualTo(0.15);
        assertThat(picture.priced()).isTrue();
        assertThat(row(D1, 0, "my_agent", "chat", "some-new-model", 5, 5).priced()).isFalse();
    }

    @Test
    void costsPerDayPartModelAndMember() {
        Costs c = AiUsageReport.costs(List.of(
                row(D1, 7, "my_agent", "chat", "claude-sonnet-5-5", 0, 1_000_000),
                row(D3, 7, "help_chat", "answer", "claude-haiku-5-5", 0, 1_000_000),
                row(D3, 0, "help_chat", "answer", "claude-haiku-5-5", 0, 1_000_000),
                row(D3.plusDays(1), 9, "help_chat", "answer", "claude-haiku-5-5", 0, 1_000_000)), D1, D3, Row::product);

        assertThat(c.costUsd()).isCloseTo(11, within(1e-9));
        assertThat(c.parts()).isEqualTo(Map.of("my_agent", 10.0, "help_chat", 1.0));
        assertThat(c.byDay()).extracting(AiUsageReport.DayCost::costUsd).containsExactly(10.0, 0.0, 1.0);
        assertThat(c.models()).extracting(AiUsageReport.ModelCost::model).containsExactly("claude-sonnet-5-5", "claude-haiku-5-5");
        assertThat(c.members()).isEqualTo(1);
        assertThat(c.users()).singleElement().satisfies(u -> {
            assertThat(u.costUsd()).isCloseTo(10.5, within(1e-9));
            assertThat(u.lastDay()).isEqualTo(D3);
        });
    }

    @Test
    void averagesLeaveOutDaysBeforeCostsWereRecorded() throws Exception {
        var report = new ObjectMapper().readTree("""
                {"chatPeople": 3, "chat": [{"day":"2026-12-01","conversations":90,"unanswered":5},{"day":"2026-12-02","conversations":10,"unanswered":1}],
                 "articles": [{"day":"2026-12-01","news":50,"blog":1,"published":40},{"day":"2026-12-02","news":4,"blog":1,"published":3}]}""");
        var chat = AiUsageReport.helpChat(report, 2.0, D2);
        assertThat(chat.conversations()).isEqualTo(100);
        assertThat(chat.unanswered()).isEqualTo(6);
        assertThat(chat.costPerConversation()).isEqualTo(0.2);
        assertThat(AiUsageReport.helpChat(report, 0, null).costPerConversation()).isNull();

        Costs c = AiUsageReport.costs(List.of(row(D2, 0, "newsroom", "write", "claude-sonnet-5-5", 0, 1_000_000),
                row(D2, 0, "newsroom", "editor", "claude-sonnet-5-5", 0, 1_000_000)), D1, D2, Row::purpose);
        var news = AiUsageReport.newsroom(report, c, D2);
        assertThat(news.news() + news.blog()).isEqualTo(56);
        assertThat(news.costPerArticle()).isEqualTo(2.0); // $10 without the editor helpers / 5 articles
    }

    @Test
    void theBudgetWarnsFromEightyPercent() {
        assertThat(AiUsageReport.month(5, null).level()).isEqualTo("none");
        assertThat(AiUsageReport.month(79.9, 100.0).level()).isEqualTo("ok");
        assertThat(AiUsageReport.month(80, 100.0).level()).isEqualTo("near");
        assertThat(AiUsageReport.month(100, 100.0).level()).isEqualTo("over");
    }
}
