package org.kendar.llm.harness.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Locale;

/**
 * The structured result a main agent ends with when {@code loop.completion.structured} is on: a JSON object with a
 * {@code status} ({@code done}, {@code needs_input} or {@code error}) and a {@code summary}. The summary is the model's
 * own claim: it is never treated as verified (only the stop check verifies), and it is marked tainted when untrusted
 * tool output was still in the context when it was written.
 *
 * @param status  {@code done}, {@code needs_input} or {@code error}
 * @param summary what the agent says happened (or what it needs, or what failed)
 */
public record CompletionResult(String status, String summary) {
    public static final String DONE = "done";
    public static final String NEEDS_INPUT = "needs_input";
    public static final String ERROR = "error";

    /**
     * Reads the result from the final text: the whole text when it is JSON, else a fenced block, else the outermost
     * braces of prose around it.
     *
     * @return the result, or null when the text holds no valid one (not JSON, not an object, status not one of the
     * three, summary missing or blank)
     */
    public static CompletionResult parse(String text, ObjectMapper mapper) {
        if (text == null || text.isBlank()) return null;
        String t = text.strip();
        // a JSON value on its own must be the result itself: nothing around it, not wrapped in an array
        if (t.startsWith("{") || t.startsWith("[")) return tryParse(t, mapper);
        CompletionResult r;
        int fence = t.indexOf("```");
        while (fence >= 0) {
            int lineEnd = t.indexOf('\n', fence);
            int close = lineEnd < 0 ? -1 : t.indexOf("```", lineEnd);
            if (lineEnd < 0 || close < 0) break;
            r = tryParse(t.substring(lineEnd + 1, close).strip(), mapper);
            if (r != null) return r;
            fence = t.indexOf("```", close + 3);
        }
        int open = t.indexOf('{');
        int end = t.lastIndexOf('}');
        return open >= 0 && end > open ? tryParse(t.substring(open, end + 1), mapper) : null;
    }

    private static CompletionResult tryParse(String json, ObjectMapper mapper) {
        if (!json.startsWith("{")) return null;
        try {
            JsonNode n = mapper.readTree(json);
            if (n == null || !n.isObject() || !n.path("status").isTextual() || !n.path("summary").isTextual()) return null;
            String status = n.path("status").asText().strip().toLowerCase(Locale.ROOT);
            String summary = n.path("summary").asText().strip();
            if (summary.isEmpty() || !(status.equals(DONE) || status.equals(NEEDS_INPUT) || status.equals(ERROR))) {
                return null;
            }
            return new CompletionResult(status, summary);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            return null;
        }
    }
}
