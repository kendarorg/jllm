package org.kendar.llm.evalrunner.store;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;

import java.util.LinkedHashSet;
import java.util.List;

/**
 * One run of an eval, as one line of {@code eval/data/<eval>.jsonl}.
 *
 * @param id      the run id: the stamp {@code yyyyMMdd-HHmmss} of its start, with a suffix when the job ran several
 * @param date    ISO date-time of the start
 * @param harness the agent that ran the tasks: jllm, opencode, mini, mini-swe-agent
 * @param status  final, capped (...), incomplete (...)
 * @param label   the word of a pass in the headline: Passed or Resolved
 * @param params  the run's parameters (an object)
 * @param raw     the run's raw output, repository-relative paths (git-ignored; maybe not on this machine)
 * @param jobs    ids of the runner jobs that produced the run (their files are under {@code eval/results/_runner})
 * @param detail  publish {@code <eval>/runs/<id>.md} with the task table
 * @param note    the run's note, null without one
 */
public record StoredRun(String id, String date, String harness, String model, List<String> commits, String status,
                        String label, JsonNode params, RunTotals totals, List<String> raw, List<String> jobs,
                        boolean detail, Note note) {

    /**
     * The note of a run.
     *
     * @param n    its number in the eval, never given out again
     * @param text Markdown
     */
    public record Note(int n, String text) {
    }

    public StoredRun {
        commits = commits == null ? List.of() : List.copyOf(commits);
        raw = raw == null ? List.of() : List.copyOf(raw);
        jobs = jobs == null ? List.of() : List.copyOf(jobs);
        params = params == null ? JsonNodeFactory.instance.objectNode() : params;
        label = label == null || label.isEmpty() ? "Passed" : label;
        harness = harness == null ? "" : harness;
        model = model == null ? "" : model;
        date = date == null ? "" : date;
        status = status == null ? "" : status;
    }

    /** The thinking level of the run: its thinking parameter, else the tuning's; empty when none was recorded. */
    public String thinkingLevel() {
        String v = params.path("thinking").asText("");
        return v.isEmpty() ? params.path("tuning").path("thinking").asText("") : v;
    }

    /** The requested levels of a harness-bench run; {@code base} for runs from before the levels. */
    public String levels() {
        return params.path("levels").asText("base");
    }

    public boolean isFinal() {
        return "final".equals(status);
    }

    public StoredRun withDetail(boolean on) {
        return new StoredRun(id, date, harness, model, commits, status, label, params, totals, raw, jobs, on, note);
    }

    public StoredRun withTotals(RunTotals t) {
        return new StoredRun(id, date, harness, model, commits, status, label, params, t, raw, jobs, detail, note);
    }

    public StoredRun withNote(Note n) {
        return new StoredRun(id, date, harness, model, commits, status, label, params, totals, raw, jobs, detail, n);
    }

    /** This run, imported again: the flag and the note of {@code old} stay; raw paths and jobs of both are kept. */
    public StoredRun keeping(StoredRun old) {
        LinkedHashSet<String> r = new LinkedHashSet<>(old.raw());
        r.addAll(raw);
        LinkedHashSet<String> j = new LinkedHashSet<>(old.jobs());
        j.addAll(jobs);
        return new StoredRun(id, date, harness, model, commits, status, label, params, totals, List.copyOf(r),
                List.copyOf(j), old.detail(), old.note());
    }
}
