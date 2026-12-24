package org.kendar.llm.harness.llm;

import org.junit.jupiter.api.Test;
import org.kendar.llm.harness.session.ChatSessionData;
import org.kendar.llm.harness.session.ChatSessionService;
import org.kendar.llm.harness.session.InMemoryChatSessionStore;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.kendar.llm.harness.HarnessTestSupport.MAPPER;

class PricingModelClientTest {

    /** Answers with fixed usage, or fails. */
    private static final class Fixed implements ModelClient {
        final Usage usage;
        final boolean fail;

        Fixed(Usage usage, boolean fail) {
            this.usage = usage;
            this.fail = fail;
        }

        @Override
        public ModelResponse complete(ModelRequest request) {
            if (fail) throw new ModelException("down");
            return new ModelResponse(MAPPER.createArrayNode(), "end_turn", usage);
        }

        @Override
        public String simpleComplete(String chatId, String system, String user, int maxTokens) {
            return simpleComplete(chatId, system, user, maxTokens, (Consumer<Usage>) null);
        }

        @Override
        public String simpleComplete(String chatId, String system, String user, int maxTokens, Consumer<Usage> sink) {
            if (fail) throw new ModelException("down");
            if (sink != null) sink.accept(usage);
            return "ok";
        }
    }

    private static final Usage TOKENS = new Usage(1000, 100, 0, 0, 0, 0, 0, 0);
    private static final ModelPricing PRICE = new ModelPricing(0.001, 0.01, null, null, null); // 1.0 + 1.0 per call

    private static ModelRequest request() {
        return new ModelRequest(null, "p", "", MAPPER.createArrayNode(), List.of(), 0);
    }

    @Test
    void completeAndSimpleCompleteAreStampedWithTheCost() {
        ModelClient c = new PricingModelClient(new Fixed(TOKENS, false), PRICE);
        Usage u = c.complete(request()).usage();
        assertEquals(2.0, u.costUsd(), 1e-9);
        assertEquals(0, u.unpricedTurns());
        assertEquals(1000, u.inputTokens());
        List<Usage> seen = new ArrayList<>();
        c.simpleComplete(null, "s", "u", 10, seen::add);
        assertEquals(2.0, seen.get(0).costUsd(), 1e-9);
    }

    @Test
    void aProviderWithoutPricingCountsTheTurnAsUnpriced() {
        ModelClient c = new PricingModelClient(new Fixed(TOKENS, false), null);
        Usage u = c.complete(request()).usage();
        assertEquals(0, u.costUsd());
        assertEquals(1, u.unpricedTurns());
        assertEquals(0, new PricingModelClient(new Fixed(Usage.ZERO, false), null).complete(request())
                .usage().unpricedTurns()); // no tokens, nothing to price
        assertEquals(0, new PricingModelClient(new Fixed(TOKENS, false), new ModelPricing(0.0, 0.0, 0.0, 0.0, 0.0))
                .complete(request()).usage().unpricedTurns()); // an explicit 0 is free, not unpriced
    }

    @Test
    void aFallbackIsPricedWithTheProviderThatAnswered() {
        ModelClient failing = new PricingModelClient(new Fixed(TOKENS, true), PRICE);
        ModelClient answering = new PricingModelClient(new Fixed(TOKENS, false),
                new ModelPricing(0.002, 0.02, null, null, null));
        FallbackModelClient chain = new FallbackModelClient(List.of(
                new FallbackModelClient.Candidate("a", () -> failing, p -> true),
                new FallbackModelClient.Candidate("b", () -> answering, p -> true)));
        assertEquals(4.0, chain.complete(request()).usage().costUsd(), 1e-9);
        List<Usage> seen = new ArrayList<>();
        chain.simpleComplete(null, "s", "u", 10, seen::add);
        assertEquals(4.0, seen.get(0).costUsd(), 1e-9);
    }

    @Test
    void aMixedProviderChatIsPricedPerTurn() {
        ChatSessionService svc = new ChatSessionService(new InMemoryChatSessionStore(), "jllm", MAPPER);
        String id = svc.create("mixed").chatId();
        ModelClient priced = new PricingModelClient(new Fixed(TOKENS, false), PRICE);
        ModelClient unpriced = new PricingModelClient(new Fixed(TOKENS, false), null);
        svc.addUsage(id, priced.complete(request()).usage());
        svc.addUsage(id, unpriced.complete(request()).usage());
        svc.addUsage(id, priced.complete(request()).usage());
        svc.addUsage(id, unpriced.complete(request()).usage());
        ChatSessionData s = svc.get(id);
        assertEquals(4.0, s.costUsd(), 1e-9);
        assertEquals(2, s.unpricedTurns());
        assertEquals(4000, s.inputTokens());
    }
}
