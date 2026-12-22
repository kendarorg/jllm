package org.kendar.llm.cli;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.kendar.llm.harness.AgentHarness;
import org.kendar.llm.harness.AgentHarnessBuilder;
import org.kendar.llm.harness.llm.ModelClient;
import org.kendar.llm.harness.llm.ModelRequest;
import org.kendar.llm.harness.llm.ModelResponse;
import org.kendar.llm.harness.llm.ProviderSettings;
import org.kendar.llm.harness.session.InMemoryChatSessionStore;
import org.kendar.llm.harness.settings.HarnessSettings;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** {@code /providers}: configured and built-in providers, default, order and key state, never a secret. */
class ProvidersCommandTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static AgentHarness harness(ProviderSettings... providers) {
        return new AgentHarnessBuilder().modelClient(new ModelClient() {
                    @Override
                    public ModelResponse complete(ModelRequest request) {
                        throw new UnsupportedOperationException();
                    }

                    @Override
                    public String simpleComplete(String chatId, String system, String user, int maxTokens) {
                        return "";
                    }
                }).sessionStore(new InMemoryChatSessionStore()).objectMapper(MAPPER).withoutStandardTools()
                .settings(HarnessSettings.builder().providers(List.of(providers)).build()).build();
    }

    private static ProviderSettings provider(String name, String key, Integer order, String userAuth) {
        return new ProviderSettings(name, "openai", "http://127.0.0.1:9/v1", key, "m1", null, null, null, null, null, null,
                null, null, null, order, null, null, userAuth, null, null, null, null, null, null, null, null, null);
    }

    @Test
    void listsConfiguredAndBuiltInProvidersWithOrderAndKeyStateButNoSecret() {
        var h = harness(provider("work", "sk-very-secret-value", 2, null), provider("mine", null, null, "token"));
        String text = new ProvidersCommand(h, "work").run("chat");

        assertTrue(text.contains("default: work"), text);
        assertTrue(text.contains("work [configured] openai, model m1, http://127.0.0.1:9/v1, order 2, key set"), text);
        assertTrue(text.contains("mine [configured]"), text);
        assertTrue(text.contains("per user (token), not connected"), text);
        for (String builtIn : ProvidersCommand.BUILT_INS) assertTrue(text.contains(builtIn + " [built-in]"), builtIn);
        assertFalse(text.contains("sk-very-secret-value"), "a key is never shown");
    }

    @Test
    void onlyTheExactCommandMatches() {
        assertTrue(ProvidersCommand.is(" /providers "));
        assertFalse(ProvidersCommand.is("/providers x"));
        assertFalse(ProvidersCommand.is("/provider"));
    }

    @Test
    void withoutADefaultTheBuiltInDefaultIsSaid() {
        assertTrue(new ProvidersCommand(harness(), null).run("chat").contains("default: none set"));
    }
}
