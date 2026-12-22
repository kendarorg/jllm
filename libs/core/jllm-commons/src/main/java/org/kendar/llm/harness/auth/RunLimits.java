package org.kendar.llm.harness.auth;

import org.kendar.llm.harness.HarnessConfig;

import java.time.Duration;

/**
 * The limits one run works under: the global values, with the user's {@link UserLimits} laid over them (see
 * {@link UserLimits#over}). Resolved per run, so a change of the global setting applies to the next run.
 *
 * @param subAgentTimeout      longest one sub-agent may run, from its start
 * @param subAgentBatchTimeout longest one whole {@code task} call may take
 * @param turnExtensionEnabled        whether the model may ask for more turns ({@code request_more_turns})
 * @param maxExtensions               most extensions one run may get
 * @param maxTurnsPerExtension        most turns one extension may add
 */
public record RunLimits(Duration subAgentTimeout, Duration subAgentBatchTimeout, boolean turnExtensionEnabled,
                        int maxExtensions, int maxTurnsPerExtension) {
    public static final int DEFAULT_SUB_AGENT_TIMEOUT_SECONDS = 900;
    public static final int DEFAULT_SUB_AGENT_BATCH_TIMEOUT_SECONDS = 1800;

    public RunLimits {
        if (subAgentTimeout == null || subAgentTimeout.isZero() || subAgentTimeout.isNegative()) throw new IllegalArgumentException("sub-agent timeout must be positive");
        if (subAgentBatchTimeout == null || subAgentBatchTimeout.isZero() || subAgentBatchTimeout.isNegative()) {
            throw new IllegalArgumentException("sub-agent batch timeout must be positive");
        }
        if (maxExtensions <= 0) throw new IllegalArgumentException("turnExtension.maxExtensions must be positive");
        if (maxTurnsPerExtension <= 0) {
            throw new IllegalArgumentException("turnExtension.maxTurnsPerExtension must be positive");
        }
    }

    /** The built-in defaults. */
    public static RunLimits defaults() {
        return of(Duration.ofSeconds(DEFAULT_SUB_AGENT_TIMEOUT_SECONDS),
                Duration.ofSeconds(DEFAULT_SUB_AGENT_BATCH_TIMEOUT_SECONDS), HarnessConfig.TurnExtension.defaults());
    }

    public static RunLimits of(Duration subAgent, Duration batch, HarnessConfig.TurnExtension ext) {
        return new RunLimits(subAgent, batch, ext.enabled(), ext.maxExtensions(), ext.maxTurnsPerExtension());
    }
}
