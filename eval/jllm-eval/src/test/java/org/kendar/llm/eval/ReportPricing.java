package org.kendar.llm.eval;

import org.kendar.llm.eval.report.TokenPricing;
import org.kendar.llm.harness.llm.ModelPricing;
import org.kendar.llm.harness.llm.Usage;

/**
 * The prices of the report: money is reported only when a price is set through the system properties
 * {@code eval.price.input}, {@code eval.price.output}, {@code eval.price.cacheRead}, {@code eval.price.cacheWrite},
 * {@code eval.price.reasoning} (USD per million tokens). Eval-only override, kept in {@link ModelPricing}.
 */
final class ReportPricing {

    private ReportPricing() {
    }

    /** @return null (unpriced) when no price is set */
    static TokenPricing fromSystemProperties() {
        ModelPricing pricing = ModelPricing.fromPerMillion(price("input"), price("output"), price("cacheRead"),
                price("cacheWrite"), price("reasoning"));
        if (pricing.isEmpty()) return null;
        return (input, output, cacheRead, cacheWrite) ->
                pricing.estimate(new Usage(input, output, cacheRead, cacheWrite, 0, 0, 0, 0));
    }

    /** The override in USD per 1M tokens; null (unpriced) when not given or 0. */
    private static Double price(String k) {
        double v = Double.parseDouble(System.getProperty("eval.price." + k, "0"));
        return v > 0 ? v : null;
    }
}
