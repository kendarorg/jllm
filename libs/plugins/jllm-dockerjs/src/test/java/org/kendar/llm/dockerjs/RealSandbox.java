package org.kendar.llm.dockerjs;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Assumptions;
import org.kendar.llm.harness.HarnessConfig;
import org.kendar.llm.harness.sandbox.ChatDirLayout;
import org.kendar.llm.harness.sandbox.DockerCommandRunner;
import org.kendar.llm.harness.sandbox.ProcessDockerCommandRunner;
import org.kendar.llm.harness.sandbox.RemoteExecSandboxExecutor;
import org.kendar.llm.harness.testsupport.docker.DockerEndpoints;
import org.kendar.llm.harness.tools.FileSystemAgentTools;
import org.kendar.llm.harness.tools.HarnessTool;
import org.kendar.llm.harness.tools.ToolContext;
import org.kendar.llm.harness.permission.PermissionMode;
import org.kendar.llm.js.StandardScriptPolicy;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/**
 * The real sandbox (the web {@link RemoteExecSandboxExecutor} and its container registry) on the Docker daemon of
 * {@link DockerEndpoints}, for the container-engine ITs: containers are created by the registry (hardened profile, so
 * {@code --network none} and the exec tunnel), never by test code. The image is resolved (and built when missing) by {@link DockerJsImage}.
 */
final class RealSandbox implements AutoCloseable {

    private static final ObjectMapper JSON = new ObjectMapper();

    final String user = "it" + Long.toString(System.nanoTime(), 36);
    final RemoteExecSandboxExecutor box;
    final ContainerScriptEngine engine;
    private final DockerCommandRunner docker;

    /**
     * @param scope        {@code chat} or {@code user}
     * @param sandboxImage the image of the sandbox container; null: the test image (with the runner)
     * @param scriptImage  the dedicated image of the scripts, read at each use; null result: the sandbox container
     */
    RealSandbox(Path base, String scope, String sandboxImage, java.util.function.Supplier<String> scriptImage) {
        String image = sandboxImage != null ? sandboxImage : DockerJsImage.ensure();
        ProcessDockerCommandRunner real = new ProcessDockerCommandRunner();
        List<String> ins = DockerEndpoints.require().cliArgs();
        docker = new DockerCommandRunner() {
            private List<String> wrap(List<String> argv) {
                List<String> a = new ArrayList<>();
                a.add(argv.get(0));
                a.addAll(ins);
                a.addAll(argv.subList(1, argv.size()));
                return a;
            }

            @Override
            public Result run(List<String> argv, Duration timeout) throws IOException, InterruptedException {
                return real.run(wrap(argv), timeout);
            }

            @Override
            public Process start(List<String> argv) throws IOException {
                return real.start(wrap(argv));
            }
        };
        HarnessConfig config = HarnessConfig.defaults().withDockerImage(image).withDockerProfile("hardened")
                .withDockerScope(scope);
        box = new RemoteExecSandboxExecutor(config, docker, null, new ChatDirLayout(base),
                RemoteExecSandboxExecutor.Kind.WEB, base, chat -> user, null, null, null);
        try {
            Assumptions.assumeTrue(box.execute("probe", "true", Duration.ofSeconds(120)).exitCode() == 0,
                    "the sandbox container could not be started from " + image);
        } catch (RuntimeException e) {
            Assumptions.abort("the sandbox container could not be started: " + e.getMessage());
        }
        engine = new ContainerScriptEngine(Fixtures.settings(60, 200, 4), Tuning.defaults(),
                new DockerRunnerLauncher(() -> Optional.of(box), scriptImage));
    }

    /** Whether the daemon in use has the image locally. */
    static boolean hasImage(String image) {
        try {
            Process p = DockerEndpoints.require().applyTo(new ProcessBuilder("docker", "image", "inspect", image))
                    .redirectErrorStream(true).start();
            p.getInputStream().readAllBytes();
            return p.waitFor(60, java.util.concurrent.TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** Output of a docker command of the daemon in use; null when it failed. */
    String docker(String... args) {
        List<String> argv = new ArrayList<>(List.of("docker"));
        argv.addAll(List.of(args));
        try {
            DockerCommandRunner.Result r = docker.run(argv, Duration.ofSeconds(120));
            return r.exitCode() == 0 ? r.stdout() : null;
        } catch (IOException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    /** The names of the containers the registry made for this test's user. */
    List<String> containers() {
        String out = docker("ps", "-a", "--filter", "label=jllm.user=" + user, "--format", "{{.Names}}");
        List<String> names = new ArrayList<>();
        if (out != null) for (String n : out.split("\\R")) if (!n.isBlank()) names.add(n.strip());
        return names;
    }

    /** The file tools of the sandbox as a script's tool invoker: each call runs in the root of {@code chat}. */
    StandardScriptPolicy.ToolInvoker fileTools(String chat, Map<String, StandardScriptPolicy.ToolInvoker> others) {
        Map<String, HarnessTool> tools = new java.util.HashMap<>();
        for (HarnessTool t : new FileSystemAgentTools().tools()) tools.put(t.name(), t);
        return (tool, argsJson) -> {
            StandardScriptPolicy.ToolInvoker other = others.get(tool);
            if (other != null) return other.invoke(tool, argsJson);
            try {
                ToolContext c = new ToolContext(chat, box.workDir(chat), box.scratchDir(chat, "main"), false, null,
                        PermissionMode.DEFAULT, null, box.files(chat, "main"));
                JsonNode in = JSON.readTree(argsJson);
                return tools.get(tool).execute(c, in);
            } catch (Exception e) { // the message is what the script sees
                throw new RuntimeException(e.getMessage() == null ? e.toString() : e.getMessage(), e);
            }
        };
    }

    static List<HarnessTool> fileToolDefinitions(String... names) {
        List<String> wanted = List.of(names);
        List<HarnessTool> l = new ArrayList<>();
        for (HarnessTool t : new FileSystemAgentTools().tools()) if (wanted.contains(t.name())) l.add(t);
        return l;
    }

    @Override
    public void close() {
        engine.close();
        for (String n : containers()) {
            docker("rm", "-f", "-v", n);
            docker("network", "rm", n);
        }
        docker("volume", "rm", "-f", "jllm-" + user);
    }
}
