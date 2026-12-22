package org.kendar.llm.harness.llm;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.kendar.llm.harness.llm.testing.ModelClientContract;

/** The shared model client contract, for the OpenAI Responses client. */
class OpenAiResponsesModelClientContractTest extends ModelClientContract {

    @Override
    protected String path() {
        return "/v1/responses";
    }

    @Override
    protected String okBody() {
        return "{\"status\":\"completed\",\"output\":[{\"type\":\"message\",\"role\":\"assistant\","
                + "\"content\":[{\"type\":\"output_text\",\"text\":\"ok\"}]}]}";
    }

    @Override
    protected ModelClient newClient(String baseUrl, String key, int maxRetries) {
        return new OpenAiResponsesModelClient(new LlmSettings(ProviderNames.OPENAI_RESPONSES, baseUrl + "/v1", key,
                "gpt-6.2-sol", 777, maxRetries, 10, 300, true, true, false, 0, false), new ObjectMapper(), 1);
    }
}
