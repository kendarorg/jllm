package org.kendar.llm.dockerjs;

import java.io.IOException;
import java.time.Duration;

/** Starts runners and kills them by run id. The production one drives {@code docker exec}; tests use a fake. */
public interface RunnerLauncher {

    /**
     * Starts the runner of one run in the chat's container.
     *
     * @throws IOException when there is no container or Docker cannot start it: the run then fails, closed
     */
    RunnerChannel open(String chatId, String runId, int maxLineBytes) throws IOException;

    /** Asks the in-container daemon to kill the process group of the run; true when it answered success. */
    boolean kill(String chatId, String runId, Duration wait);

    /** Last resort when {@link #kill} did not work: restarts the container of the run through Docker. */
    void restartContainer(String chatId, String runId);
}
