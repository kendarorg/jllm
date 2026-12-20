package org.kendar.llm.harness.llm;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.kendar.llm.harness.llm.testing.ModelClientContract;

/** The shared model client contract, for the Anthropic Messages client. */
class AnthropicModelClientContractTest extends ModelClientContract {

    @Override
    protected String path() {
        return "/v1/messages";
    }

    @Override
    protected String okBody() {
        return "{\"content\":[{\"type\":\"text\",\"text\":\"ok\"}],\"stop_reason\":\"end_turn\",\"usage\":{}}";
    }

    @Override
    protected ModelClient newClient(String baseUrl, String key, int maxRetries) {
        return new AnthropicModelClient(new AnthropicSettings(key, baseUrl, "claude-test", 2048, maxRetries, "1h", 0,
                10, 300, false), new ObjectMapper(), 1);
    }
}
