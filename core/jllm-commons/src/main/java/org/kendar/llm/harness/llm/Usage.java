package org.kendar.llm.harness.llm;

/**
 * Token counts of model calls and their estimated cost.
 *
 * @param reasoningTokens the part of {@code outputTokens} spent on reasoning (thinking), 0 when the provider does not
 *                        report it; priced with the reasoning price when the provider has one, else as output
 * @param costUsd       estimated cost in USD of the priced calls (see {@link ModelPricing})
 * @param unpricedTurns calls that used tokens but whose provider has no pricing, so {@code costUsd} is a lower bound
 */
public record Usage(long inputTokens, long outputTokens, long cacheReadTokens, long cacheCreationTokens,
                    long reasoningTokens, double costUsd, int unpricedTurns) {

    public static final Usage ZERO = new Usage(0, 0, 0, 0, 0, 0, 0);

    public Usage plus(Usage o) {
        return new Usage(inputTokens + o.inputTokens, outputTokens + o.outputTokens,
                cacheReadTokens + o.cacheReadTokens, cacheCreationTokens + o.cacheCreationTokens, reasoningTokens + o.reasoningTokens,
                costUsd + o.costUsd, unpricedTurns + o.unpricedTurns);
    }

    /** Tokens occupying the context window on the request that produced this usage. */
    public long contextTokens() {
        return inputTokens + cacheReadTokens + cacheCreationTokens;
    }

    /** The same tokens with the cost of one call: {@code unpriced} true counts the call as unpriced. */
    public Usage withCost(double cost, boolean unpriced) {
        return new Usage(inputTokens, outputTokens, cacheReadTokens, cacheCreationTokens, reasoningTokens, cost,
                unpriced ? 1 : 0);
    }
}
