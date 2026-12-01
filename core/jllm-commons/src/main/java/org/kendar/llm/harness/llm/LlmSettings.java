package org.kendar.llm.harness.llm;

/**
 * Connection settings of an OpenAI-compatible provider.
 *
 * @param baseUrl                including the version prefix, e.g. https://api.openai.com/v1
 * @param requireApiKey          fail fast when the key is blank (false for local servers)
 * @param useMaxCompletionTokens send max_completion_tokens instead of max_tokens (OpenAI proper)
 * @param grounding              Gemini only: the native client always adds Google Search grounding (the
 *                               {@code googleSearch} tool) to its requests; off by default
 */
public record LlmSettings(String name, String baseUrl, String apiKey, String model, int maxTokens,
                          int maxRetries, int timeoutSeconds, boolean requireApiKey,
                          boolean useMaxCompletionTokens, boolean grounding) {

    /** Never shows the API key. */
    @Override
    public String toString() {
        return "LlmSettings[name=" + name + ", baseUrl=" + baseUrl + ", apiKey=" + (apiKey == null || apiKey.isBlank() ? "<none>" : "<redacted>")
                + ", model=" + model + ", maxTokens=" + maxTokens + ", maxRetries=" + maxRetries
                + ", timeoutSeconds=" + timeoutSeconds + "]";
    }
}
