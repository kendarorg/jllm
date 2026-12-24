package org.kendar.llm.web.spring;

import org.junit.jupiter.api.Test;
import org.kendar.llm.web.commons.LiteLlmProperties;
import org.springframework.mock.env.MockEnvironment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code jllm.litellm.*}: the master key stays a reference, the default limits bind and are validated. */
class LiteLlmPropertiesBindingTest {

    @Test
    void theMasterKeyReferenceIsNotResolvedBySpring() {
        var env = new MockEnvironment()
                .withProperty("jllm.litellm.url", "http://proxy:4000")
                .withProperty("jllm.litellm.master-key", "${LITELLM_MASTER_KEY}")
                .withProperty("LITELLM_MASTER_KEY", "the-real-secret")
                .withProperty("jllm.litellm.master-key-env-allow", "LITELLM_MASTER_KEY,OTHER_MASTER_*")
                .withProperty("jllm.litellm.timeout-seconds", "7")
                .withProperty("jllm.litellm.default-limits.max-budget", "10")
                .withProperty("jllm.litellm.default-limits.budget-duration", "30d")
                .withProperty("jllm.litellm.default-limits.rpm-limit", "60");
        LiteLlmProperties p = new JllmWebAutoConfiguration().liteLlmProperties(env);
        assertTrue(p.configured());
        assertEquals("${LITELLM_MASTER_KEY}", p.masterKey());
        assertEquals(java.util.List.of("LITELLM_MASTER_KEY", "OTHER_MASTER_*"), p.masterKeyEnvAllow());
        assertEquals(7, p.timeoutSeconds());
        assertEquals(10.0, p.limits().maxBudget());
        assertEquals("30d", p.limits().budgetDuration());
        assertEquals(60, p.limits().rpmLimit());
    }

    @Test
    void nothingSetMeansNotConfigured() {
        LiteLlmProperties p = new JllmWebAutoConfiguration().liteLlmProperties(new MockEnvironment());
        assertFalse(p.configured());
        assertNull(p.defaultLimits());
        assertEquals(java.util.List.of("LITELLM_MASTER_KEY"), p.masterAllow());
        assertEquals(java.time.Duration.ofSeconds(5), p.timeout());
    }
}
