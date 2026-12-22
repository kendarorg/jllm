package org.kendar.llm.evalrunner;

import org.kendar.llm.evalrunner.bench.BenchCatalog;
import org.kendar.llm.evalrunner.job.JobManager;

import java.net.URI;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.Arrays;
import java.util.Base64;
import java.util.concurrent.CountDownLatch;

/**
 * jllm eval runner: a local web page that starts the evaluations and benchmarks of {@code eval/} and shows their
 * results. Options: {@code --repo DIR} (default: found from the working folder or the jar), {@code --port N}
 * (default: a free one), {@code --no-browser}.
 */
public final class EvalRunnerMain {

    private static final SecureRandom RANDOM = new SecureRandom();

    private EvalRunnerMain() {
    }

    public static void main(String[] args) throws Exception {
        boolean openBrowser = Arrays.stream(args).noneMatch("--no-browser"::equals);
        String repoArg = option(args, "--repo");
        String portArg = option(args, "--port");
        Path repo = repoArg != null
                ? Path.of(repoArg).toAbsolutePath().normalize()
                : Workspace.find(Path.of(""), runningJar()).orElse(null);
        if (repo == null) {
            System.err.println("The jllm repository was not found from here: start the runner inside it or pass --repo DIR.");
            System.exit(2);
            return;
        }
        int port = portArg == null ? 0 : Integer.parseInt(portArg);
        Workspace workspace = new Workspace(repo);
        RunnerSettings settings = new RunnerSettings(Path.of(System.getProperty("user.home"), ".jllm-eval-runner", "settings.json"));
        JobManager jobs = new JobManager(workspace.logDir(), Clock.systemDefaultZone());
        RunnerApi api = new RunnerApi(workspace, BenchCatalog.load(), settings, jobs, new Checks(workspace), System.getenv(),
                Clock.systemDefaultZone());
        String token = newToken();
        try (RunnerServer server = new RunnerServer(token, port, api)) {
            URI uri = URI.create("http://127.0.0.1:" + server.port() + "/#token=" + token);
            System.out.println("jllm eval runner at " + uri);
            System.out.println("Repository: " + repo);
            System.out.println("Settings: " + settings.file() + " (keys are kept in memory only)");
            System.out.println("Logs: " + workspace.logDir());
            JobManager.Info running = jobs.running() ? jobs.current() : null;
            if (running != null) {
                System.out.println("Running job: " + running.title() + " (" + running.id() + ")");
            }
            System.out.println("Press Ctrl+C to stop the runner (a running job goes on; stop it from the page).");
            if (openBrowser && !BrowserLauncher.open(uri)) {
                System.out.println("Could not open a browser. Open the address above manually.");
            }
            CountDownLatch stop = new CountDownLatch(1);
            Runtime.getRuntime().addShutdownHook(new Thread(stop::countDown));
            stop.await();
        }
    }

    private static String option(String[] args, String name) {
        for (int i = 0; i < args.length - 1; i++) {
            if (name.equals(args[i])) {
                return args[i + 1];
            }
        }
        return null;
    }

    private static Path runningJar() {
        try {
            var source = EvalRunnerMain.class.getProtectionDomain().getCodeSource();
            return source == null ? null : Path.of(source.getLocation().toURI());
        } catch (Exception e) {
            return null;
        }
    }

    private static String newToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
