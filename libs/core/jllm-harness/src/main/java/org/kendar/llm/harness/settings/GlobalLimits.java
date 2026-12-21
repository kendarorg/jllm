package org.kendar.llm.harness.settings;

import com.fasterxml.jackson.databind.JsonNode;
import org.kendar.llm.harness.HarnessConfig;
import org.kendar.llm.harness.auth.RunLimits;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;

/**
 * The global run limits as a settings document stores them ({@code execution.subAgentTimeoutSeconds},
 * {@code execution.subAgentBatchTimeoutSeconds}, {@code loop.turnExtension}), read at each run so that a change applies
 * to the next run without a restart. A value that is not set, or not valid, is the default.
 */
public final class GlobalLimits {
    private static final Logger log = LoggerFactory.getLogger(GlobalLimits.class);

    private GlobalLimits() {
    }

    public static RunLimits of(JsonNode doc) {
        JsonNode ex = doc == null ? null : doc.path("execution");
        JsonNode te = doc == null ? null : doc.path("loop").path("turnExtension");
        HarnessConfig.TurnExtension d = HarnessConfig.TurnExtension.defaults();
        return new RunLimits(
                Duration.ofSeconds(positive(ex, "execution.subAgentTimeoutSeconds", "subAgentTimeoutSeconds",
                        RunLimits.DEFAULT_SUB_AGENT_TIMEOUT_SECONDS)),
                Duration.ofSeconds(positive(ex, "execution.subAgentBatchTimeoutSeconds", "subAgentBatchTimeoutSeconds",
                        RunLimits.DEFAULT_SUB_AGENT_BATCH_TIMEOUT_SECONDS)),
                te != null && te.path("enabled").isBoolean() ? te.get("enabled").asBoolean() : d.enabled(),
                positive(te, "loop.turnExtension.maxExtensions", "maxExtensions", d.maxExtensions()),
                positive(te, "loop.turnExtension.maxTurnsPerExtension", "maxTurnsPerExtension",
                        d.maxTurnsPerExtension()));
    }

    private static int positive(JsonNode parent, String label, String key, int dflt) {
        JsonNode v = parent == null ? null : parent.get(key);
        if (v == null || v.isNull()) return dflt;
        if (!v.isIntegralNumber() || !v.canConvertToInt() || v.asInt() <= 0) {
            log.warn("{} must be a positive whole number, got {}: the default {} applies", label, v, dflt);
            return dflt;
        }
        return v.asInt();
    }
}
