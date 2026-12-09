package org.kendar.llm.web.commons;

import org.junit.jupiter.api.Test;
import org.kendar.llm.harness.llm.LiteLlmLimits;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LiteLlmPropertiesTest {

    private static final List<String> ALLOW = List.of("*_API_KEY", "JLLM_PROVIDER_*");

    @Test
    void configuredNeedsAnUrlAndAMasterKey() {
        assertFalse(LiteLlmProperties.NONE.configured());
        assertFalse(new LiteLlmProperties("http://x:4000", null, null, null, null).configured());
        assertTrue(new LiteLlmProperties("http://x:4000", "${A_API_KEY}", null, null, null).configured());
        assertEquals(LiteLlmLimits.NONE, LiteLlmProperties.NONE.limits());
    }

    private static LiteLlmProperties of(String key, List<String> masterAllow) {
        return new LiteLlmProperties("http://x", key, masterAllow, null, null);
    }

    @Test
    void theMasterKeyIsAnAllowedEnvironmentReferenceOnly() {
        var ok = of("${LITELLM_MASTER_KEY}", null);
        assertEquals("secret-value", ok.resolveMasterKey(ALLOW, n -> "LITELLM_MASTER_KEY".equals(n) ? "secret-value" : null));

        var literal = of("sk-literal-master", null);
        var e = assertThrows(IllegalStateException.class, () -> literal.resolveMasterKey(ALLOW, n -> "x"));
        assertFalse(e.getMessage().contains("sk-literal-master"), "the message never holds the key");

        var denied = of("${HOME}", null);
        assertTrue(assertThrows(IllegalStateException.class, () -> denied.resolveMasterKey(ALLOW, n -> "v"))
                .getMessage().contains("jllm.litellm.master-key-env-allow"));
        // the provider allowlist does not widen the master key allowlist
        var providerName = of("${JLLM_PROVIDER_X}", null);
        assertThrows(IllegalStateException.class, () -> providerName.resolveMasterKey(List.of(), n -> "v"));

        var unset = of("${LITELLM_MASTER_KEY}", null);
        assertThrows(IllegalStateException.class, () -> unset.resolveMasterKey(ALLOW, n -> null));
        var env = of("env:LITELLM_MASTER_KEY", null);
        assertThrows(IllegalStateException.class, () -> env.resolveMasterKey(ALLOW, n -> "v"));
    }

    @Test
    void theMasterKeyVariableMayNotBeOneAProviderCanReference() {
        var p = of("${JLLM_PROVIDER_LITELLM}", List.of("JLLM_PROVIDER_LITELLM"));
        var e = assertThrows(IllegalStateException.class, () -> p.resolveMasterKey(ALLOW, n -> "v"));
        assertTrue(e.getMessage().contains("jllm.admin.provider-env-allow"));
        assertEquals("v", p.resolveMasterKey(List.of("*_API_KEY"), n -> "v"));
    }

    @Test
    void theDefaultProviderAllowlistNeverMatchesTheDefaultMasterKeyVariable() {
        for (String name : LiteLlmProperties.DEFAULT_MASTER_KEY_ENV_ALLOW) {
            assertFalse(org.kendar.llm.harness.util.Wildcard.matchesAny(
                    org.kendar.llm.harness.settings.EnvReferences.DEFAULT_ALLOW, name), name);
        }
        assertEquals("secret", of("${LITELLM_MASTER_KEY}", null).resolveMasterKey(
                org.kendar.llm.harness.settings.EnvReferences.DEFAULT_ALLOW, n -> "secret"));
    }

    @Test
    void timeoutDefaultsToFiveSeconds() {
        assertEquals(java.time.Duration.ofSeconds(5), LiteLlmProperties.NONE.timeout());
        assertEquals(java.time.Duration.ofSeconds(9), new LiteLlmProperties("u", "k", null, 9, null).timeout());
    }
}
