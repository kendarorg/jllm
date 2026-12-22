package org.kendar.llm.evalrunner.store;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The store of the repository ({@code eval/data}) with its pages ({@code eval/index.md} and the pages under
 * {@code eval/data/<eval>/}): every change rewrites the pages.
 */
public final class StoreService {
    public static final String DATA = "eval/data";
    public static final String MAIN_INDEX = "eval/index.md";
    public static final String JOB_DIR = "eval/results/_runner";
    private static final Pattern JOB_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]*");

    /** What a delete removes; {@code files} are repository-relative, those not on this machine left out. */
    public record DeletePlan(String eval, StoredRun run, int taskLines, List<String> files) {
    }

    /**
     * The outcome of a rebuild of every run of an eval.
     *
     * @param averaged runs without raw output here whose averages were computed again from their task lines
     */
    public record Rebuilt(List<String> rebuilt, List<String> averaged, List<String> skipped) {
    }

    private final Path repo;

    public StoreService(Path repo) {
        this.repo = repo.toAbsolutePath().normalize();
    }

    public Path repo() {
        return repo;
    }

    public Path dataDir() {
        return repo.resolve(DATA);
    }

    public EvalStore store(String eval) {
        return new EvalStore(dataDir(), eval);
    }

    /** Adds or replaces a run, then the pages. True when the run was not there before. */
    public boolean record(StoreImport.Imported run) {
        boolean added = store(run.eval()).put(run.run(), run.tasks());
        pages();
        return added;
    }

    public boolean contains(String eval, String id) {
        return store(eval).run(id).isPresent();
    }

    /** Writes every page; the pages written or removed. */
    public List<Path> pages() {
        return StorePages.write(dataDir(), repo.resolve(MAIN_INDEX));
    }

    public StoredRun setDetail(String eval, String id, boolean on) {
        StoredRun r = store(eval).setDetail(id, on);
        pages();
        return r;
    }

    public StoredRun setNote(String eval, String id, String text) {
        StoredRun r = store(eval).setNote(id, text);
        pages();
        return r;
    }

    /** The run again from its raw output; empty when that is not (all) on this machine. */
    public Optional<StoredRun> rebuild(String eval, String id) {
        StoredRun old = run(eval, id);
        Optional<StoreImport.Imported> again = StoreImport.rebuild(repo, eval, old);
        if (again.isEmpty()) {
            return Optional.empty();
        }
        if (!again.get().run().id().equals(id) || !again.get().eval().equals(eval)) {
            throw new IllegalStateException("raw output of " + eval + " " + id + " holds run " + again.get().eval() + " "
                    + again.get().run().id());
        }
        record(again.get());
        return store(eval).run(id);
    }

    /**
     * Every run of the eval whose raw output is here, again; of the others, the averages are computed again from their
     * task lines when the store has them, and the rest are skipped.
     */
    public Rebuilt rebuildAll(String eval) {
        List<String> done = new ArrayList<>();
        List<String> averaged = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        EvalStore s = store(eval);
        for (StoredRun r : s.read().runs()) {
            Optional<StoreImport.Imported> again = StoreImport.rebuild(repo, eval, r);
            if (again.isPresent() && again.get().run().id().equals(r.id())) {
                s.put(again.get().run(), again.get().tasks());
                done.add(r.id());
                continue;
            }
            List<StoredTask> lines = s.tasks(r);
            if (lines.isEmpty()) {
                skipped.add(r.id());
            } else {
                s.put(r.withTotals(r.totals().withAverages(lines)), lines);
                averaged.add(r.id());
            }
        }
        pages();
        return new Rebuilt(done, averaged, skipped);
    }

    public DeletePlan deletePlan(String eval, String id) {
        StoredRun r = run(eval, id);
        EvalStore s = store(eval);
        List<String> files = new ArrayList<>();
        if (r.detail()) {
            files.add(DATA + "/" + eval + "/runs/" + id + ".md");
        }
        if (r.note() != null) {
            files.add(DATA + "/" + eval + "/notes/" + r.note().n() + ".md");
        }
        Set<String> shared = sharedByOthers(eval, id);
        for (String raw : r.raw()) {
            if (!shared.contains("raw:" + raw) && Files.exists(rawPath(raw))) {
                files.add(raw);
            }
        }
        for (String job : r.jobs()) {
            if (!shared.contains("job:" + job)) {
                jobFiles(job).forEach(p -> files.add(StoreImport.rel(repo, p)));
            }
        }
        return new DeletePlan(eval, r, s.tasks(r).size(), files);
    }

    /**
     * Deletes everything of a run: its lines, its pages, its raw output and the files of the jobs that produced it
     * (raw paths and jobs that another run also lists stay). The pages are rewritten.
     *
     * @return the plan carried out
     */
    public DeletePlan delete(String eval, String id) {
        DeletePlan plan = deletePlan(eval, id);
        store(eval).delete(id);
        for (String f : plan.files()) {
            if (f.startsWith(DATA + "/")) {
                continue; // generated pages: removed by the page writer
            }
            Path p = f.startsWith(JOB_DIR + "/") ? repo.resolve(f).normalize() : rawPath(f);
            deleteTree(p);
        }
        pages();
        return plan;
    }

    private StoredRun run(String eval, String id) {
        return store(eval).run(id).orElseThrow(() -> new IllegalArgumentException("no run " + id + " in " + eval));
    }

    /** The raw paths ({@code raw:...}) and jobs ({@code job:...}) of every other run of every eval. */
    private Set<String> sharedByOthers(String eval, String id) {
        Set<String> out = new HashSet<>();
        for (String e : EvalStore.EVALS) {
            for (StoredRun r : store(e).read().runs()) {
                if (e.equals(eval) && r.id().equals(id)) {
                    continue;
                }
                r.raw().forEach(x -> out.add("raw:" + x));
                r.jobs().forEach(x -> out.add("job:" + x));
            }
        }
        return out;
    }

    /** A raw path of a run; refused unless it is strictly inside one of {@link StoreImport#RAW_ROOTS}. */
    Path rawPath(String raw) {
        Path p = repo.resolve(raw).normalize();
        for (String root : StoreImport.RAW_ROOTS) {
            Path r = repo.resolve(root).normalize();
            if (p.startsWith(r) && !p.equals(r) && !p.startsWith(repo.resolve(JOB_DIR))
                    && !p.getFileName().toString().startsWith("_")) {
                return p;
            }
        }
        throw new IllegalArgumentException("raw path outside " + String.join(", ", StoreImport.RAW_ROOTS) + ": " + raw);
    }

    /** The files {@code <job>.*} of the runner job folder. */
    private List<Path> jobFiles(String job) {
        Path dir = repo.resolve(JOB_DIR);
        if (!JOB_ID.matcher(job).matches() || !Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().startsWith(job + "."))
                    .sorted(Comparator.comparing(p -> p.getFileName().toString())).toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Deletes a file or a folder with everything in it (links are not followed); nothing when it is not there. */
    public static void deleteTree(Path p) {
        if (!Files.exists(p, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try (Stream<Path> s = Files.walk(p)) {
            for (Path x : s.sorted(Comparator.reverseOrder()).toList()) {
                x.toFile().setWritable(true);
                Files.delete(x);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("could not delete " + p + ": " + e.getMessage(), e);
        }
    }
}
