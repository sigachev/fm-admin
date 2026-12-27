package com.finmates.admin.ai;

import java.util.Map;

/**
 * The one price list for every AI product, in USD per million tokens (Anthropic list prices, checked 2026-12-26 at
 * platform.claude.com/docs/en/about-claude/pricing). Applied when a report is read, so a change re-prices the past too.
 * Haiku 5.5 costs five times more for a prompt over 100,000 tokens; ours are far below that. Google pictures carry
 * their own price in fm-content.
 */
final class AiPrices {

    record Price(double input, double output, double cacheRead, double cacheWrite) {
    }

    private static final Price SONNET = new Price(2, 10, 0.10, 2.50), OPUS = new Price(4, 20, 0.20, 5);

    static final Map<String, Price> PER_MILLION = Map.of(
            "claude-haiku-5-5", new Price(0.10, 0.50, 0.01, 0.125),
            "claude-sonnet-5-5", SONNET, "claude-sonnet-5-6", SONNET,
            "claude-opus-5-5", OPUS, "claude-opus-5-6", OPUS);

    static final double PER_WEB_SEARCH = 0.01;

    private AiPrices() {
    }
}
