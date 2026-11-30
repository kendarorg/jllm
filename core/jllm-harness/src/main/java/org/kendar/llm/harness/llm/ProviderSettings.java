package org.kendar.llm.harness.llm;

import org.kendar.llm.harness.settings.OAuthSettings;

import java.util.Locale;
import java.util.Map;

/**
 * A named model provider from the settings {@code providers} list. A superset of {@link LlmSettings}; unset fields
 * take the defaults of the {@code type}.
 *
 * @param name           descriptive name used by {@code --provider}, {@code /model} and agent settings
 * @param type           {@code anthropic}, or {@code openaiGpt62} (OpenAI Responses API), or an
 *                       OpenAI-compatible kind ({@code openai}, {@code qwen},
 *                       {@code llamacpp}, {@code ollama}); default: the name
 * @param contextTokens  context window of the model; used by the fit check when switching models
 * @param smallModel     the model is small: the system prompt gets the stricter small-model rules
 * @param temperature    sampling temperature (0 to 2; above 1 is ignored for Anthropic); null = not sent
 * @param thinking       default reasoning effort (minimal | low | medium | high); null = the client's own default
 * @param order          fallback order: when a provider fails, the providers with a higher order are tried in
 *                       ascending order; null = never used as a fallback
 * @param stream         stream the responses of the agent loop (default true); false for servers whose streaming
 *                       misbehaves. Helper calls ({@code simpleComplete}) never stream
 * @param userAuth       {@code token}: every user brings their own API key; {@code oauth}: every user logs in; null:
 *                       the global key only
 * @param oauth          the OAuth settings; required for {@code userAuth: oauth}, rejected otherwise; per-user is the
 *                       default and {@code perUser: false} is refused. The flow {@code client_credentials} gives a
 *                       shared service token ({@code clientSecret} only as {@code ${ENV}}); an admin login stored as
 *                       the shared credential is the other shared source
 * @param allowGlobalFallback a user without their own credential may use the shared credential: for
 *                       {@code userAuth: oauth} the shared OAuth login or service token only (never the global key);
 *                       for {@code userAuth: token} the global key, which it needs; default false
 * @param headers        extra static request headers
 * @param fast           the provider serves the fast helper calls (titles, summaries, classifiers)
 */
public record ProviderSettings(String name, String type, String baseUrl, String apiKey, String model,
                               Integer maxTokens, Integer maxRetries, Integer timeoutSeconds,
                               Boolean requireApiKey, Boolean useMaxCompletionTokens, Integer contextTokens,
                               Boolean smallModel, Double temperature, Integer order, ThinkingLevel thinking,
                               Boolean stream, String userAuth, OAuthSettings oauth, Boolean allowGlobalFallback,
                               Map<String, String> headers, Boolean fast) {

    public static final String USER_AUTH_TOKEN = "token";
    public static final String USER_AUTH_OAUTH = "oauth";

    /** False only when {@code stream} is set to false. */
    public boolean streams() {
        return !Boolean.FALSE.equals(stream);
    }

    public ProviderSettings {
        if (temperature != null && (temperature < 0 || temperature > 2)) {
            throw new IllegalArgumentException("Provider '" + name + "': temperature must be between 0 and 2");
        }
        if (userAuth != null) {
            userAuth = userAuth.isBlank() ? null : userAuth.strip().toLowerCase(Locale.ROOT);
        }
        if (userAuth != null && !userAuth.equals(USER_AUTH_TOKEN) && !userAuth.equals(USER_AUTH_OAUTH)) {
            throw new IllegalArgumentException("Provider '" + name + "': unknown userAuth '" + userAuth
                    + "' (token or oauth)");
        }
        if (USER_AUTH_OAUTH.equals(userAuth) && oauth == null) {
            throw new IllegalArgumentException("Provider '" + name + "': userAuth oauth needs an oauth block");
        }
        if (!USER_AUTH_OAUTH.equals(userAuth) && oauth != null) {
            throw new IllegalArgumentException("Provider '" + name + "': oauth is only allowed with userAuth oauth");
        }
        if (oauth != null) {
            oauth.validate("Provider '" + name + "'");
            if (Boolean.FALSE.equals(oauth.perUser())) {
                throw new IllegalArgumentException("Provider '" + name + "': oauth.perUser cannot be false for providers");
            }
            if ((oauth.tokenUrl() == null || oauth.tokenUrl().isBlank())
                    && (oauth.issuer() == null || oauth.issuer().isBlank())) {
                throw new IllegalArgumentException("Provider '" + name + "': oauth needs a tokenUrl or an issuer");
            }
        }
        if (Boolean.TRUE.equals(allowGlobalFallback) && USER_AUTH_TOKEN.equals(userAuth)
                && !hasGlobalKey(name, type, apiKey)) {
            throw new IllegalArgumentException("Provider '" + name
                    + "': allowGlobalFallback needs a global key (apiKey or the environment key of the type)");
        }
        headers = headers == null ? Map.of() : Map.copyOf(headers);
    }

    private static boolean hasGlobalKey(String name, String type, String apiKey) {
        if (apiKey != null && !apiKey.isBlank()) return true;
        String t = type != null && !type.isBlank() ? type : name;
        if (t == null) return false;
        String env = ModelClientFactory.envKey(t.trim().toLowerCase(Locale.ROOT));
        return env != null && !env.isBlank();
    }

    /** The token store and credential source name of this provider: {@code provider:<name>}. */
    public String source() {
        return "provider:" + name;
    }

    /** Each user brings their own credential (token or OAuth login). */
    public boolean perUser() {
        return userAuth != null;
    }

    /** True when {@code fast} is set. */
    public boolean isFast() {
        return Boolean.TRUE.equals(fast);
    }

    /**
     * This provider for one session with other connection fields: a null or blank argument keeps the field. The
     * session entry never keeps {@code userAuth}, {@code oauth}, {@code allowGlobalFallback} nor {@code fast}, so a
     * user's credential is never sent to an overridden URL, and has no fallback {@code order}.
     */
    public ProviderSettings overridden(String newApiKey, String newBaseUrl, String newModel, int defaultMaxTokens) {
        return new ProviderSettings(name, type, blank(newBaseUrl) ? baseUrl : newBaseUrl,
                blank(newApiKey) ? apiKey : newApiKey, blank(newModel) ? model : newModel,
                maxTokens != null ? maxTokens : defaultMaxTokens, maxRetries, timeoutSeconds, requireApiKey,
                useMaxCompletionTokens, contextTokens, smallModel, temperature, null, thinking, stream, null, null,
                null, headers, null);
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    /** The effective type: {@code type}, or the name when no type is given. */
    public String effectiveType() {
        String t = type != null && !type.isBlank() ? type : name;
        return t == null ? "" : t.trim().toLowerCase(Locale.ROOT);
    }

    /** Connection settings for {@link ModelClients#from}; the client is picked by the type. */
    public LlmSettings toLlmSettings() {
        String t = effectiveType();
        boolean local = t.equals("ollama") || t.equals("llamacpp");
        String defUrl = switch (t) {
            case "anthropic" -> "https://api.anthropic.com";
            case "gemini" -> "https://generativelanguage.googleapis.com/v1beta/openai";
            case "grok" -> "https://api.x.ai/v1";
            case "qwen" -> "https://dashscope-intl.aliyuncs.com/compatible-mode/v1";
            case "ollama" -> ModelClients.OLLAMA_URL;
            case "llamacpp" -> "http://localhost:8080/v1";
            default -> "https://api.openai.com/v1";
        };
        String defModel = switch (t) {
            case "anthropic" -> AnthropicSettings.defaults(null).model();
            case "gemini" -> "gemini-2.5-pro";
            case "grok" -> "grok-4";
            case "qwen" -> "qwen3-coder-plus";
            case "ollama" -> ModelClients.OLLAMA_DEFAULT_MODEL;
            case "llamacpp" -> "local";
            case OpenAiResponsesModelClient.PROVIDER -> OpenAiResponsesModelClient.DEFAULT_MODEL;
            default -> "gpt-4.1";
        };
        String key = apiKey != null && !apiKey.isBlank() ? apiKey : ModelClientFactory.envKey(t);
        return new LlmSettings(t, baseUrl != null ? baseUrl : defUrl, key == null ? "" : key,
                model != null ? model : defModel, maxTokens != null ? maxTokens : 8192,
                maxRetries != null ? maxRetries : local ? 2 : 5, timeoutSeconds != null ? timeoutSeconds : local ? 1800 : 600,
                requireApiKey != null ? requireApiKey : !local,
                useMaxCompletionTokens != null ? useMaxCompletionTokens
                        : t.equals("openai") || t.equals(OpenAiResponsesModelClient.PROVIDER));
    }
}
