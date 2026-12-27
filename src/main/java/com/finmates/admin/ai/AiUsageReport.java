package com.finmates.admin.ai;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.JsonNode;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.stream.Collectors;

/** Adds up what the AI products used and prices it from {@link AiPrices}. A null cost means a model without a price. */
final class AiUsageReport {

    static final String AGENT = "my_agent", HELP_CHAT = "help_chat", NEWSROOM = "newsroom";
    /** Editor helpers belong to the newsroom's bill, but not to the cost of an automatic article. */
    private static final String EDITOR = "editor";

    /** One line of fm-agent's agent_cost or fm-content's ai_cost. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record Row(LocalDate day, long userId, String product, String purpose, String model, long calls, long input, long cacheRead,
               long cacheWrite, long output, long searches, long pictures, double fixedUsd) {

        Row of(String product) {
            return new Row(day, userId, product, purpose, model, calls, input, cacheRead, cacheWrite, output, searches, pictures, fixedUsd);
        }

        boolean priced() {
            return AiPrices.PER_MILLION.containsKey(model) || input + cacheRead + cacheWrite + output == 0;
        }

        double cost() {
            AiPrices.Price p = AiPrices.PER_MILLION.get(model);
            double tokens = p == null ? 0 : (input * p.input() + cacheRead * p.cacheRead() + cacheWrite * p.cacheWrite() + output * p.output()) / 1e6;
            return tokens + searches * AiPrices.PER_WEB_SEARCH + fixedUsd;
        }
    }

    record DayCost(LocalDate day, double costUsd, long calls, Map<String, Double> parts) {
    }

    record ModelCost(String model, long calls, long input, long output, long pictures, double costUsd, boolean priced) {
    }

    record UserCost(long userId, String username, double costUsd, long calls, LocalDate lastDay) {
        UserCost named(String name) {
            return new UserCost(userId, name, costUsd, calls, lastDay);
        }
    }

    /** {@code parts} of a day and of the whole: by product for the overview, by purpose inside a product. */
    record Costs(double costUsd, Map<String, Double> parts, List<DayCost> byDay, List<ModelCost> models, List<UserCost> users,
                 long members, Double cacheShare) {
    }

    record HelpChat(long conversations, long questions, long people, long unanswered, long down, long up, long tickets,
                    Double costPerConversation) {
    }

    record Newsroom(long news, long blog, long published, long pictures, Double costPerArticle) {
    }

    record Month(double spentUsd, Double budgetUsd, String level) {
    }

    private AiUsageReport() {
    }

    static Costs costs(List<Row> rows, LocalDate from, LocalDate to, Function<Row, String> part) {
        List<Row> in = rows.stream().filter(r -> !r.day().isBefore(from) && !r.day().isAfter(to)).toList();
        List<DayCost> byDay = new ArrayList<>();
        for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) {
            LocalDate day = d;
            List<Row> of = in.stream().filter(r -> r.day().equals(day)).toList();
            byDay.add(new DayCost(day, sum(of), of.stream().mapToLong(Row::calls).sum(), parts(of, part)));
        }
        List<ModelCost> models = group(in, Row::model).entrySet().stream()
                .map(e -> new ModelCost(e.getKey(), calls(e.getValue()),
                        e.getValue().stream().mapToLong(r -> r.input() + r.cacheRead() + r.cacheWrite()).sum(),
                        e.getValue().stream().mapToLong(Row::output).sum(), e.getValue().stream().mapToLong(Row::pictures).sum(),
                        sum(e.getValue()), e.getValue().stream().allMatch(Row::priced)))
                .sorted(Comparator.comparingDouble(ModelCost::costUsd).reversed()).toList();
        Map<Long, List<Row>> people = group(in.stream().filter(r -> r.userId() != 0).toList(), Row::userId);
        List<UserCost> users = people.entrySet().stream()
                .map(e -> new UserCost(e.getKey(), null, sum(e.getValue()), calls(e.getValue()),
                        e.getValue().stream().map(Row::day).max(Comparator.naturalOrder()).orElseThrow()))
                .sorted(Comparator.comparingDouble(UserCost::costUsd).reversed()).limit(20).toList();
        long input = in.stream().mapToLong(r -> r.input() + r.cacheRead() + r.cacheWrite()).sum();
        long cached = in.stream().mapToLong(Row::cacheRead).sum();
        return new Costs(sum(in), parts(in, part), byDay, models, users, people.size(), input == 0 ? null : (double) cached / input);
    }

    /** Costs exist only from {@code since} on, so earlier conversations and articles are left out of the averages. */
    static HelpChat helpChat(JsonNode report, double costUsd, LocalDate since) {
        JsonNode chat = report.path("chat");
        return new HelpChat(count(chat, "conversations", null), count(chat, "questions", null), report.path("chatPeople").asLong(),
                count(chat, "unanswered", null), count(chat, "down", null), count(chat, "up", null), count(chat, "tickets", null),
                since == null ? null : per(costUsd, count(chat, "conversations", since)));
    }

    static Newsroom newsroom(JsonNode report, Costs costs, LocalDate since) {
        JsonNode a = report.path("articles");
        double automatic = costs.costUsd() - costs.parts().getOrDefault(EDITOR, 0.0);
        return new Newsroom(count(a, "news", null), count(a, "blog", null), count(a, "published", null),
                costs.models().stream().mapToLong(ModelCost::pictures).sum(),
                since == null ? null : per(automatic, count(a, "news", since) + count(a, "blog", since)));
    }

    static Month month(double spent, Double budget) {
        String level = budget == null ? "none" : spent >= budget ? "over" : spent >= budget * 0.8 ? "near" : "ok";
        return new Month(spent, budget, level);
    }

    private static Double per(double cost, long n) {
        return n == 0 ? null : cost / n;
    }

    private static long count(JsonNode days, String field, LocalDate since) {
        long n = 0;
        for (JsonNode d : days) {
            if (since == null || !LocalDate.parse(d.path("day").asText()).isBefore(since)) n += d.path(field).asLong();
        }
        return n;
    }

    private static double sum(List<Row> rows) {
        return rows.stream().mapToDouble(Row::cost).sum();
    }

    private static long calls(List<Row> rows) {
        return rows.stream().mapToLong(Row::calls).sum();
    }

    private static Map<String, Double> parts(List<Row> rows, Function<Row, String> part) {
        Map<String, Double> out = new TreeMap<>();
        rows.forEach(r -> out.merge(part.apply(r), r.cost(), Double::sum));
        return out;
    }

    private static <K> Map<K, List<Row>> group(List<Row> rows, Function<Row, K> key) {
        return rows.stream().collect(Collectors.groupingBy(key));
    }
}
