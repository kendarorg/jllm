package org.kendar.llm.web.commons;

import org.kendar.llm.harness.llm.LiteLlmLimits;
import org.kendar.llm.harness.util.Wildcard;

import java.time.Duration;
import java.util.List;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@code jllm.litellm.*}: the LiteLLM proxy that makes the model keys of the users. Not configured when {@code url} or
 * {@code masterKey} is blank.
 *
 * @param url           the proxy root ({@code http://host:4000}), not its {@code /v1}
 * @param masterKey     the master key as an {@code ${ENV_VAR}} reference (never the key itself); the variable must be
 *                      allowed by {@code masterKeyEnvAllow} and must not be one a provider may reference
 *                      ({@code jllm.admin.provider-env-allow})
 * @param masterKeyEnvAllow the names (wildcards) the master key reference may use ({@code jllm.litellm.master-key-env-allow});
 *                      null or empty: {@link #DEFAULT_MASTER_KEY_ENV_ALLOW}
 * @param timeoutSeconds timeout of a management call to the proxy ({@code jllm.litellm.timeout-seconds}); null: the default
 * @param defaultLimits the model limits of a role without a {@code litellm} setting; null: none
 */
public record LiteLlmProperties(String url, String masterKey, List<String> masterKeyEnvAllow, Integer timeoutSeconds,
                                LiteLlmLimits defaultLimits) {

    /** The only variable the master key may reference unless configured otherwise. */
    public static final List<String> DEFAULT_MASTER_KEY_ENV_ALLOW = List.of("LITELLM_MASTER_KEY");
    /** Default timeout of a management call, seconds. */
    public static final int DEFAULT_TIMEOUT_SECONDS = 5;

    private static final Pattern ENV_ONLY = Pattern.compile("\\$\\{([A-Za-z_][A-Za-z0-9_]*)}");

    public static final LiteLlmProperties NONE = new LiteLlmProperties(null, null, null, null, null);

    /** Whether the proxy is set up: both an address and a master key reference. */
    public boolean configured() {
        return url != null && !url.isBlank() && masterKey != null && !masterKey.isBlank();
    }

    /** The names the master key reference may use. */
    public List<String> masterAllow() {
        return masterKeyEnvAllow == null || masterKeyEnvAllow.isEmpty() ? DEFAULT_MASTER_KEY_ENV_ALLOW : masterKeyEnvAllow;
    }

    /** The timeout of a management call. */
    public Duration timeout() {
        return Duration.ofSeconds(timeoutSeconds == null || timeoutSeconds < 1 ? DEFAULT_TIMEOUT_SECONDS : timeoutSeconds);
    }

    /**
     * The master key: the value of the environment variable the reference names.
     *
     * @param providerEnvAllow the names a provider setting may reference ({@code jllm.admin.provider-env-allow}); the
     *                         master key variable must not match them, so no provider can use the master key
     * @throws IllegalStateException when the value is a literal key, the name is not allowed, a provider could
     *                               reference it too, or the variable is unset; the message never holds the key
     */
    public String resolveMasterKey(List<String> providerEnvAllow, Function<String, String> env) {
        Matcher m = ENV_ONLY.matcher(masterKey == null ? "" : masterKey.strip());
        if (!m.matches()) {
            throw new IllegalStateException("jllm.litellm.master-key must be an ${ENV_VAR} reference: a key is never "
                    + "written in the configuration");
        }
        String name = m.group(1);
        if (!Wildcard.matchesAny(masterAllow(), name)) {
            throw new IllegalStateException("jllm.litellm.master-key: the environment variable " + name
                    + " may not be referenced: only the names allowed by jllm.litellm.master-key-env-allow");
        }
        if (Wildcard.matchesAny(providerEnvAllow, name)) {
            throw new IllegalStateException("jllm.litellm.master-key: the environment variable " + name
                    + " is also allowed by jllm.admin.provider-env-allow, so a provider could use the master key: "
                    + "name another variable or narrow that allowlist");
        }
        String v = env.apply(name);
        if (v == null || v.isBlank()) {
            throw new IllegalStateException("jllm.litellm.master-key: the environment variable " + name + " is not set");
        }
        return v;
    }

    /** The default limits, or no limits. */
    public LiteLlmLimits limits() {
        return defaultLimits == null ? LiteLlmLimits.NONE : defaultLimits;
    }
}
