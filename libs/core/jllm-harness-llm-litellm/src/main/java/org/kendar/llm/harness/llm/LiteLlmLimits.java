package org.kendar.llm.harness.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The model limits LiteLLM enforces for the virtual key of a user, chosen by role: the {@code litellm} entry of the
 * role settings. Not the run limits of a user. A null field is no limit.
 *
 * @param maxBudget      spend budget in USD, {@code >= 0}
 * @param budgetDuration budget reset period: a number and {@code s}, {@code m}, {@code h}, {@code d} or {@code mo}
 *                       ({@code 30d}); null: the budget never resets
 * @param rpmLimit       requests per minute, {@code > 0}
 * @param tpmLimit       tokens per minute, {@code > 0}
 * @param models         model aliases the key may use; null: all
 * @param teamId         LiteLLM team of the key; null: none (the key keeps its own budget)
 */
public record LiteLlmLimits(Double maxBudget, String budgetDuration, Integer rpmLimit, Integer tpmLimit,
                            List<String> models, String teamId) {

    /** The key of the role settings. */
    public static final String SETTING = "litellm";

    /** No limit at all. */
    public static final LiteLlmLimits NONE = new LiteLlmLimits(null, null, null, null, null, null);

    private static final Set<String> KEYS = Set.of("max_budget", "budget_duration", "rpm_limit", "tpm_limit", "models",
            "team_id");
    private static final Pattern DURATION = Pattern.compile("[1-9][0-9]{0,5}(s|m|h|d|mo)");
    private static final int MAX_ID = 255;

    public LiteLlmLimits {
        if (maxBudget != null && (maxBudget.isNaN() || maxBudget.isInfinite() || maxBudget < 0)) {
            throw new IllegalArgumentException("litellm.max_budget must be a number >= 0");
        }
        if (budgetDuration != null && !DURATION.matcher(budgetDuration).matches()) {
            throw new IllegalArgumentException("litellm.budget_duration must be a number and s, m, h, d or mo (30d)");
        }
        if (rpmLimit != null && rpmLimit <= 0) throw new IllegalArgumentException("litellm.rpm_limit must be > 0");
        if (tpmLimit != null && tpmLimit <= 0) throw new IllegalArgumentException("litellm.tpm_limit must be > 0");
        if (models != null) {
            for (String m : models) {
                if (m == null || m.isBlank() || m.length() > MAX_ID) {
                    throw new IllegalArgumentException("litellm.models must be non-blank model names");
                }
            }
            models = List.copyOf(models);
        }
        if (teamId != null && (teamId.isBlank() || teamId.length() > MAX_ID)) {
            throw new IllegalArgumentException("litellm.team_id must be a non-blank text");
        }
        if (budgetDuration != null && maxBudget == null) {
            throw new IllegalArgumentException("litellm.budget_duration needs max_budget");
        }
    }

    /**
     * The limits of a role: its {@code litellm} setting when present, else {@code defaults}.
     *
     * @param roleSettings {@code Role.settings()}
     * @throws IllegalArgumentException for an invalid entry (the web layer answers 400)
     */
    public static LiteLlmLimits of(Map<String, JsonNode> roleSettings, LiteLlmLimits defaults) {
        JsonNode n = roleSettings == null ? null : roleSettings.get(SETTING);
        return n == null ? defaults : parse(n);
    }

    /** @throws IllegalArgumentException when the node is not an object of valid limits */
    public static LiteLlmLimits parse(JsonNode n) {
        if (n == null || !n.isObject()) throw new IllegalArgumentException("litellm settings must be an object");
        for (var it = n.fieldNames(); it.hasNext(); ) {
            String k = it.next();
            if (!KEYS.contains(k)) throw new IllegalArgumentException("Unknown litellm setting '" + k + "'");
        }
        List<String> models = null;
        JsonNode m = n.get("models");
        if (m != null && !m.isNull()) {
            if (!m.isArray()) throw new IllegalArgumentException("litellm.models must be an array");
            models = new ArrayList<>();
            for (JsonNode e : m) {
                if (!e.isTextual()) throw new IllegalArgumentException("litellm.models must be non-blank model names");
                models.add(e.asText());
            }
        }
        return new LiteLlmLimits(number(n, "max_budget"), text(n, "budget_duration"), integer(n, "rpm_limit"),
                integer(n, "tpm_limit"), models, text(n, "team_id"));
    }

    private static Double number(JsonNode n, String key) {
        JsonNode v = n.get(key);
        if (v == null || v.isNull()) return null;
        if (!v.isNumber()) throw new IllegalArgumentException("litellm." + key + " must be a number");
        return v.asDouble();
    }

    private static Integer integer(JsonNode n, String key) {
        JsonNode v = n.get(key);
        if (v == null || v.isNull()) return null;
        if (!v.isIntegralNumber() || !v.canConvertToInt()) {
            throw new IllegalArgumentException("litellm." + key + " must be an integer");
        }
        return v.asInt();
    }

    private static String text(JsonNode n, String key) {
        JsonNode v = n.get(key);
        if (v == null || v.isNull()) return null;
        if (!v.isTextual()) throw new IllegalArgumentException("litellm." + key + " must be a text");
        return v.asText();
    }

    /**
     * Writes the limits into the body of a {@code /key/generate} or {@code /key/update} call. {@code explicitNulls}
     * sends null for the unset limits too (an update that removes a limit); a generate omits them.
     */
    void writeTo(ObjectNode body, boolean explicitNulls) {
        put(body, "max_budget", maxBudget, explicitNulls);
        put(body, "budget_duration", budgetDuration, explicitNulls);
        put(body, "rpm_limit", rpmLimit, explicitNulls);
        put(body, "tpm_limit", tpmLimit, explicitNulls);
        if (models != null) {
            var a = body.putArray("models");
            models.forEach(a::add);
        } else if (explicitNulls) {
            body.putArray("models"); // no list: every model
        }
        put(body, "team_id", teamId, explicitNulls);
    }

    private static void put(ObjectNode body, String key, Object v, boolean explicitNulls) {
        if (v == null) {
            if (explicitNulls) body.putNull(key);
        } else if (v instanceof Double d) body.put(key, d);
        else if (v instanceof Integer i) body.put(key, i);
        else body.put(key, v.toString());
    }
}
