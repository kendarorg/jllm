package org.kendar.llm.evalrunner.run;

import com.fasterxml.jackson.databind.JsonNode;
import org.kendar.llm.evalrunner.report.PyJson;
import org.kendar.llm.evalrunner.report.PyFmt;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The file written by {@code jllm-cli --json-result FILE}: {@code {chatId, outcome, turns, durationMs,
 * usage{input,output,cacheRead,cacheCreation,thinking}, costUsd, toolCalls[...], denied[{tool,reason}], deniedCount, error}}. The
 * CLI writes it also on failure; a missing or unreadable file is outcome {@code missing} with the reason in {@code error}.
 */
public record JllmResult(String outcome, String chatId, long turns, long durationMs, Usage usage, double costUsd,
                         List<Denial> denied, long deniedCount, String error) {

    public static final String MISSING = "missing";
    public static final int EXIT_USAGE = 64;
    /** CLI exit codes of the {@code --prompt} path and their outcomes. */
    private static final Map<Integer, String> OUTCOMES_BY_EXIT = Map.of(
            0, "completed",
            1, "failed/refused",
            2, "stuck",
            3, "max_turns/truncated/unverified",
            4, "cancelled/timeout");

    /**
     * Token usage.
     *
     * @param thinking thinking tokens as the agent reports them; whether {@code output} includes them depends on the agent
     */
    public record Usage(long input, long output, long cacheRead, long cacheCreation, long thinking) {
        public static final Usage NONE = new Usage(0, 0, 0, 0, 0);
    }

    /** A call or output denied because nobody could approve it (unattended run). */
    public record Denial(String tool, String reason) {
    }

    public JllmResult {
        denied = List.copyOf(denied);
    }

    public static JllmResult of(String outcome, String error) {
        return new JllmResult(outcome, null, 0, 0, Usage.NONE, 0.0, List.of(), 0, error);
    }

    public static JllmResult missing(String reason) {
        return of(MISSING, reason);
    }

    public boolean completed() {
        return "completed".equals(outcome);
    }

    public JllmResult withCost(double cost) {
        return new JllmResult(outcome, chatId, turns, durationMs, usage, cost, denied, deniedCount, error);
    }

    public JllmResult withOutcome(String newOutcome, String newError) {
        return new JllmResult(newOutcome, chatId, turns, durationMs, usage, costUsd, denied, deniedCount, newError);
    }

    public static String exitCodeMeaning(int code) {
        if (code == EXIT_USAGE) {
            return "usage error";
        }
        String outcomes = OUTCOMES_BY_EXIT.get(code);
        return outcomes != null ? outcomes : "unexpected exit code " + code;
    }

    public static JllmResult fromJson(JsonNode d) {
        JsonNode u = d.path("usage");
        List<Denial> denied = new ArrayList<>();
        for (JsonNode x : d.path("denied")) {
            denied.add(new Denial(PyFmt.str(x.get("tool")), x.hasNonNull("reason") ? PyFmt.str(x.get("reason")) : ""));
        }
        long deniedCount = d.path("deniedCount").asLong(0);
        return new JllmResult(
                truthy(d.get("outcome")) ? PyFmt.str(d.get("outcome")) : MISSING,
                d.hasNonNull("chatId") ? d.get("chatId").asText() : null,
                d.path("turns").asLong(0),
                d.path("durationMs").asLong(0),
                new Usage(u.path("input").asLong(0), u.path("output").asLong(0), u.path("cacheRead").asLong(0),
                        u.path("cacheCreation").asLong(0), u.path("thinking").asLong(0)),
                d.path("costUsd").asDouble(0.0),
                denied,
                deniedCount != 0 ? deniedCount : denied.size(),
                d.hasNonNull("error") ? PyFmt.str(d.get("error")) : null);
    }

    private static boolean truthy(JsonNode v) {
        return v != null && !v.isNull() && !(v.isTextual() && v.textValue().isEmpty());
    }

    /** Parses a {@code --json-result} file; never throws for a missing or malformed file. */
    public static JllmResult read(Path p) {
        if (!Files.isRegularFile(p)) {
            return missing("no result file at " + p);
        }
        JsonNode data;
        try {
            data = PyJson.MAPPER.readTree(Files.readString(p));
        } catch (IOException | RuntimeException e) {
            return missing("unreadable result file " + p + ": " + e.getMessage());
        }
        if (data == null || !data.isObject()) {
            return missing("result file " + p + " is not a JSON object");
        }
        return fromJson(data);
    }
}
