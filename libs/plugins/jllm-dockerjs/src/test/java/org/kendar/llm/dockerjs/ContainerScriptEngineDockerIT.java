package org.kendar.llm.dockerjs;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.kendar.llm.harness.sandbox.ContainerExec;
import org.kendar.llm.harness.sandbox.DockerCommandRunner;
import org.kendar.llm.js.JsResult;
import org.kendar.llm.harness.testsupport.docker.DockerEndpoints;
import org.kendar.llm.harness.testsupport.docker.RequiresDocker;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Needs a real Docker daemon and a sandbox image that contains the runner (docker/sandbox): skipped when no Docker daemon answers (DockerEndpoints order)
 * ; the image is built when missing ({@link DockerJsImage}). Not part of the default surefire run (name ends in IT); run with {@code mvn -Pdocker-it -pl libs/plugins/jllm-dockerjs -am verify}.
 */
@RequiresDocker
class ContainerScriptEngineDockerIT {

    private static String container;

    private static boolean docker(String... args) {
        List<String> argv = new ArrayList<>(List.of("docker"));
        argv.addAll(List.of(args));
        try {
            Process p = DockerEndpoints.require().applyTo(new ProcessBuilder(argv)).redirectErrorStream(true).start();
            p.getInputStream().readAllBytes();
            return p.waitFor(60, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    @BeforeAll
    static void start() {
        String image = DockerJsImage.ensure();
        container = "jllm-dockerjs-it-" + System.nanoTime();
        Assumptions.assumeTrue(docker("run", "-d", "--rm", "--network", "none", "--name", container, image, "sleep", "600"),
                "the image could not be started");
    }

    @AfterAll
    static void stop() {
        if (container != null) docker("rm", "-f", container);
    }

    /** The one container of the test, driven with the docker CLI. */
    private static final class CliContainers implements ContainerExec {
        @Override
        public Exec start(String chatId, String image, String user, List<String> command) throws IOException {
            List<String> argv = new ArrayList<>(List.of("docker", "exec", "-i"));
            if (user != null) argv.addAll(List.of("-u", user));
            argv.add(container);
            argv.addAll(command);
            Process p = DockerEndpoints.require().applyTo(new ProcessBuilder(argv)).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            return new Exec() {
                @Override
                public Process process() {
                    return p;
                }

                @Override
                public void close() {
                    p.destroyForcibly();
                }
            };
        }

        @Override
        public DockerCommandRunner.Result run(String chatId, String image, String user, List<String> command, Duration timeout) throws IOException {
            List<String> argv = new ArrayList<>(List.of("docker", "exec"));
            if (user != null) argv.addAll(List.of("-u", user));
            argv.add(container);
            argv.addAll(command);
            try {
                Process p = DockerEndpoints.require().applyTo(new ProcessBuilder(argv)).redirectErrorStream(true).start();
                String out = new String(p.getInputStream().readAllBytes());
                boolean done = p.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
                return new DockerCommandRunner.Result(out, "", done ? p.exitValue() : -1, !done);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException(e);
            }
        }

        @Override
        public void restart(String chatId, String image) throws IOException {
            docker("restart", "-t", "1", container);
        }
    }

    private static ContainerScriptEngine engine() {
        return new ContainerScriptEngine(Fixtures.settings(60, 200, 4), Tuning.defaults(),
                new DockerRunnerLauncher(() -> Optional.of(new CliContainers()), () -> null));
    }

    @Test
    void scriptRunsInTheContainerAndItsToolCallGoesThroughThePolicy() {
        Fixtures.Run run = new Fixtures.Run(Set.of("echo"), 10, (t, a) -> "echoed " + a);
        try (ContainerScriptEngine e = engine()) {
            JsResult r = e.run(run.request("return tools.echo({m: 1});", 30, Fixtures.tools("echo")));
            assertTrue(r.ok(), r.toString());
            assertEquals(1, run.executed.get());
        }
    }

    @Test
    void runawayScriptInTheContainerIsKilled() {
        Fixtures.Run run = new Fixtures.Run(Set.of("echo"), 10, (t, a) -> "x");
        try (ContainerScriptEngine e = engine()) {
            JsResult r = e.run(run.request("while (true) {}", 2, Fixtures.tools("echo")));
            assertEquals(false, r.ok());
        }
    }
}
