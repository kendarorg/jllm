package org.kendar.llm.eval.report;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Builds the per-run report (summary.json, report.md, report.html) in the run folder.
 * Money is reported only when a pricing is given.
 * The baseline of the model lives in {@code <runDir parent>/baselines/<model>.json}.
 */
public final class ReportBuilder {

    private static final ObjectMapper OUT = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    private ReportBuilder() {
    }

    /**
     * @param updateBaseline replace the model baseline with this run (after comparing against the old one)
     * @param pricing        cost of the tokens; null leaves money out
     * @param mask           masks the secrets of the run in the files written
     * @return the summary written to summary.json
     */
    public static JsonNode build(Path runDir, boolean updateBaseline, TokenPricing pricing, SecretMask mask) {
        ResultLoader.Run run = ResultLoader.load(runDir);
        if (updateBaseline && run.dirty()) {
            throw new IllegalStateException("Refusing to store a baseline from a run on a dirty working tree ("
                    + ResultLoader.text(run.meta().path("build"), "commit") + "): commit the changes and run again");
        }
        ObjectNode summary = RunStats.summarize(run, pricing);

        Path baseFile = runDir.toAbsolutePath().getParent().resolve("baselines").resolve(safe(run.model()) + ".json");
        summary.set("baseline", compare(summary, baseFile));
        if (updateBaseline) {
            write(baseFile, baselineDoc(summary), mask);
            ((ObjectNode) summary.get("baseline")).put("updated", true);
        }
        write(runDir.resolve("summary.json"), summary, mask);
        writeDocs(runDir, summary, mask);
        return summary;
    }

    /**
     * Renders report.md and report.html of a run folder again from its summary.json, without reading the traces.
     *
     * @return the files written
     */
    static List<Path> rerender(Path runDir) throws IOException {
        JsonNode summary = ResultLoader.MAPPER.readTree(runDir.resolve("summary.json").toFile());
        return writeDocs(runDir, summary, SecretMask.NONE);
    }

    private static List<Path> writeDocs(Path runDir, JsonNode summary, SecretMask mask) {
        Doc doc = render(summary);
        Path md = runDir.resolve("report.md");
        Path html = runDir.resolve("report.html");
        writeText(md, doc.markdown(), mask);
        writeText(html, doc.html(), mask);
        return List.of(md, html);
    }

    /** The Markdown report of a summary (summary.json of a run, or the json of a history recap). */
    static String markdown(JsonNode summary) {
        return render(summary).markdown();
    }

    static String safe(String model) {
        return model.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    private static ObjectNode baselineDoc(JsonNode s) {
        ObjectNode b = ResultLoader.MAPPER.createObjectNode();
        b.put("model", s.path("run").path("model").asText());
        b.put("runFolder", s.path("run").path("runFolder").asText());
        b.put("startTime", s.path("run").path("startTime").asText());
        ObjectNode o = b.putObject("overall");
        o.put("passRate", s.path("overall").path("passRate").asDouble());
        o.put("tokensPerTrial", s.path("overall").path("tokens").path("perTrial").asDouble());
        o.put("meanMs", s.path("overall").path("latency").path("meanMs").asDouble());
        o.set("passAtK", s.path("overall").path("passAtK"));
        o.set("passPowK", s.path("overall").path("passPowK"));
        o.set("coverage", s.path("overall").path("coverage"));
        b.set("passK", s.path("run").path("passK"));
        b.put("commit", s.path("run").path("commit").asText());
        b.put("settingsHash", s.path("run").path("settingsHash").asText());
        ObjectNode f = b.putObject("features");
        s.path("features").fields().forEachRemaining(e -> f.put(e.getKey(), e.getValue().path("passRate").asDouble()));
        ObjectNode c = b.putObject("cases");
        for (JsonNode n : s.path("cases")) {
            ObjectNode cn = c.putObject(n.path("key").asText());
            cn.put("passRate", n.path("passRate").asDouble());
            cn.put("passes", n.path("passes").asInt());
            cn.put("trials", n.path("trials").asInt());
            cn.set("passAtK", n.path("passAtK"));
            cn.set("passPowK", n.path("passPowK"));
        }
        return b;
    }

    private static ObjectNode compare(JsonNode s, Path baseFile) {
        ObjectNode out = ResultLoader.MAPPER.createObjectNode();
        out.put("file", baseFile.toString());
        if (!Files.isRegularFile(baseFile)) {
            out.put("present", false);
            return out;
        }
        JsonNode base;
        try {
            base = ResultLoader.MAPPER.readTree(baseFile.toFile());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        out.put("present", true);
        out.put("baselineRun", base.path("runFolder").asText());
        out.put("overallDelta", s.path("overall").path("passRate").asDouble()
                - base.path("overall").path("passRate").asDouble());
        out.put("tokensPerTrialDelta", s.path("overall").path("tokens").path("perTrial").asDouble()
                - base.path("overall").path("tokensPerTrial").asDouble());
        out.put("meanMsDelta", s.path("overall").path("latency").path("meanMs").asDouble()
                - base.path("overall").path("meanMs").asDouble());
        ObjectNode fd = out.putObject("featureDeltas");
        Iterator<Map.Entry<String, JsonNode>> fi = s.path("features").fields();
        while (fi.hasNext()) {
            var e = fi.next();
            if (base.path("features").has(e.getKey()))
                fd.put(e.getKey(), e.getValue().path("passRate").asDouble()
                        - base.path("features").path(e.getKey()).asDouble());
        }
        ArrayNode reg = out.putArray("regressions");
        ArrayNode imp = out.putArray("improvements");
        ArrayNode noise = out.putArray("withinNoise");
        for (JsonNode n : s.path("cases")) {
            String key = n.path("key").asText();
            if (!base.path("cases").has(key)) continue;
            JsonNode bc = base.path("cases").path(key);
            double was = bc.path("passRate").asDouble();
            double now = n.path("passRate").asDouble();
            if (Math.abs(now - was) < 1e-9) continue;
            int wasN = bc.path("trials").asInt();
            int nowN = n.path("trials").asInt();
            int wasP = bc.path("passes").asInt();
            int nowP = n.path("passes").asInt();
            // a change counts only when the 95% Wilson intervals of the two runs do not overlap
            ArrayNode target = !Wilson.separated(wasP, wasN, nowP, nowN) ? noise : now < was ? reg : imp;
            ObjectNode d = target.addObject();
            d.put("case", key);
            d.put("was", was);
            d.put("now", now);
            d.put("wasTrials", wasN);
            d.put("nowTrials", nowN);
        }
        return out;
    }

    private static Doc render(JsonNode s) {
        JsonNode run = s.path("run");
        Doc d = new Doc("Eval report: " + run.path("model").asText());
        JsonNode ov = s.path("overall");
        for (JsonNode w : s.path("warnings")) d.warn(w.asText());
        int k = run.path("reportK").asInt(1);
        d.p("Commit: " + commitLabel(run) + ", version " + run.path("version").asText("unknown") + ", settings "
                + shortHash(run.path("settingsHash").asText()) + ", prompts "
                + shortHash(run.path("promptsHash").asText()) + ".");
        d.p("Judge: " + judge(run) + (run.path("selfGraded").asBoolean() ? " (SELF-GRADED)" : " (independent)")
                + ". Trials per case: " + run.path("trials").asInt() + ". Run: " + run.path("runFolder").asText());
        d.h("Overall");
        d.table(List.of("cases", "trials", "pass rate", "pass@" + k, "pass^" + k, "tokens/trial", "cost/trial",
                        "cache ratio", "latency mean/p50/p95 ms"),
                List.of(List.of(ov.path("cases").asText(), ov.path("trials").asText(), pct(ov.path("passRate")),
                        kCell(ov, "passAtK", k), kCell(ov, "passPowK", k), num(ov.path("tokens").path("perTrial")),
                        money(ov), pct(ov.path("cacheRatio")), lat(ov.path("latency")))));
        d.h("Reliability by k");
        List<List<String>> kr = new ArrayList<>();
        for (JsonNode kn : run.path("passK")) {
            int kk = kn.asInt();
            kr.add(List.of(String.valueOf(kk), kCell(ov, "passAtK", kk), kCell(ov, "passPowK", kk),
                    ov.path("coverage").path(String.valueOf(kk)).asInt() + " of " + ov.path("cases").asInt()));
        }
        d.table(List.of("k", "pass@k", "pass^k", "cases measured"), kr);
        d.p("pass@k is the chance that at least one of k trials passes: how much a retry helps. pass^k is the chance "
                + "that all k trials pass: how reliable the agent is when it is run k times. Both are unbiased "
                + "estimates from the trials of each case, averaged over cases. A case with fewer than k trials cannot "
                + "tell and is left out of that k (\"cases measured\"); when no case has k trials the cell says "
                + "\"k greater than trials: not measured\" instead of a number.");
        d.h("Features");
        List<List<String>> rows = new ArrayList<>();
        s.path("features").fields().forEachRemaining(e -> rows.add(List.of(e.getKey(),
                e.getValue().path("cases").asText(), pct(e.getValue().path("passRate")),
                kCell(e.getValue(), "passAtK", k), kCell(e.getValue(), "passPowK", k),
                num(e.getValue().path("tokens").path("perTrial")),
                money(e.getValue()), lat(e.getValue().path("latency")))));
        d.table(List.of("feature", "cases", "pass rate", "pass@" + k, "pass^" + k, "tokens/trial", "cost/trial",
                "latency mean/p50/p95 ms"), rows);

        d.h("Process");
        List<List<String>> pr = new ArrayList<>();
        pr.add(processRow("overall", ov));
        s.path("features").fields().forEachRemaining(e -> pr.add(processRow(e.getKey(), e.getValue())));
        d.table(List.of("scope", "tool calls/trial", "repeated calls/trial", "stuck events/trial", "flaky cases"), pr);
        d.p("How the results were reached, next to whether they were reached. A repeated call has the same tool and "
                + "input as an earlier call of the trial; stuck events are the loop detector's nudges, wrap-ups, stops "
                + "and dismissals. A flaky case passed some trials and failed others: its pass rate is not settled, "
                + "so add trials there before adding cases.");
        List<List<String>> fl = new ArrayList<>();
        for (JsonNode c : s.path("cases")) {
            if (c.path("flaky").asBoolean()) {
                fl.add(List.of(c.path("key").asText(), c.path("passes").asText() + " of " + c.path("trials").asText(),
                        dec(c.path("toolCallsPerTrial"))));
            }
        }
        if (!fl.isEmpty()) d.table(List.of("flaky case", "passed", "tool calls/trial"), fl);

        d.h("Strategy comparison");
        List<List<String>> sr = new ArrayList<>();
        s.path("strategies").fields().forEachRemaining(e -> {
            JsonNode v = e.getValue();
            sr.add(List.of(e.getKey(), v.path("cases").asText(), pct(v.path("retention")), pct(v.path("passRate")),
                    kCell(v, "passPowK", k), num(v.path("tokens").path("perTrial")), money(v),
                    pct(v.path("cacheRatio")), v.path("cacheBreaks").asText()));
        });
        d.table(List.of("strategy", "cases", "retention", "success", "pass^" + k, "tokens/trial", "cost/trial",
                "cache ratio", "unexpected cache breaks"), sr);
        d.h("Cache ratio per turn");
        d.svg(CacheChart.svg(s.path("strategies")));

        d.h("Most common failure modes");
        List<List<String>> fr = new ArrayList<>();
        for (JsonNode f : s.path("failureModes"))
            fr.add(List.of(f.path("count").asText(), f.path("check").asText(), f.path("reason").asText()));
        d.table(List.of("count", "check", "reason"), fr);

        JsonNode b = s.path("baseline");
        d.h("Baseline");
        if (!b.path("present").asBoolean()) {
            d.p(b.path("updated").asBoolean() ? "This run is the baseline of this model: later runs are compared with it."
                    : "No baseline for this model yet. Rerun with the update option to store this run.");
        } else {
            d.p("Compared with baseline run " + b.path("baselineRun").asText() + ": overall pass rate "
                    + signed(b.path("overallDelta")) + ", tokens/trial " + signed(b.path("tokensPerTrialDelta"))
                    + ", mean latency ms " + signed(b.path("meanMsDelta"))
                    + (b.path("updated").asBoolean() ? ". Baseline updated to this run." : "."));
            List<List<String>> br = new ArrayList<>();
            for (JsonNode x : b.path("regressions"))
                br.add(List.of("regression", x.path("case").asText(), pct(x.path("was")), pct(x.path("now"))));
            for (JsonNode x : b.path("improvements"))
                br.add(List.of("improvement", x.path("case").asText(), pct(x.path("was")), pct(x.path("now"))));
            for (JsonNode x : b.path("withinNoise"))
                br.add(List.of("within noise", x.path("case").asText(), pct(x.path("was")), pct(x.path("now"))));
            d.table(List.of("change", "case", "baseline", "now"), br);
            d.p("Regressions and improvements are reported only when the 95% Wilson intervals of both runs do not "
                    + "overlap; \"within noise\" rows changed but the trial counts cannot tell them apart from chance.");
        }
        return d;
    }

    private static List<String> processRow(String scope, JsonNode v) {
        JsonNode p = v.path("process");
        return List.of(scope, dec(p.path("toolCallsPerTrial")), dec(p.path("duplicateCallsPerTrial")),
                dec(p.path("stuckEventsPerTrial")), v.path("flakyCases").asInt() + " of " + v.path("cases").asText());
    }

    static String dec(JsonNode n) {
        return n.isMissingNode() || n.isNull() ? "-" : String.format(Locale.ROOT, "%.1f", n.asDouble());
    }

    static String judge(JsonNode run) {
        String m = run.path("judgeModel").asText();
        String t = run.path("judgeType").asText();
        return (t.isEmpty() ? "" : t + " ") + (m.isEmpty() ? "unknown" : m);
    }

    /** Commit, short, with a dirty marker; {@code unknown} without git. */
    static String commitLabel(JsonNode run) {
        String c = run.path("commit").asText("unknown");
        if (c.isEmpty()) c = "unknown";
        return (c.length() > 8 ? c.substring(0, 8) : c) + (run.path("dirty").asBoolean() ? " (DIRTY)" : "");
    }

    static String shortHash(String h) {
        if (h == null || h.isEmpty()) return "unknown";
        return h.length() > 12 ? h.substring(0, 12) : h;
    }

    /**
     * pass@k or pass^k of a scope for one k: the percentage, with the measured cases when only some had k trials, or
     * the note that k is greater than the trials of every case.
     */
    static String kCell(JsonNode scope, String metric, int k) {
        JsonNode v = scope.path(metric).path(String.valueOf(k));
        int covered = scope.path("coverage").path(String.valueOf(k)).asInt();
        int cases = scope.path("cases").asInt();
        if (v.isMissingNode() || covered == 0) return "k greater than trials: not measured";
        return pct(v) + (covered < cases ? " (" + covered + " of " + cases + " cases)" : "");
    }

    static String pct(JsonNode n) {
        return n.isNull() || n.isMissingNode() ? "n/a" : String.format(Locale.ROOT, "%.1f%%", n.asDouble() * 100);
    }

    static String num(JsonNode n) {
        return String.format(Locale.ROOT, "%.0f", n.asDouble());
    }

    static String money(JsonNode n) {
        return n.has("costPerTrial") ? String.format(Locale.ROOT, "$%.4f", n.path("costPerTrial").asDouble()) : "n/a";
    }

    static String lat(JsonNode l) {
        return String.format(Locale.ROOT, "%.0f / %.0f / %.0f", l.path("meanMs").asDouble(), l.path("p50Ms").asDouble(),
                l.path("p95Ms").asDouble());
    }

    private static String signed(JsonNode n) {
        return String.format(Locale.ROOT, "%+.3f", n.asDouble());
    }

    static void write(Path file, JsonNode node, SecretMask mask) {
        try {
            Files.createDirectories(file.toAbsolutePath().getParent());
            Files.writeString(file, mask.maskJson(OUT.writeValueAsString(node)), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static void writeText(Path file, String text, SecretMask mask) {
        try {
            Files.createDirectories(file.toAbsolutePath().getParent());
            Files.writeString(file, mask.mask(text), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
