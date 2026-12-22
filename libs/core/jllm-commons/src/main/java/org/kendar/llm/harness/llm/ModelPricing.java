package org.kendar.llm.harness.llm;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Price of a model in the shape of a LiteLLM price entry: USD per token. A null price is unpriced, an explicit 0 is
 * free. Unknown keys are rejected on deserialization. Prices are estimates for display; nothing enforces them.
 * Input tokens exclude the cache tokens (see {@link Usage}), which have their own prices. Output tokens include the
 * reasoning tokens, which are priced separately only when the reasoning price is set.
 *
 * @param inputCostPerToken         price of a non-cached input token
 * @param outputCostPerToken        price of an output token
 * @param cacheReadInputTokenCost   price of a token read from the prompt cache
 * @param cacheCreationInputTokenCost price of a token written to the prompt cache
 * @param outputCostPerReasoningToken price of a reasoning (thinking) token; unset means reasoning is priced as output
 */
@JsonIgnoreProperties(ignoreUnknown = false)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ModelPricing(@JsonProperty("input_cost_per_token") Double inputCostPerToken,
                           @JsonProperty("output_cost_per_token") Double outputCostPerToken,
                           @JsonProperty("cache_read_input_token_cost") Double cacheReadInputTokenCost,
                           @JsonProperty("cache_creation_input_token_cost") Double cacheCreationInputTokenCost,
                           @JsonProperty("output_cost_per_reasoning_token") Double outputCostPerReasoningToken) {

    private static final double MILLION = 1_000_000d;

    public ModelPricing {
        check("input_cost_per_token", inputCostPerToken);
        check("output_cost_per_token", outputCostPerToken);
        check("cache_read_input_token_cost", cacheReadInputTokenCost);
        check("cache_creation_input_token_cost", cacheCreationInputTokenCost);
        check("output_cost_per_reasoning_token", outputCostPerReasoningToken);
    }

    private static void check(String key, Double v) {
        if (v != null && (v.isNaN() || v.isInfinite() || v < 0)) {
            throw new IllegalArgumentException("Pricing " + key + " must be a finite number >= 0");
        }
    }

    /** Prices given in USD per 1M tokens (UI and text only); null stays unpriced. */
    public static ModelPricing fromPerMillion(Double input, Double output, Double cacheRead, Double cacheCreation,
                                              Double reasoning) {
        return new ModelPricing(perToken(input), perToken(output), perToken(cacheRead), perToken(cacheCreation),
                perToken(reasoning));
    }

    private static Double perToken(Double perMillion) {
        return perMillion == null ? null : perMillion / MILLION;
    }

    private static Double perMillion(Double perToken) {
        return perToken == null ? null : perToken * MILLION;
    }

    @JsonIgnore
    public Double inputPerMillion() {
        return perMillion(inputCostPerToken);
    }

    @JsonIgnore
    public Double outputPerMillion() {
        return perMillion(outputCostPerToken);
    }

    @JsonIgnore
    public Double cacheReadPerMillion() {
        return perMillion(cacheReadInputTokenCost);
    }

    @JsonIgnore
    public Double cacheCreationPerMillion() {
        return perMillion(cacheCreationInputTokenCost);
    }

    @JsonIgnore
    public Double reasoningPerMillion() {
        return perMillion(outputCostPerReasoningToken);
    }

    /** True when no price is set at all. */
    @JsonIgnore
    public boolean isEmpty() {
        return inputCostPerToken == null && outputCostPerToken == null && cacheReadInputTokenCost == null
                && cacheCreationInputTokenCost == null
                && outputCostPerReasoningToken == null;
    }

    /** Estimated cost in USD of the usage; an unset price counts as 0. */
    public double estimate(Usage u) {
        if (u == null) return 0;
        long reasoning = Math.min(Math.max(u.reasoningTokens() - u.estimatedReasoningTokens(), 0), u.outputTokens());
        double reasoningPrice = outputCostPerReasoningToken != null ? outputCostPerReasoningToken
                : nz(outputCostPerToken);
        return u.inputTokens() * nz(inputCostPerToken) + (u.outputTokens() - reasoning) * nz(outputCostPerToken)
                + reasoning * reasoningPrice
                + u.cacheReadTokens() * nz(cacheReadInputTokenCost)
                + u.cacheCreationTokens() * nz(cacheCreationInputTokenCost);
    }

    private static double nz(Double d) {
        return d == null ? 0 : d;
    }
}
