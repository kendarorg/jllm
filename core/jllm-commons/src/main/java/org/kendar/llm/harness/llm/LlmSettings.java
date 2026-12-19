package org.kendar.llm.harness.llm;

/**
 * Connection settings of an OpenAI-compatible provider.
 *
 * @param baseUrl                including the version prefix, e.g. https://api.openai.com/v1
 * @param streamIdleSeconds      a streamed response that sends no data for this many seconds is aborted (and retried)
 * @param requireApiKey          fail fast when the key is blank (false for local servers)
 * @param useMaxCompletionTokens send max_completion_tokens instead of max_tokens (OpenAI proper)
 * @param grounding              Gemini only: the native client always adds Google Search grounding (the
 *                               {@code googleSearch} tool) to its requests; off by default
 * @param latencyMs              {@code fake} only: delay in milliseconds before each reply and between stream chunks; 0 = none
 * @param cacheControl           {@code litellm} only: add an Anthropic {@code cache_control} breakpoint to the
 *                               system message and the trailing message of every request, for a LiteLLM proxy
 *                               routed to an Anthropic/Bedrock Claude model; off by default (LiteLLM never adds
 *                               this itself unless its own proxy config does)
 */
public record LlmSettings(String name, String baseUrl, String apiKey, String model, int maxTokens,
                          int maxRetries, int timeoutSeconds, int streamIdleSeconds, boolean requireApiKey,
                          boolean useMaxCompletionTokens, boolean grounding, int latencyMs, boolean cacheControl) {

    /** Never shows the API key. */
    @Override
    public String toString() {
        return "LlmSettings[name=" + name + ", baseUrl=" + baseUrl + ", apiKey=" + (apiKey == null || apiKey.isBlank() ? "<none>" : "<redacted>")
                + ", model=" + model + ", maxTokens=" + maxTokens + ", maxRetries=" + maxRetries
                + ", timeoutSeconds=" + timeoutSeconds + ", streamIdleSeconds=" + streamIdleSeconds + "]";
    }
}
