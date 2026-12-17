package org.kendar.llm.evalrunner.driver;

import org.kendar.llm.evalrunner.report.RunInfo;
import org.kendar.llm.evalrunner.report.RunReport;
import org.kendar.llm.evalrunner.report.TaskRow;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * The expected cost of a run, shown in the plan: the mean cost per task trial of the earlier final runs of the same
 * model (the {@code report} of every {@code <bench>/<run>/run.json}: finished, not capped, not fake, with a cost) times
 * the task trials of the run.
 */
final class CostEstimate {

    /** Mean cost per task trial over {@code tasks} earlier task trials. */
    record Mean(double perTask, int tasks) {
    }

    private CostEstimate() {
    }

    /** The mean over the final real runs of {@code model} under {@code benchDir}; empty without any. */
    static Optional<Mean> mean(Path benchDir, String model, String harness) {
        if (!Files.isDirectory(benchDir)) {
            return Optional.empty();
        }
        List<Path> runs;
        try (Stream<Path> s = Files.list(benchDir)) {
            runs = s.filter(Files::isDirectory).filter(p -> !p.getFileName().toString().startsWith("_")).sorted().toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        double total = 0;
        int n = 0;
        for (Path run : runs) {
            Optional<RunReport> report;
            try {
                report = RunReport.read(run);
            } catch (UncheckedIOException e) {
                continue;
            }
            if (report.isEmpty()) {
                continue;
            }
            RunInfo info = report.get().info();
            List<TaskRow> rows = report.get().rows();
            if (!model.equals(info.model()) || !harness.equals(info.harness()) || info.unfinished() != 0 || info.capped() || info.fake() || rows.isEmpty()) {
                continue;
            }
            double cost = rows.stream().mapToDouble(TaskRow::costUsd).sum();
            if (cost > 0) { // cost 0: the run had no PRICE_* set, so it says nothing about the price
                total += cost;
                n += rows.size();
            }
        }
        return n == 0 ? Optional.empty() : Optional.of(new Mean(total / n, n));
    }

    /**
     * One plan line.
     *
     * @param taskTrials the task trials the run will run; null when not known before the start
     */
    static String line(Path benchDir, String model, String harness, boolean fake, Integer taskTrials) {
        if (fake) {
            return "# estimate: none (fake model)";
        }
        Optional<Mean> mean = mean(benchDir, model, harness);
        if (mean.isEmpty()) {
            return "# estimate: no earlier run of this model (" + model + ")";
        }
        Mean m = mean.get();
        String basis = String.format(Locale.ROOT, "%.4f USD per task, mean of %d earlier tasks with %s", m.perTask(), m.tasks(), model);
        if (taskTrials == null) {
            return "# estimate: " + basis + "; the task count is known at the start";
        }
        return String.format(Locale.ROOT, "# estimate: ~%.2f USD for %d task trial(s) (%s)", m.perTask() * taskTrials, taskTrials, basis);
    }

    /**
     * The line of a resume: the unfinished task trials of {@code runs} (folders of {@code benchDir}), priced by the
     * earlier runs of their model; without a total when a run has no report yet.
     */
    static String resume(Path benchDir, List<String> runs) {
        String model = null;
        String harness = null;
        boolean fake = false;
        Integer left = 0;
        for (String run : runs) {
            Optional<RunReport> report;
            try {
                report = RunReport.read(benchDir.resolve(run));
            } catch (UncheckedIOException e) {
                report = Optional.empty();
            }
            if (report.isEmpty()) {
                left = null;
                continue;
            }
            model = report.get().info().model();
            harness = report.get().info().harness();
            fake = report.get().info().fake();
            if (left != null) {
                left += (int) report.get().info().unfinished();
            }
        }
        return model == null ? "# estimate: no report of the run yet" : line(benchDir, model, harness, fake, left);
    }
}
