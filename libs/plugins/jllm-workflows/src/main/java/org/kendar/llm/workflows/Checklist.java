package org.kendar.llm.workflows;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The {@code checklist} step: a task loop. Items are worked one at a time; each attempt is a fresh model context (its
 * own chat). The harness runs the checks, and only a passing exit code ticks the item: what the model says about its
 * own work is never evidence. An optional commit command runs after a tick, only when the step turns it on.
 *
 * <p>Everything is journaled in the run record under {@code <stepKey>/...}, saved after every change, so a stopped or
 * crashed run walks the step again and continues at the first unticked item: the item list is frozen at the start,
 * ticked items are skipped, a passed item whose commit failed is not redone, and the attempts used are kept.
 */
final class Checklist {
    static final int DEFAULT_ATTEMPTS = 3;
    /** Longest evidence (check output) handed to the next attempt. */
    private static final int MAX_EVIDENCE = 4000;

    private static final Pattern BOX = Pattern.compile("^(\\s*[-*]\\s*\\[)([ xX])(\\]\\s+)(.+)$");

    private final StepRunner runner;
    private final Registry registry;
    private final RunRecord rec;
    private final FlowDef flow;
    private final FlowContext ctx;

    Checklist(StepRunner runner, Registry registry, RunRecord rec, FlowDef flow, FlowContext ctx) {
        this.runner = runner;
        this.registry = registry;
        this.rec = rec;
        this.flow = flow;
        this.ctx = ctx;
    }

    JsonNode run(String id, String key, JsonNode step) {
        JsonNode task = flow.tasks().path(step.path("task").asText());
        Registry.ModelGateway gw = registry.model();
        if (gw == null) throw new FlowException(FlowException.Kind.PERMISSION, "No model is configured");
        ArrayNode items = items(key, step);
        int attempts = step.has("maxAttempts") ? step.get("maxAttempts").asInt() : DEFAULT_ATTEMPTS;
        ArrayNode summary = Json.M.createArrayNode();
        int skipped = 0;
        try {
            for (int i = 0; i < items.size(); i++) {
                String ik = key + "/item:" + i;
                JsonNode done = rec.results.get(ik);
                if (done == null) {
                    done = workItem(id, key, ik, step, task, gw, items, i, attempts);
                }
                summary.add(done);
                if ("skipped".equals(done.path("status").asText())) skipped++;
            }
        } finally {
            ctx.item(null);
        }
        ObjectNode out = Json.M.createObjectNode();
        out.put("total", items.size()).put("done", summary.size() - skipped).put("skipped", skipped);
        out.set("items", summary);
        return out;
    }

    /** The frozen item list: resolved once, then taken from the journal. */
    private ArrayNode items(String key, JsonNode step) {
        String lk = key + "/items";
        if (rec.results.has(lk)) return (ArrayNode) rec.results.get(lk);
        if (step.has("file")) {
            ArrayNode fromFile = readFile(step);
            rec.results.set(lk, fromFile);
            return fromFile;
        }
        JsonNode src = step.has("itemsFrom") ? ctx.resolve(step.get("itemsFrom").asText()) : step.path("items");
        if (!src.isArray() || src.isEmpty()) {
            throw new FlowException(FlowException.Kind.INVALID_FLOW, "A checklist needs a non-empty list of items"
                    + (step.has("itemsFrom") ? " at " + step.get("itemsFrom").asText() : ""));
        }
        ArrayNode out = Json.M.createArrayNode();
        for (JsonNode n : src) {
            ObjectNode o = Json.M.createObjectNode();
            if (n.isTextual()) {
                o.put("title", ctx.render(n.asText()));
            } else if (n.isObject() && n.path("title").isTextual()) {
                o.put("title", ctx.render(n.get("title").asText()));
                if (n.path("text").isTextual()) o.put("text", ctx.render(n.get("text").asText()));
                if (n.path("checks").isArray()) o.set("checks", n.get("checks"));
            } else {
                throw new FlowException(FlowException.Kind.INVALID_FLOW,
                        "A checklist item is a text or an object with a 'title'");
            }
            out.add(o);
        }
        rec.results.set(lk, out);
        return out;
    }

    private Path filePath(JsonNode step) {
        return Path.of(ctx.render(step.path("file").asText())).toAbsolutePath().normalize();
    }

    /** The items of a markdown checklist: lines {@code - [ ] text}; lines already {@code [x]} count as done. */
    private ArrayNode readFile(JsonNode step) {
        Path f = filePath(step);
        List<String> lines;
        try {
            lines = Files.readAllLines(f, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new FlowException(FlowException.Kind.INVALID_FLOW,
                    "Cannot read the checklist file " + f + ": " + e.getMessage(), e);
        }
        ArrayNode out = Json.M.createArrayNode();
        for (int i = 0; i < lines.size(); i++) {
            Matcher m = BOX.matcher(lines.get(i));
            if (!m.matches()) continue;
            out.addObject().put("title", m.group(4).strip()).put("line", i).put("checked", !m.group(2).equals(" "));
        }
        if (out.isEmpty()) {
            throw new FlowException(FlowException.Kind.INVALID_FLOW,
                    "The checklist file " + f + " has no '- [ ] item' lines");
        }
        return out;
    }

    /** Ticks the item's line in the file, when the step writes ticks there. */
    private void tickFile(JsonNode step, JsonNode item) {
        if (!"file".equals(step.path("tick").asText("journal")) || !item.has("line")) return;
        Path f = filePath(step);
        try {
            List<String> lines = new java.util.ArrayList<>(Files.readAllLines(f, StandardCharsets.UTF_8));
            int n = item.get("line").asInt();
            if (n < lines.size()) {
                Matcher m = BOX.matcher(lines.get(n));
                if (m.matches()) lines.set(n, m.group(1) + "x" + m.group(3) + m.group(4));
            }
            Files.write(f, lines, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new FlowException(FlowException.Kind.ACTION,
                    "Cannot tick the checklist file " + f + ": " + e.getMessage(), e);
        }
    }

    private JsonNode workItem(String id, String key, String ik, JsonNode step, JsonNode task, Registry.ModelGateway gw,
                              ArrayNode items, int index, int maxAttempts) {
        String tries = ik + "/tries", evidenceKey = ik + "/evidence", passedKey = ik + "/passed";
        if (items.get(index).path("checked").asBoolean(false)) { // already ticked in the file
            ObjectNode pre = Json.M.createObjectNode();
            pre.put("title", items.get(index).path("title").asText()).put("status", "done").put("attempts", 0);
            rec.results.set(ik, pre);
            return pre;
        }
        JsonNode checks = items.get(index).path("checks").isArray() ? items.get(index).get("checks") : step.path("checks");
        while (!rec.results.has(passedKey)) {
            int used = rec.results.path(tries).asInt(0);
            if (used >= maxAttempts) {
                String policy = step.path("onFailure").asText("stop");
                runner.log(id, "checklist-gave-up", "item " + (index + 1) + " (" + policy + ")", null);
                if (policy.equals("skip")) {
                    ObjectNode sk = Json.M.createObjectNode();
                    sk.put("title", items.get(index).path("title").asText()).put("status", "skipped").put("attempts", used);
                    sk.put("evidence", rec.results.path(evidenceKey).asText(""));
                    rec.results.set(ik, sk);
                    return sk;
                }
                if (policy.equals("retry")) { // the engine retries the step (its 'retries'); this item starts afresh
                    rec.results.remove(tries);
                    rec.results.remove(evidenceKey);
                    throw new FlowException(FlowException.Kind.ACTION, "Checklist item " + (index + 1) + " '"
                            + items.get(index).path("title").asText() + "' failed its checks after " + used + " attempts");
                }
                throw new FlowException(FlowException.Kind.LIMIT, "Checklist item " + (index + 1) + " '"
                        + items.get(index).path("title").asText() + "' failed its checks after " + used
                        + " attempts (limit: maxAttempts). Last result: "
                        + rec.results.path(evidenceKey).asText(""));
            }
            int attempt = used + 1;
            ctx.item(itemView(items, index, attempt));
            String prompt = ctx.render(task.path("prompt").asText()) + progress(items, index)
                    + evidenceText(rec.results.path(evidenceKey).asText(null));
            String suffix = "task " + (index + 1) + "/" + items.size() + " try " + attempt;
            runner.log(id, "checklist-attempt", suffix, null);
            // a fresh context is a chat of its own; freshContext false shares one chat for the whole step
            runner.runModel(id, key, step, task, prompt, gw, step.path("freshContext").asBoolean(true) ? suffix : null);
            ObjectNode checkResult = runChecks(id, checks);
            if (checkResult.path("passed").asBoolean()) {
                rec.results.set(passedKey, checkResult);
                rec.results.put(tries, attempt);
                runner.log(id, "checklist-checked", "item " + (index + 1) + " passed", checkResult);
            } else {
                rec.results.put(tries, attempt);
                rec.results.put(evidenceKey, checkResult.path("evidence").asText());
                runner.log(id, "checklist-failed", "item " + (index + 1) + " attempt " + attempt, checkResult);
            }
        }
        ObjectNode done = Json.M.createObjectNode();
        done.put("title", items.get(index).path("title").asText());
        done.put("status", "done").put("attempts", rec.results.path(tries).asInt(1));
        JsonNode commit = step.path("commit");
        if (commit.path("enabled").asBoolean(false)) {
            ctx.item(itemView(items, index, rec.results.path(tries).asInt(1)));
            done.set("commit", commit(id, commit));
        }
        tickFile(step, items.get(index));
        rec.results.set(ik, done); // the tick
        runner.log(id, "checklist-tick", "item " + (index + 1) + "/" + items.size(), done);
        return done;
    }

    private ObjectNode itemView(ArrayNode items, int index, int attempt) {
        ObjectNode v = items.get(index).deepCopy();
        v.put("index", index).put("number", index + 1).put("total", items.size()).put("attempt", attempt);
        return v;
    }

    /** Which items are done and which one is current, so a fresh context still knows where it stands. */
    private String progress(ArrayNode items, int current) {
        StringBuilder sb = new StringBuilder("\n\nChecklist (you work on the item marked ->; the others are not yours):\n");
        for (int i = 0; i < items.size(); i++) {
            sb.append(i < current ? "[x] " : i == current ? "-> [ ] " : "[ ] ").append(items.get(i).path("title").asText())
                    .append('\n');
        }
        JsonNode text = items.get(current).path("text");
        if (text.isTextual()) sb.append("\nDetails of the current item:\n").append(text.asText()).append('\n');
        return sb.toString();
    }

    private static String evidenceText(String evidence) {
        if (evidence == null || evidence.isBlank()) return "";
        return "\nYour previous attempt did not pass the checks run by the harness. Result:\n" + evidence
                + "\nFix it and complete the item.";
    }

    /** Runs the checks in order and stops at the first one that fails; passing means exit code 0 within the time. */
    private ObjectNode runChecks(String id, JsonNode checks) {
        registry.requireCommands(ctx.user());
        ObjectNode out = Json.M.createObjectNode();
        ArrayNode ran = out.putArray("checks");
        for (JsonNode c : checks) {
            JsonNode with = StepRunner.render(ctx, c);
            JsonNode r;
            try {
                r = BuiltinActions.runCommand(with);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new FlowException(FlowException.Kind.ACTION, "Interrupted while running a check", e);
            } catch (Exception e) { // boundary: a check that cannot run is a failed check
                ObjectNode f = Json.M.createObjectNode();
                f.put("command", with.path("command").asText()).put("exitCode", -1).put("timedOut", false);
                f.put("tail", "could not run: " + e.getMessage());
                r = f;
            }
            ran.add(r);
            if (r.path("exitCode").asInt(-1) != 0 || r.path("timedOut").asBoolean(false)) {
                String ev = "command: " + r.path("command").asText() + "\nexit code: " + r.path("exitCode").asInt()
                        + (r.path("timedOut").asBoolean() ? " (timed out)" : "") + "\n" + r.path("tail").asText();
                if (ev.length() > MAX_EVIDENCE) ev = ev.substring(ev.length() - MAX_EVIDENCE);
                out.put("passed", false).put("evidence", ev);
                return out;
            }
        }
        out.put("passed", true);
        return out;
    }

    /** Runs the configured commit command; a failing one stops the step (the item stays unticked and is not redone). */
    private JsonNode commit(String id, JsonNode commit) {
        registry.requireCommands(ctx.user());
        JsonNode with = StepRunner.render(ctx, commit);
        try {
            JsonNode r = BuiltinActions.runCommand(with);
            if (r.path("exitCode").asInt(-1) != 0 || r.path("timedOut").asBoolean(false)) {
                throw new FlowException(FlowException.Kind.LIMIT, "The commit command failed (exit code "
                        + r.path("exitCode").asInt() + "): " + r.path("tail").asText());
            }
            return r;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new FlowException(FlowException.Kind.ACTION, "Interrupted while committing", e);
        } catch (FlowException e) {
            throw e;
        } catch (Exception e) { // boundary: a commit that cannot run fails the step
            throw new FlowException(FlowException.Kind.LIMIT, "The commit command could not run: " + e.getMessage(), e);
        }
    }
}
