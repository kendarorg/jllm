package org.kendar.llm.harness.auth;

/**
 * Per-user override of the {@link RunLimits}; a null field uses the global value. Only an administrator writes it (the
 * user administration), never the user's own profile. The ranges are those of the global setting: a value outside them
 * is refused when the record is built.
 *
 * @param subAgentTimeoutSeconds      1..{@value #MAX_TIMEOUT_SECONDS}
 * @param subAgentBatchTimeoutSeconds 1..{@value #MAX_TIMEOUT_SECONDS}
 * @param turnExtensionEnabled        whether the user's runs may ask for more turns
 * @param maxExtensions               1..{@value #MAX_EXTENSIONS}
 * @param maxTurnsPerExtension        1..{@value #MAX_TURNS_PER_EXTENSION}
 * @param budgetUsd                   this user's cost budget per period in USD, replacing the {@code limitUsd} of the
 *                                    role's {@code cost-budget} setting (null = the role's); a positive finite number
 */
public record UserLimits(Integer subAgentTimeoutSeconds, Integer subAgentBatchTimeoutSeconds,
                         Boolean turnExtensionEnabled, Integer maxExtensions, Integer maxTurnsPerExtension,
                         Double budgetUsd) {
    /** Upper bound of the timeouts: one day. */
    public static final int MAX_TIMEOUT_SECONDS = 86_400;
    public static final int MAX_EXTENSIONS = 100;
    public static final int MAX_TURNS_PER_EXTENSION = 1_000;

    /** No override: every global value applies. */
    public static final UserLimits NONE = new UserLimits(null, null, null, null, null, null);

    public UserLimits {
        check("subAgentTimeoutSeconds", subAgentTimeoutSeconds, MAX_TIMEOUT_SECONDS);
        check("subAgentBatchTimeoutSeconds", subAgentBatchTimeoutSeconds, MAX_TIMEOUT_SECONDS);
        check("maxExtensions", maxExtensions, MAX_EXTENSIONS);
        check("maxTurnsPerExtension", maxTurnsPerExtension, MAX_TURNS_PER_EXTENSION);
        if (budgetUsd != null && (!Double.isFinite(budgetUsd) || budgetUsd <= 0)) {
            throw new IllegalArgumentException("budgetUsd must be a number greater than 0");
        }
    }

    private static void check(String name, Integer v, int max) {
        if (v != null && (v < 1 || v > max)) {
            throw new IllegalArgumentException(name + " must be a whole number from 1 to " + max);
        }
    }

    /**
     * Reads the JSON form (flat keys named like the fields of this record); a missing or null key is null.
     *
     * @throws IllegalArgumentException on a key that is not a number or boolean as expected, or out of range
     */
    public static UserLimits fromJson(com.fasterxml.jackson.databind.JsonNode n) {
        if (n == null || n.isNull() || n.isMissingNode()) return NONE;
        if (!n.isObject()) throw new IllegalArgumentException("limits must be an object");
        for (String k : (Iterable<String>) n::fieldNames) {
            if (!KEYS.contains(k)) throw new IllegalArgumentException("Unknown limit '" + k + "'");
        }
        return new UserLimits(integer(n, "subAgentTimeoutSeconds"), integer(n, "subAgentBatchTimeoutSeconds"),
                bool(n, "turnExtensionEnabled"), integer(n, "maxExtensions"), integer(n, "maxTurnsPerExtension"),
                number(n, "budgetUsd"));
    }

    private static final java.util.Set<String> KEYS = java.util.Set.of("subAgentTimeoutSeconds",
            "subAgentBatchTimeoutSeconds", "turnExtensionEnabled", "maxExtensions", "maxTurnsPerExtension", "budgetUsd");

    private static Integer integer(com.fasterxml.jackson.databind.JsonNode n, String key) {
        var v = n.get(key);
        if (v == null || v.isNull()) return null;
        if (!v.isIntegralNumber() || !v.canConvertToInt()) {
            throw new IllegalArgumentException(key + " must be a whole number");
        }
        return v.asInt();
    }

    private static Double number(com.fasterxml.jackson.databind.JsonNode n, String key) {
        var v = n.get(key);
        if (v == null || v.isNull()) return null;
        if (!v.isNumber()) throw new IllegalArgumentException(key + " must be a number");
        return v.asDouble();
    }

    private static Boolean bool(com.fasterxml.jackson.databind.JsonNode n, String key) {
        var v = n.get(key);
        if (v == null || v.isNull()) return null;
        if (!v.isBoolean()) throw new IllegalArgumentException(key + " must be true or false");
        return v.asBoolean();
    }

    /** The JSON form, only the keys that are set. */
    public com.fasterxml.jackson.databind.node.ObjectNode toJson() {
        var o = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        if (subAgentTimeoutSeconds != null) o.put("subAgentTimeoutSeconds", subAgentTimeoutSeconds);
        if (subAgentBatchTimeoutSeconds != null) o.put("subAgentBatchTimeoutSeconds", subAgentBatchTimeoutSeconds);
        if (turnExtensionEnabled != null) o.put("turnExtensionEnabled", turnExtensionEnabled);
        if (maxExtensions != null) o.put("maxExtensions", maxExtensions);
        if (maxTurnsPerExtension != null) o.put("maxTurnsPerExtension", maxTurnsPerExtension);
        if (budgetUsd != null) o.put("budgetUsd", budgetUsd);
        return o;
    }

    public boolean isEmpty() {
        return subAgentTimeoutSeconds == null && subAgentBatchTimeoutSeconds == null && turnExtensionEnabled == null
                && maxExtensions == null && maxTurnsPerExtension == null && budgetUsd == null;
    }

    /** The effective limits: this override where set, else {@code global}. */
    public RunLimits over(RunLimits global) {
        return new RunLimits(
                subAgentTimeoutSeconds != null ? java.time.Duration.ofSeconds(subAgentTimeoutSeconds)
                        : global.subAgentTimeout(),
                subAgentBatchTimeoutSeconds != null ? java.time.Duration.ofSeconds(subAgentBatchTimeoutSeconds)
                        : global.subAgentBatchTimeout(),
                turnExtensionEnabled != null ? turnExtensionEnabled : global.turnExtensionEnabled(),
                maxExtensions != null ? maxExtensions : global.maxExtensions(),
                maxTurnsPerExtension != null ? maxTurnsPerExtension : global.maxTurnsPerExtension());
    }
}
