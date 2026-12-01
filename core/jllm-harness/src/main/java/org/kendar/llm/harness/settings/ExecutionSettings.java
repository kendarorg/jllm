package org.kendar.llm.harness.settings;

import org.kendar.llm.harness.HarnessConfig;

/**
 * @param maxParallel maximum model calls in flight, and chat runs / sub-agents running at once. Default {@code 1}:
 *                    one model call at a time, depth-first (made for a local LLM). {@code -1} = unlimited;
 *                    {@code 0} is treated as {@code 1}
 * @param useContextStack sub-agents continue the parent's request prefix (see
 *                    {@link HarnessConfig#withUseContextStack}); default {@code true}
 * @param subAgentTimeoutSeconds longest one sub-agent may run, in seconds, counted from its start; must be positive,
 *                    default {@value #DEFAULT_SUB_AGENT_TIMEOUT_SECONDS}
 * @param subAgentBatchTimeoutSeconds longest one whole {@code task} call (all its sub-agents) may take, in seconds;
 *                    must be positive, default {@value #DEFAULT_SUB_AGENT_BATCH_TIMEOUT_SECONDS}
 */
public record ExecutionSettings(Integer maxParallel, Boolean useContextStack, Integer subAgentTimeoutSeconds,
                                Integer subAgentBatchTimeoutSeconds) {
    public static final int DEFAULT_SUB_AGENT_TIMEOUT_SECONDS =
            org.kendar.llm.harness.auth.RunLimits.DEFAULT_SUB_AGENT_TIMEOUT_SECONDS;
    public static final int DEFAULT_SUB_AGENT_BATCH_TIMEOUT_SECONDS =
            org.kendar.llm.harness.auth.RunLimits.DEFAULT_SUB_AGENT_BATCH_TIMEOUT_SECONDS;
}
