package org.kendar.llm.harness.spring;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.nio.file.Path;

/**
 * {@code jllm.harness.*}: the settings of the agent harness bean.
 *
 * @param enabled      {@code false} switches the auto-configuration off (default true)
 * @param provider     anthropic | openai | openaiGpt62 | gemini | grok | qwen | llamacpp | ollama
 * @param apiKey       API key; blank falls back to the {@code <PROVIDER>_API_KEY} environment variable. Prefer the
 *                     environment variable or a secret store: a value in a properties file is easy to commit. The key
 *                     is never shown by {@link #toString()}
 * @param baseUrl      endpoint override; blank = the provider default
 * @param model        model override; blank = the provider default
 * @param maxTokens    output limit of one model response
 * @param maxTurns     model calls per user turn; 0 = the harness default
 * @param systemPrompt text appended to the built-in system prompt
 * @param settingsFile harness settings JSON (MCP servers, REST APIs, permissions); none = defaults. Secrets use
 *                     {@code ${ENV_VAR}} references inside the file
 * @param standardTools register the built-in tools (files, shell, ...); {@code false} leaves only the
 *                     {@code HarnessTool} beans
 * @param unattended   no human answers approval prompts: a call that would ask is denied instead of waiting. Default
 *                     false
 * @param pricing      USD per million tokens, for the cost estimate; all 0 = unpriced
 */
@ConfigurationProperties("jllm.harness")
public record HarnessProperties(@DefaultValue("true") boolean enabled,
                                @DefaultValue("anthropic") String provider,
                                String apiKey, String baseUrl, String model,
                                @DefaultValue("8192") int maxTokens,
                                @DefaultValue("0") int maxTurns,
                                String systemPrompt, Path settingsFile,
                                @DefaultValue("true") boolean standardTools,
                                @DefaultValue("false") boolean unattended,
                                @DefaultValue Pricing pricing) {

    /** USD per million tokens. */
    public record Pricing(@DefaultValue("0") double input, @DefaultValue("0") double output,
                          @DefaultValue("0") double cacheRead, @DefaultValue("0") double cacheWrite) {
    }

    public HarnessProperties {
        if (maxTokens <= 0) throw new IllegalArgumentException("jllm.harness.max-tokens must be positive");
        if (maxTurns < 0) throw new IllegalArgumentException("jllm.harness.max-turns must not be negative");
        if (pricing == null) pricing = new Pricing(0, 0, 0, 0);
    }

    /** Never shows the API key. */
    @Override
    public String toString() {
        return "HarnessProperties[enabled=" + enabled + ", provider=" + provider + ", apiKey="
                + (apiKey == null || apiKey.isBlank() ? "<none>" : "<redacted>") + ", baseUrl=" + baseUrl
                + ", model=" + model + ", maxTokens=" + maxTokens + ", maxTurns=" + maxTurns
                + ", settingsFile=" + settingsFile + ", standardTools=" + standardTools
                + ", unattended=" + unattended + ", pricing=" + pricing + "]";
    }
}
