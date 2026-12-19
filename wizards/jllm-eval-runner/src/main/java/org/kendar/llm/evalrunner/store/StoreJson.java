package org.kendar.llm.evalrunner.store;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;

/** The JSON of the store lines: one object per line, snake_case fields, unknown values left out. */
final class StoreJson {
    static final ObjectMapper JSON = new ObjectMapper();

    private StoreJson() {
    }

    static ObjectNode meta(String eval, int nextNote) {
        ObjectNode o = JSON.createObjectNode();
        o.put("type", "meta").put("eval", eval).put("next_note", nextNote);
        return o;
    }

    static ObjectNode run(StoredRun r) {
        ObjectNode o = JSON.createObjectNode();
        o.put("type", "run").put("id", r.id()).put("date", r.date()).put("harness", r.harness()).put("model", r.model())
                .put("status", r.status()).put("label", r.label());
        strings(o.putArray("commits"), r.commits());
        RunTotals t = r.totals();
        ObjectNode tot = o.putObject("totals");
        tot.put("tasks", t.tasks()).put("passed", t.passed()).put("errors", t.errors()).put("over_cap", t.overCap());
        put(tot, "cost_usd", t.costUsd());
        put(tot, "tokens", t.tokens());
        put(tot, "tokens_in", t.tokensIn());
        put(tot, "tokens_out", t.tokensOut());
        put(tot, "cache_read", t.cacheRead());
        put(tot, "cache_write", t.cacheWrite());
        put(tot, "thinking", t.thinking());
        put(tot, "duration_s", t.durationS());
        put(tot, "avg_task_s", t.avgTaskS());
        put(tot, "tokens_per_task", t.tokensPerTask());
        o.set("params", r.params());
        strings(o.putArray("raw"), r.raw());
        strings(o.putArray("jobs"), r.jobs());
        o.put("detail", r.detail());
        if (r.note() != null) {
            o.putObject("note").put("n", r.note().n()).put("text", r.note().text());
        }
        return o;
    }

    static StoredRun run(JsonNode o) {
        JsonNode t = o.path("totals");
        RunTotals totals = new RunTotals(t.path("tasks").asInt(0), t.path("passed").asInt(0), t.path("errors").asInt(0),
                t.path("over_cap").asInt(0), dbl(t, "cost_usd"), lng(t, "tokens"), lng(t, "tokens_in"),
                lng(t, "tokens_out"), lng(t, "cache_read"), lng(t, "cache_write"), lng(t, "thinking"),
                lng(t, "duration_s"), dbl(t, "avg_task_s"), lng(t, "tokens_per_task"));
        JsonNode n = o.get("note");
        StoredRun.Note note = n == null || n.isNull() ? null : new StoredRun.Note(n.path("n").asInt(), n.path("text").asText(""));
        return new StoredRun(o.path("id").asText(""), o.path("date").asText(""), o.path("harness").asText(""),
                o.path("model").asText(""), strings(o.path("commits")), o.path("status").asText(""),
                o.path("label").asText("Passed"), o.get("params"), totals, strings(o.path("raw")),
                strings(o.path("jobs")), o.path("detail").asBoolean(false), note);
    }

    static ObjectNode task(StoredTask t) {
        ObjectNode o = JSON.createObjectNode();
        o.put("run", t.run()).put("task", t.task()).put("trial", t.trial()).put("result", t.result());
        if (!t.outcome().isEmpty()) {
            o.put("outcome", t.outcome());
        }
        put(o, "trials", t.trials() == null ? null : t.trials().longValue());
        put(o, "passes", t.passes() == null ? null : t.passes().longValue());
        put(o, "turns", t.turns() == null ? null : t.turns().longValue());
        put(o, "cost_usd", t.costUsd());
        put(o, "duration_ms", t.durationMs());
        put(o, "tokens_in", t.tokensIn());
        put(o, "tokens_out", t.tokensOut());
        put(o, "cache_read", t.cacheRead());
        put(o, "cache_write", t.cacheWrite());
        if (!t.extra().isEmpty()) {
            o.set("extra", t.extra());
        }
        return o;
    }

    static StoredTask task(JsonNode o) {
        return new StoredTask(o.path("run").asText(""), o.path("task").asText(""), o.path("trial").asInt(1),
                o.path("result").asText(StoredTask.ERROR), o.path("outcome").asText(""), integer(o, "turns"),
                dbl(o, "cost_usd"), lng(o, "duration_ms"), lng(o, "tokens_in"), lng(o, "tokens_out"),
                lng(o, "cache_read"), lng(o, "cache_write"), integer(o, "trials"), integer(o, "passes"), o.get("extra"));
    }

    private static void put(ObjectNode o, String k, Long v) {
        if (v != null) {
            o.put(k, v);
        }
    }

    private static void put(ObjectNode o, String k, Double v) {
        if (v != null) {
            o.put(k, v);
        }
    }

    private static void strings(ArrayNode a, List<String> values) {
        values.forEach(a::add);
    }

    private static List<String> strings(JsonNode a) {
        List<String> out = new ArrayList<>();
        a.forEach(x -> out.add(x.asText()));
        return out;
    }

    private static Long lng(JsonNode o, String k) {
        JsonNode v = o.get(k);
        return v == null || v.isNull() ? null : v.asLong();
    }

    private static Integer integer(JsonNode o, String k) {
        JsonNode v = o.get(k);
        return v == null || v.isNull() ? null : v.asInt();
    }

    private static Double dbl(JsonNode o, String k) {
        JsonNode v = o.get(k);
        return v == null || v.isNull() ? null : v.asDouble();
    }
}
