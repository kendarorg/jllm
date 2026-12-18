package org.kendar.llm.evalrunner.job;

import java.util.List;
import java.util.Map;

/**
 * What a job worker runs, written as {@code <id>.job.json} in the log folder. No secret is in it: the keys reach the
 * worker only through its environment.
 *
 * @param kind      {@code bench}: the driver of {@code bench} with {@code values}; {@code exec}: {@code command};
 *                  {@code step}: the {@link JobManager.Step} class {@code command[0]} with the rest as its arguments
 * @param repo      the repository root
 * @param workdir   shown in the job record
 * @param startedAt the start, also the clock of the driver (run stamps match the plan shown)
 */
public record JobFile(String id, String kind, String bench, String title, String display, String repo, String workdir,
                      Map<String, String> values, List<String> command, long startedAt) {

    public JobFile {
        values = values == null ? Map.of() : Map.copyOf(values);
        command = command == null ? List.of() : List.copyOf(command);
    }

    public JobFile withId(String newId, long start) {
        return new JobFile(newId, kind, bench, title, display, repo, workdir, values, command, start);
    }
}
