package org.kendar.llm.evalrunner.driver;

import org.kendar.llm.evalrunner.DockerHost;
import org.kendar.llm.evalrunner.Workspace;
import org.kendar.llm.evalrunner.bench.Bench;
import org.kendar.llm.evalrunner.bench.CommandBuilder;
import org.kendar.llm.evalrunner.job.JobManager;

import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;

/**
 * Turns the checked form values of a bench into a job: the plan shown before the start, and the steps. Checks that
 * need no process (missing keys, missing required settings) fail here, so the page shows them before a start.
 */
public interface Driver {

    /**
     * @param workspace the repository
     * @param env       the environment of the job's commands (the runner's, the Environment page, JAVA_HOME, ...)
     * @param clock     for the run stamps
     * @param ids       the instance ids of a dataset
     * @param docker    the docker daemon the steps use, chosen from an environment
     */
    record Context(Workspace workspace, Map<String, String> env, Clock clock, Ids ids, Docker docker) {

        /** The context of the real runner: dataset ids from Hugging Face, cached under eval/results/_cache; the daemon of {@link DockerHost}. */
        public static Context of(Workspace workspace, Map<String, String> env, Clock clock) {
            org.kendar.llm.evalrunner.report.DatasetIds dataset =
                    new org.kendar.llm.evalrunner.report.DatasetIds(workspace.resolve("eval/results"));
            return new Context(workspace, env, clock, (d, s, limit) -> dataset.ids(d, s, limit), DockerHost::select);
        }

        public Path results() {
            return workspace.resolve("eval/results");
        }
    }

    /** The docker daemon for an environment; {@link DockerHost.NotReachable} when none answers. */
    @FunctionalInterface
    interface Docker {
        DockerHost.Selection select(Map<String, String> env);
    }

    /** The instance ids of a dataset split, sorted; the first {@code limit} when not null. */
    @FunctionalInterface
    interface Ids {
        List<String> ids(String dataset, String split, Integer limit) throws Exception;
    }

    /**
     * @param display  the commands the job runs, as text
     * @param extraEnv variables the job adds to the environment of its commands (shown by name in the plan)
     */
    record Plan(String display, Map<String, String> extraEnv, JobManager.JobScript script) {
    }

    Plan plan(Bench bench, CommandBuilder.Command command, Context context);
}
