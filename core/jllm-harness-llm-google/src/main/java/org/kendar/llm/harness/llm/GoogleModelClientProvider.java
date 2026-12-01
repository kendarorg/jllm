package org.kendar.llm.harness.llm;

import com.fasterxml.jackson.databind.ObjectMapper;

/** {@code gemini}: the native Gemini API. */
public final class GoogleModelClientProvider implements ModelClientProvider {
    @Override
    public int order() {
        return 0;
    }

    @Override
    public boolean supports(String name) {
        return name.equals("gemini");
    }

    @Override
    public ModelClient create(LlmSettings settings, ObjectMapper mapper) {
        return new GoogleModelClient(settings, mapper);
    }
}
