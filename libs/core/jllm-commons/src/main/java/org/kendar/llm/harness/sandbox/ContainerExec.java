package org.kendar.llm.harness.sandbox;

import java.io.IOException;
import java.time.Duration;
import java.util.List;

/**
 * Raw process access to the container of a chat, for plugins that run their own program in it (the container script
 * engine of {@code run_js}). Published in the host's service registry when the sandbox is container based. Every method
 * starts the container when it is not running, and fails with an {@link IOException} when there is none (Docker
 * unavailable, or the chat uses the local fallback): a caller must fail closed, never run the program on the host.
 * <p>
 * {@code image}: null is the chat's own sandbox container. A value is a <b>dedicated</b> container started from that
 * image for the same chat (scope {@code chat}) or the same user (scope {@code user}), by the same registry, so with
 * the same profile (hardened: no network unless granted, read-only root, no capabilities, seccomp), limits and docker
 * host as the sandbox container. It has its own name and lifecycle and no workspace content: it never receives the
 * workspace, backups or file tools of the chat. If the image is not available or cannot be started the call fails, it
 * never falls back to the chat's container.
 */
public interface ContainerExec {

    /** A started {@code docker exec -i} process; closing it kills the local process and releases the container. */
    interface Exec extends AutoCloseable {
        /** stdin and stdout are the program's; stderr is discarded. */
        Process process();

        @Override
        void close();
    }

    /**
     * Starts {@code docker exec -i [-u user] <container> command...}. Arguments travel in argv: never put data in them.
     *
     * @param image the dedicated image, null for the chat's container
     * @param user  the container user, null for the container's default
     */
    Exec start(String chatId, String image, String user, List<String> command) throws IOException;

    /**
     * Runs {@code docker exec [-u user] <container> command...} to its end, without stdin.
     *
     * @param image the dedicated image, null for the chat's container
     * @param user  the container user, null for the container's default
     */
    DockerCommandRunner.Result run(String chatId, String image, String user, List<String> command, Duration timeout)
            throws IOException;

    /**
     * Restarts the container through Docker: the last resort to stop a program nothing else could stop.
     *
     * @param image the dedicated image, null for the chat's container
     */
    void restart(String chatId, String image) throws IOException;
}
