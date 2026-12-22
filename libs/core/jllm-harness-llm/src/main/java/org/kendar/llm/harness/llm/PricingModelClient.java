package org.kendar.llm.harness.llm;

import java.util.function.Consumer;

/**
 * Stamps the estimated cost of each call onto its {@link Usage}, priced with the provider this client serves (so a
 * fallback chain prices every turn with the provider that answered). A provider without pricing leaves the cost at 0
 * and counts the call as unpriced when it used tokens. A call made with the caller's own provider key costs the
 * caller nothing: its cost is 0 and it is not counted as unpriced.
 */
public final class PricingModelClient implements ModelClient {

    private final ModelClient delegate;
    private final ModelPricing pricing;

    public PricingModelClient(ModelClient delegate, ModelPricing pricing) {
        this.delegate = delegate;
        this.pricing = pricing;
    }

    /**
     * The single place where the cost of a call is decided: the cost the provider reported for it (such as LiteLLM's
     * {@code x-litellm-response-cost}) when there is one, else the local estimate.
     */
    private Usage stamp(Usage usage) {
        if (usage == null) return null;
        if (OwnKeyCall.own()) return usage.withCost(0, false);
        boolean used = usage.inputTokens() + usage.outputTokens() + usage.cacheReadTokens()
                + usage.cacheCreationTokens() > 0;
        Double reported = ReportedCost.get();
        if (reported != null) return usage.withCost(reported, false);
        if (pricing == null) return usage.withCost(0, used);
        return usage.withCost(pricing.estimate(usage), false);
    }

    private ModelResponse stamp(ModelResponse r) {
        return r == null ? null : new ModelResponse(r.content(), r.stopReason(), stamp(r.usage()));
    }

    private Consumer<Usage> stamp(Consumer<Usage> sink) {
        return sink == null ? null : u -> sink.accept(stamp(u));
    }

    @Override
    public ModelResponse complete(ModelRequest request) {
        OwnKeyCall.clear();
        ReportedCost.clear();
        return stamp(delegate.complete(request));
    }

    @Override
    public ModelResponse complete(ModelRequest request, CancelToken cancel) {
        OwnKeyCall.clear();
        ReportedCost.clear();
        return stamp(delegate.complete(request, cancel));
    }

    @Override
    public ModelResponse stream(ModelRequest request, CancelToken cancel, StreamListener listener) {
        OwnKeyCall.clear();
        ReportedCost.clear();
        return stamp(delegate.stream(request, cancel, listener));
    }

    @Override
    public String simpleComplete(String chatId, String system, String user, int maxTokens) {
        return delegate.simpleComplete(chatId, system, user, maxTokens);
    }

    @Override
    public String simpleComplete(String chatId, String system, String user, int maxTokens, Double temperature,
                                 Consumer<Usage> usageSink) {
        OwnKeyCall.clear();
        ReportedCost.clear();
        return delegate.simpleComplete(chatId, system, user, maxTokens, temperature, stamp(usageSink));
    }

    @Override
    public String simpleComplete(String chatId, String system, String user, int maxTokens, Consumer<Usage> usageSink) {
        OwnKeyCall.clear();
        ReportedCost.clear();
        return delegate.simpleComplete(chatId, system, user, maxTokens, stamp(usageSink));
    }
}
