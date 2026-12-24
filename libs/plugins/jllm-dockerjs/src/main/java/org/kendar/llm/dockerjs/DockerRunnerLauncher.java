package org.kendar.llm.dockerjs;

import org.kendar.llm.harness.sandbox.ContainerExec;
import org.kendar.llm.harness.sandbox.DockerCommandRunner;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Starts the runner in a container through the sandbox: {@code docker exec -i -u jsrunner <container>
 * /opt/jllm/jsrunner/jsrun}, kills it with {@code docker exec -u jsrunner <container> /opt/jllm/jsrunner/jskill <runId>}.
 * Nothing but the program path and the run id is ever in argv.
 * <p>
 * The container is the chat's sandbox container, or, when an image is set ({@code image} returns it), a dedicated
 * container of the same scope started from that image by the sandbox's registry (same hardening). With an image set,
 * every failure (image missing, container not startable, no {@code jsrun}/{@code jskill} in it) is an error: the
 * scripts never run in the sandbox container nor anywhere else instead.
 */
final class DockerRunnerLauncher implements RunnerLauncher {

    static final String RUN_USER = "jsrunner";
    static final String RUN_COMMAND = "/opt/jllm/jsrunner/jsrun";
    static final String KILL_COMMAND = "/opt/jllm/jsrunner/jskill";
    private static final List<String> PROBE = List.of("sh", "-c", "test -x " + RUN_COMMAND + " && test -x " + KILL_COMMAND);

    private static final Logger LOG = LoggerFactory.getLogger(DockerRunnerLauncher.class);

    private final Supplier<Optional<ContainerExec>> containers;
    private final Supplier<String> image;
    /** Images checked to have the programs (a reference names the same content for as long as the container lives). */
    private final Set<String> verified = ConcurrentHashMap.newKeySet();

    /**
     * The image each running script was started in (empty: the chat's container): the setting may change meanwhile, and a
     * kill must reach the container the script is in.
     */
    private final Map<String, Optional<String>> running = new ConcurrentHashMap<>();

    /** @param image the dedicated image, read at each use; null or blank: the chat's sandbox container */
    DockerRunnerLauncher(Supplier<Optional<ContainerExec>> containers, Supplier<String> image) {
        this.containers = containers;
        this.image = image;
    }

    private ContainerExec containers() throws IOException {
        return containers.get().orElseThrow(() -> new IOException(
                "There is no container sandbox: run_js with the container strategy needs the Docker sandbox"));
    }

    /** The dedicated image, or null for the chat's container. */
    private String image() throws IOException {
        String i;
        try {
            i = image.get();
        } catch (RuntimeException e) { // a setting that is not valid: no container at all
            throw new IOException(e.getMessage() == null ? e.toString() : e.getMessage(), e);
        }
        return i == null || i.isBlank() ? null : i.strip();
    }

    /** Fails unless the dedicated image has the runner programs; checked once per image. */
    private void verify(ContainerExec c, String chatId, String image) throws IOException {
        if (verified.contains(image)) return;
        DockerCommandRunner.Result r;
        try {
            r = c.run(chatId, image, RUN_USER, PROBE, Duration.ofSeconds(30));
        } catch (IOException e) {
            throw new IOException("The script image '" + image + "' could not be started: " + e.getMessage(), e);
        }
        if (r.timedOut() || r.exitCode() != 0) {
            throw new IOException("The script image '" + image + "' does not provide " + RUN_COMMAND + " and "
                    + KILL_COMMAND + " (or not for the user " + RUN_USER + "): build it from docker/sandbox/jsrunner");
        }
        verified.add(image);
    }

    @Override
    public RunnerChannel open(String chatId, String runId, int maxLineBytes) throws IOException {
        if (chatId == null) throw new IOException("A script of the container strategy needs a chat");
        ContainerExec c = containers();
        String img = image();
        if (img != null) verify(c, chatId, img);
        ContainerExec.Exec exec = c.start(chatId, img, RUN_USER, List.of(RUN_COMMAND));
        running.put(runId, Optional.ofNullable(img));
        return new ProcessChannel(exec.process(), maxLineBytes, () -> {
            running.remove(runId);
            exec.close();
        });
    }

    /** The image the run was started in; the one in force for a run that is over. */
    private String imageOf(String runId) throws IOException {
        Optional<String> started = running.get(runId);
        return started != null ? started.orElse(null) : image();
    }

    @Override
    public boolean kill(String chatId, String runId, Duration wait) {
        try {
            var r = containers().run(chatId, imageOf(runId), RUN_USER, List.of(KILL_COMMAND, runId), wait);
            return !r.timedOut() && r.exitCode() == 0;
        } catch (IOException e) {
            LOG.warn("Could not ask the container to kill run {}: {}", runId, e.getMessage());
            return false;
        }
    }

    @Override
    public void restartContainer(String chatId, String runId) {
        try {
            containers().restart(chatId, imageOf(runId));
        } catch (IOException e) {
            LOG.warn("Could not restart the container of chat {}: {}", chatId, e.getMessage());
        }
    }
}
