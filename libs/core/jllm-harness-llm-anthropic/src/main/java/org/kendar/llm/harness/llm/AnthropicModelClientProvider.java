package org.kendar.llm.harness.llm;

import com.fasterxml.jackson.databind.ObjectMapper;

/** {@code anthropic}. */
public final class AnthropicModelClientProvider implements ModelClientProvider {
    @Override
    public int order() {
        return 0;
    }

    @Override
    public boolean supports(String name) {
        return name.equals("anthropic");
    }

    @Override
    public ModelClient create(LlmSettings settings, ObjectMapper mapper) {
        AnthropicSettings d = AnthropicSettings.defaults(settings.apiKey());
        return new AnthropicModelClient(new AnthropicSettings(settings.apiKey(), settings.baseUrl(),
                settings.model(), settings.maxTokens(), settings.maxRetries(), d.cacheTtl(), d.thinkingBudget(),
                settings.timeoutSeconds(), settings.streamIdleSeconds(), d.citations()), mapper);
    }
}
