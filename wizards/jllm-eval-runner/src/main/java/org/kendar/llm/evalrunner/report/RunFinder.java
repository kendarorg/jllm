package org.kendar.llm.evalrunner.report;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;

import org.kendar.llm.evalrunner.store.StoreImport;
import org.kendar.llm.evalrunner.store.StoreService;

/** Every run under {@code eval/results}: batched and single. */
final class RunFinder {
    /** Harness name by results folder; other folders keep their name. */
    static final Map<String, String> HARNESS = Map.of("swe", "jllm", "mini", "mini-swe-agent", "opencode", "opencode");
    /** Results folders made of {@code <stamp>/batch-NN} batch folders, scored by the official SWE-bench harness. */
    static final Set<String> BATCH_FOLDER_BENCHES = Set.of("mini", "opencode");

    private RunFinder() {
    }

    /** (scored, final) of one batch from its summary.md; a missing summary is neither. */
    static boolean[] batchState(Path summary) {
        if (!Files.isRegularFile(summary)) {
            return new boolean[]{false, false};
        }
        String text = PyFmt.readText(summary);
        boolean scored = BenchIndex.field(text, BenchIndex.RESULT) != null;
        Matcher s = BenchIndex.field(text, BenchIndex.STATUS);
        return new boolean[]{scored, scored && (s == null || s.group(1).strip().startsWith("final"))};
    }

    /** Batches planned in {@code <bench>/<stamp>/run.json} (harness-bench), null when there is no plan. */
    static Integer planned(Path bench, String stamp) {
        Path f = bench.resolve(stamp).resolve("run.json");
        if (!Files.isRegularFile(f)) {
            return null;
        }
        try {
            JsonNode b = RunReport.JSON.readTree(f.toFile()).get("batches");
            return b != null && b.isArray() ? b.size() : null;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    static List<RunEntry> find(Path results, StoreService store) {
        Map<String, Set<String>> stored = new LinkedHashMap<>();
        java.util.function.BiPredicate<String, String> recorded = (bench, stamp) -> stored.computeIfAbsent(StoreImport.evalOf(bench),
                e -> new java.util.HashSet<>(store.store(e).read().runs().stream().map(r -> r.id()).toList())).contains(stamp);
        List<RunEntry> runs = new ArrayList<>();
        for (Path bench : BenchIndex.dirs(results)) {
            String name = bench.getFileName().toString();
            if (name.startsWith("_")) {
                continue;
            }
            String harness = HARNESS.getOrDefault(name, name);
            boolean folders = BATCH_FOLDER_BENCHES.contains(name);
            Map<String, List<Path>> groups = new LinkedHashMap<>();
            List<Path> singles = new ArrayList<>();
            for (Path d : BenchIndex.dirs(bench)) {
                if (folders) {
                    List<Path> batches = BenchIndex.dirs(d).stream().filter(b -> b.getFileName().toString().startsWith("batch-"))
                            .map(b -> b.resolve("summary.md")).toList();
                    if (!batches.isEmpty()) {
                        groups.put(d.getFileName().toString(), batches);
                    }
                    continue;
                }
                Matcher m = BenchIndex.BATCH_ID.matcher(d.getFileName().toString());
                if (m.matches()) {
                    groups.computeIfAbsent(m.group(1), k -> new ArrayList<>()).add(d.resolve("summary.md"));
                } else if (Files.isRegularFile(d.resolve("summary.md"))) {
                    singles.add(d.resolve("summary.md"));
                }
            }
            for (Map.Entry<String, List<Path>> g : groups.entrySet()) {
                String stamp = g.getKey();
                List<boolean[]> states = g.getValue().stream().map(RunFinder::batchState).toList();
                Integer plan = folders ? null : planned(bench, stamp);
                int expected = Math.max(plan == null ? 0 : plan, g.getValue().size());
                int scored = (int) states.stream().filter(s -> s[0]).count();
                boolean complete = scored == expected;
                runs.add(new RunEntry(name, harness, stamp, true, g.getValue().size(), plan, scored, complete,
                        complete && states.stream().allMatch(s -> s[1]), recorded.test(name, stamp), levels(name, g.getValue())));
            }
            for (Path s : singles) {
                boolean[] st = batchState(s);
                String stamp = s.getParent().getFileName().toString();
                runs.add(new RunEntry(name, harness, stamp, false, 0, null, st[0] ? 1 : 0, st[0], st[1],
                        recorded.test(name, stamp), levels(name, List.of(s))));
            }
        }
        return runs;
    }

    /** The requested levels of a harness-bench run, from the report of its first readable batch; null for other benches. */
    static String levels(String bench, List<Path> summaries) {
        if (!"harness-bench".equals(bench)) {
            return null;
        }
        for (Path s : summaries) {
            try {
                Optional<RunReport> r = RunReport.read(s.getParent());
                if (r.isPresent()) {
                    return SummaryRenderer.levels(r.get().info());
                }
            } catch (UncheckedIOException e) {
                // an unreadable batch: try the next one
            }
        }
        return "base";
    }
}
