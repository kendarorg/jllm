package org.kendar.llm.harness.llm;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.kendar.llm.harness.llm.testing.ModelClientContract;

/** The shared model client contract, for the OpenAI-compatible client. */
class OpenAiCompatModelClientContractTest extends ModelClientContract {

    @Override
    protected String path() {
        return "/v1/chat/completions";
    }

    @Override
    protected String okBody() {
        return "{\"choices\":[{\"message\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}";
    }

    @Override
    protected ModelClient newClient(String baseUrl, String key, int maxRetries) {
        return new OpenAiCompatModelClient(new LlmSettings("test", baseUrl + "/v1", key, "m1", 777, maxRetries, 10, 300,
                true, true, false, 0, false), new ObjectMapper(), 1);
    }
}
