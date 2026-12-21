package org.kendar.llm.harness.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ModelPricingTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void estimateUsesTheFourPricesAndInputExcludesCacheTokens() {
        ModelPricing p = new ModelPricing(3e-6, 15e-6, 3e-7, 3.75e-6, null);
        Usage u = new Usage(1000, 200, 5000, 400, 0, 0, 0, 0);
        assertEquals(1000 * 3e-6 + 200 * 15e-6 + 5000 * 3e-7 + 400 * 3.75e-6, p.estimate(u), 1e-12);
    }

    @Test
    void nullIsUnpricedAndZeroIsFree() {
        ModelPricing partial = new ModelPricing(1.0, null, null, null, null);
        assertEquals(10, partial.estimate(new Usage(10, 99, 99, 99, 0, 0, 0, 0)), 1e-12); // unset prices add nothing
        assertFalse(partial.isEmpty());
        ModelPricing free = new ModelPricing(0.0, 0.0, 0.0, 0.0, 0.0);
        assertEquals(0, free.estimate(new Usage(10, 10, 10, 10, 0, 0, 0, 0)));
        assertFalse(free.isEmpty());
        assertTrue(new ModelPricing(null, null, null, null, null).isEmpty());
        assertEquals(0, partial.estimate(null));
    }

    @Test
    void perMillionHelpersConvertOnlyForDisplay() {
        ModelPricing p = ModelPricing.fromPerMillion(3.0, 15.0, null, 3.75, null);
        assertEquals(3e-6, p.inputCostPerToken(), 1e-18);
        assertEquals(15e-6, p.outputCostPerToken(), 1e-18);
        assertNull(p.cacheReadInputTokenCost());
        assertEquals(3.0, p.inputPerMillion(), 1e-9);
        assertEquals(15.0, p.outputPerMillion(), 1e-9);
        assertNull(p.cacheReadPerMillion());
        assertEquals(3.75, p.cacheCreationPerMillion(), 1e-9);
        assertEquals(1.0, ModelPricing.fromPerMillion(1_000_000.0, null, null, null, null)
                .estimate(new Usage(1, 0, 0, 0, 0, 0, 0, 0)), 1e-12);
    }

    @Test
    void estimatedReasoningTokensArePricedAsOutput() {
        ModelPricing p = ModelPricing.fromPerMillion(0d, 2d, 0d, 0d, 10d);
        assertEquals(p.estimate(new Usage(0, 1000, 0, 0, 0, 0, 0, 0)),
                p.estimate(new Usage(0, 1000, 0, 0, 400, 400, 0, 0)), 1e-12);
    }
    
    @Test
    void reasoningTokensArePricedAsOutputUnlessTheyHaveTheirOwnPrice() {
        Usage u = new Usage(0, 1000, 0, 0, 400, 0, 0, 0); // 400 of the 1000 output tokens were reasoning
        assertEquals(1000 * 10e-6, new ModelPricing(null, 10e-6, null, null, null).estimate(u), 1e-12);
        assertEquals(600 * 10e-6 + 400 * 40e-6, new ModelPricing(null, 10e-6, null, null, 40e-6).estimate(u), 1e-12);
        assertEquals(600 * 10e-6, new ModelPricing(null, 10e-6, null, null, 0.0).estimate(u), 1e-12); // explicit 0 = free
        // reasoning priced alone, output unset
        assertEquals(400 * 40e-6, new ModelPricing(null, null, null, null, 40e-6).estimate(u), 1e-12);
        // a reasoning count above the output count (bad provider data) never makes the output negative
        assertEquals(10 * 40e-6, new ModelPricing(null, 10e-6, null, null, 40e-6)
                .estimate(new Usage(0, 10, 0, 0, 99, 0, 0, 0)), 1e-12);
        assertEquals(40.0, ModelPricing.fromPerMillion(null, null, null, null, 40.0).reasoningPerMillion(), 1e-9);
        assertFalse(ModelPricing.fromPerMillion(null, null, null, null, 40.0).isEmpty());
    }

    @Test
    void invalidPricesAreRefused() {
        assertThrows(IllegalArgumentException.class, () -> new ModelPricing(-1.0, null, null, null, null));
        assertThrows(IllegalArgumentException.class, () -> new ModelPricing(null, Double.NaN, null, null, null));
        assertThrows(IllegalArgumentException.class, () -> new ModelPricing(null, null, Double.POSITIVE_INFINITY, null, null));
        assertThrows(IllegalArgumentException.class, () -> ModelPricing.fromPerMillion(null, null, null, -0.1, null));
    }

    @Test
    void jsonUsesTheLiteLlmKeysAndRejectsUnknownOnes() throws Exception {
        ModelPricing p = new ModelPricing(3e-6, 0.0, null, 4e-6, null);
        JsonNode json = MAPPER.valueToTree(p);
        List<String> names = new ArrayList<>();
        json.fieldNames().forEachRemaining(names::add);
        assertEquals(List.of("input_cost_per_token", "output_cost_per_token", "cache_creation_input_token_cost"), names);
        assertEquals(List.of("output_cost_per_reasoning_token"), fieldsOf(new ModelPricing(null, null, null, null, 1e-6)));
        assertEquals(p, MAPPER.treeToValue(json, ModelPricing.class));
        assertEquals(new ModelPricing(null, null, null, null, null), MAPPER.readValue("{}", ModelPricing.class));
        assertThrows(Exception.class, () -> MAPPER.readValue("{\"input_cost_per_tokn\":1}", ModelPricing.class));
        assertThrows(Exception.class, () -> MAPPER.readValue("{\"input_cost_per_token\":-1}", ModelPricing.class));
    }

    private static List<String> fieldsOf(ModelPricing p) {
        List<String> names = new ArrayList<>();
        MAPPER.valueToTree(p).fieldNames().forEachRemaining(names::add);
        return names;
    }
}
