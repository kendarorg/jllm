package org.kendar.llm.harness.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class LiteLlmLimitsTest {
    private static final ObjectMapper M = new ObjectMapper();

    private static JsonNode json(String s) throws Exception {
        return M.readTree(s);
    }

    @Test
    void validLimitsRoundTrip() throws Exception {
        LiteLlmLimits l = LiteLlmLimits.parse(json(
                "{\"max_budget\":12.5,\"budget_duration\":\"30d\",\"rpm_limit\":60,\"tpm_limit\":100000,"
                        + "\"models\":[\"gpt-4.1\",\"small\"],\"team_id\":\"t1\"}"));
        assertEquals(12.5, l.maxBudget());
        assertEquals("30d", l.budgetDuration());
        assertEquals(60, l.rpmLimit());
        assertEquals(100000, l.tpmLimit());
        assertEquals(List.of("gpt-4.1", "small"), l.models());
        assertEquals("t1", l.teamId());
    }

    @Test
    void roleWithoutEntryUsesTheDefaults() {
        LiteLlmLimits d = new LiteLlmLimits(5.0, "7d", null, null, null, null);
        assertSame(d, LiteLlmLimits.of(Map.of(), d));
        assertSame(d, LiteLlmLimits.of(null, d));
    }

    @Test
    void roleEntryReplacesTheDefaults() throws Exception {
        LiteLlmLimits d = new LiteLlmLimits(5.0, "7d", null, null, null, null);
        LiteLlmLimits l = LiteLlmLimits.of(Map.of("litellm", json("{\"rpm_limit\":3}")), d);
        assertEquals(3, l.rpmLimit());
        assertNull(l.maxBudget());
    }

    @Test
    void invalidValuesAreRejected() {
        for (String bad : new String[]{
                "[]", "{\"nope\":1}", "{\"max_budget\":-1}", "{\"max_budget\":\"5\"}",
                "{\"max_budget\":5,\"budget_duration\":\"monthly\"}", "{\"max_budget\":5,\"budget_duration\":\"0d\"}",
                "{\"budget_duration\":\"30d\"}", "{\"rpm_limit\":0}", "{\"rpm_limit\":1.5}", "{\"tpm_limit\":-3}",
                "{\"models\":\"x\"}", "{\"models\":[\"\"]}", "{\"models\":[1]}", "{\"team_id\":\"\"}", "{\"team_id\":5}"}) {
            assertThrows(IllegalArgumentException.class, () -> LiteLlmLimits.parse(json(bad)), bad);
        }
    }
}
