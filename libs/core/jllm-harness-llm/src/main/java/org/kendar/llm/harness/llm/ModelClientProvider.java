package org.kendar.llm.harness.llm;

import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Creates the {@link ModelClient} of a provider name; found with {@link java.util.ServiceLoader}. Providers are tried
 * by ascending {@link #order()}; the catch-all uses the highest.
 */
public interface ModelClientProvider {

    /** Lower first. */
    int order();

    /** @param name the lower-cased, trimmed provider name */
    boolean supports(String name);

    ModelClient create(LlmSettings settings, ObjectMapper mapper);
}
