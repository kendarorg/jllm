package org.kendar.llm.harness.llm;

import com.fasterxml.jackson.databind.ObjectMapper;

/** {@code fake}: the offline, deterministic client. */
public final class FakeModelClientProvider implements ModelClientProvider {
    public static final String NAME = "fake";

    @Override
    public int order() {
        return -10;
    }

    @Override
    public boolean supports(String name) {
        return NAME.equals(name);
    }

    @Override
    public ModelClient create(LlmSettings settings, ObjectMapper mapper) {
        return new FakeModelClient(settings.latencyMs(), mapper);
    }
}
