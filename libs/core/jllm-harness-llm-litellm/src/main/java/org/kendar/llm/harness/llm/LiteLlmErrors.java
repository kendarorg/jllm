package org.kendar.llm.harness.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Locale;

/** Reading of the error bodies of a LiteLLM proxy. */
final class LiteLlmErrors {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private LiteLlmErrors() {
    }

    /**
     * True for the budget errors of the proxy (key, user, team or proxy budget), whatever the status code: the proxy
     * answers 400, 422 or 429 depending on the budget and its configuration. They carry {@code type:
     * budget_exceeded} or a message with {@code ExceededBudget} / {@code Budget has been exceeded}.
     */
    static boolean isBudgetExceeded(String body) {
        if (body == null || body.isBlank()) return false;
        JsonNode error = null;
        try {
            JsonNode root = MAPPER.readTree(body);
            error = root == null ? null : root.path("error");
            if (error != null && error.isMissingNode()) error = root.path("detail");
        } catch (java.io.IOException e) {
            // not JSON: the text is checked below
        }
        String type = error == null ? "" : error.path("type").asText("");
        if ("budget_exceeded".equalsIgnoreCase(type)) return true;
        String text = error != null && error.isObject() ? error.path("message").asText("")
                : error != null && error.isTextual() ? error.asText() : body;
        String m = text.toLowerCase(Locale.ROOT);
        return m.contains("exceededbudget") || m.contains("budget has been exceeded");
    }
}
