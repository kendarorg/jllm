package org.kendar.llm.harness.llm;

import com.fasterxml.jackson.databind.ObjectMapper;

/** {@code litellm}: an OpenAI-compatible client of a LiteLLM proxy. */
public final class LiteLlmModelClientProvider implements ModelClientProvider {
    public static final String NAME = ProviderNames.LITELLM;

    @Override
    public int order() {
        return 0;
    }

    @Override
    public boolean supports(String name) {
        return NAME.equals(name);
    }

    @Override
    public ModelClient create(LlmSettings settings, ObjectMapper mapper) {
        return new LiteLlmModelClient(settings, mapper);
    }
}
