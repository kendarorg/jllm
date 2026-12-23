package org.kendar.llm.harness.llm;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.kendar.llm.harness.llm.testing.ModelClientContract;

/** The shared model client contract, for the native Gemini client. */
class GoogleModelClientContractTest extends ModelClientContract {

    @Override
    protected String path() {
        return "/v1beta/models/";
    }

    @Override
    protected String okBody() {
        return "{\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[{\"text\":\"ok\"}]},"
                + "\"finishReason\":\"STOP\"}],\"usageMetadata\":{}}";
    }

    @Override
    protected ModelClient newClient(String baseUrl, String key, int maxRetries) {
        return new GoogleModelClient(new LlmSettings("gemini", baseUrl + "/v1beta", key, "gemini-test", 2048,
                maxRetries, 10, 300, true, false, false, 0, false), new ObjectMapper(), 1);
    }
}
