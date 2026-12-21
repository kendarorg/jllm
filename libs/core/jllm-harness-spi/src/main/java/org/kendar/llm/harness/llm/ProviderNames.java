package org.kendar.llm.harness.llm;

/** Names and defaults shared by the model client providers and the provider settings. */
public final class ProviderNames {

    private ProviderNames() {
    }

    /** OpenAI Responses provider type; matched case-insensitively ({@code openaiGpt62}). */
    public static final String OPENAI_RESPONSES = "openaigpt62";
    public static final String OPENAI_RESPONSES_DEFAULT_MODEL = "gpt-6.2-sol";
    /** Field of a {@code thinking} block holding the raw Responses reasoning item. */
    public static final String REASONING_FIELD = "openai_reasoning";
    /** Field of a {@code thinking} block holding the Gemini thought signature of the tool call named in its {@code for}. */
    public static final String GOOGLE_SIGNATURE_FIELD = "google_thought_signature";
    /** Ollama's OpenAI-compatible endpoint; no API key. */
    public static final String OLLAMA_URL = "http://localhost:11434/v1";
    public static final String OLLAMA_DEFAULT_MODEL = "llama3.1";

    /** Offline echo provider: no key, no URL. */
    public static final String FAKE = "fake";
    public static final String FAKE_DEFAULT_MODEL = "echo";

    /** LiteLLM proxy: OpenAI-compatible, with per-user virtual keys, budgets and cost reporting. */
    public static final String LITELLM = "litellm";
    public static final String LITELLM_URL = "http://localhost:4000/v1";
    public static final String LITELLM_DEFAULT_MODEL = "gpt-4.1";

    /** {@code <PROVIDER>_API_KEY}; {@code openaiGpt62} falls back to {@code OPENAI_API_KEY}. */
    public static String envKey(String type) {
        if (type.equals(FAKE)) return null;
        String key = System.getenv(type.toUpperCase(java.util.Locale.ROOT) + "_API_KEY");
        if ((key == null || key.isBlank()) && type.equals(OPENAI_RESPONSES)) key = System.getenv("OPENAI_API_KEY");
        return key;
    }
}
