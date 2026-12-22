package org.kendar.llm.harness.llm;

import com.fasterxml.jackson.databind.ObjectMapper;

/** Catch-all: any other name is an OpenAI-compatible endpoint. Tried last. */
public final class OpenAiCompatModelClientProvider implements ModelClientProvider {
    @Override
    public int order() {
        return Integer.MAX_VALUE;
    }

    @Override
    public boolean supports(String name) {
        return true;
    }

    @Override
    public ModelClient create(LlmSettings settings, ObjectMapper mapper) {
        return new OpenAiCompatModelClient(settings, mapper);
    }
}
