package org.kendar.llm.harness.llm;

import com.fasterxml.jackson.databind.ObjectMapper;

/** The OpenAI Responses API. */
public final class OpenAiResponsesModelClientProvider implements ModelClientProvider {
    @Override
    public int order() {
        return 10;
    }

    @Override
    public boolean supports(String name) {
        return name.equals(ProviderNames.OPENAI_RESPONSES);
    }

    @Override
    public ModelClient create(LlmSettings settings, ObjectMapper mapper) {
        return new OpenAiResponsesModelClient(settings, mapper);
    }
}
