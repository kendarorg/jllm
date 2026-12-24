package org.kendar.llm.evalrunner.agent;

import com.fasterxml.jackson.databind.JsonNode;
import org.kendar.llm.evalrunner.docker.Container;
import org.kendar.llm.evalrunner.docker.ContainerError;
import org.kendar.llm.evalrunner.docker.Exec;
import org.kendar.llm.evalrunner.docker.Jre;
import org.kendar.llm.evalrunner.docker.Tar;
import org.kendar.llm.evalrunner.report.PyFmt;
import org.kendar.llm.evalrunner.run.JllmResult;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One agent run in a started container whose workspace is in place, the same for every bench: jllm, opencode or
 * mini-SWE-agent ({@link Agents}) as user 1000, behind the trial's model proxy ({@link ModelProxy}, which applies the
 * run's {@link Tuning} and counts calls and tokens the same way for every agent; none for a fake run). Writes into the
 * output folder {@code cli-output.txt}, the agent's own record ({@code jllm-result.json}, {@code opencode-events.jsonl}
 * or {@code mini-traj.json}) and the proxy's {@code proxy-summary.json} and {@code proxy-calls.jsonl}.
 */
public final class AgentRun {

    public static final List<String> AGENTS = List.of("jllm", "opencode", "mini");

    /**
     * What is shared by the agent runs of a run.
     *
     * @param agent            jllm, opencode or mini
     * @param jar              jllm-cli (jllm)
     * @param settings         the jllm settings file (jllm)
     * @param jre              the JRE of jllm (jllm)
     * @param opencode         the opencode release archive (opencode)
     * @param keys             name to value, from the runner's environment; never written anywhere
     * @param fake             no model: jllm's fake provider, no proxy
     * @param pricing          USD per million tokens (input, output, cache-read, cache-write)
     * @param systemPromptFile appended to jllm's system prompt (host path), else null
     */
    public record Setup(String agent, Path jar, Path settings, Jre jre, Path opencode, Map<String, String> keys, String provider,
                        String model, String baseUrl, Tuning tuning, String xmx, boolean fake, Map<String, Double> pricing,
                        Path systemPromptFile) {

        /** The base URL the agent talks to: the trial's model proxy. */
        String agentUrl() {
            return fake ? "http://127.0.0.1:" + ModelProxy.PORT : ModelProxy.harnessUrl(ModelProxy.upstream(provider, baseUrl));
        }
    }

    /**
     * Where the agent runs in the container.
     *
     * @param workdir    the workspace
     * @param owned      folders given to user 1000 with the workspace (the workspace included)
     * @param python     the Python that runs the proxy
     * @param miniBundle the mini bundle ({@link Agents#ensureMiniBundle}) extracted into {@code /mini} before the agent
     *                   (it also brings {@link Agents#BUNDLE_PYTHON}), else null: the image's own {@code mini} and Python
     * @param path       the PATH of the commands the agent runs
     */
    public record Place(String workdir, List<String> owned, String python, Path miniBundle, String path) {
        String mini() {
            return miniBundle != null ? Agents.BUNDLE_MINI : "mini";
        }
    }

    /**
     * @param cli     the agent's result (outcome, turns and usage as it reports them)
     * @param stderr  the agent's error output
     * @param proxy   the proxy's summary; null for a fake run
     * @param error   a proxy whose call log does not match what it forwarded, else null
     * @param agentMs how long the agent worked, timed here the same way for every agent
     */
    public record Outcome(JllmResult cli, String stderr, JsonNode proxy, String error, long agentMs) {
    }

    private AgentRun() {
    }

    /** Runs the agent; a setup failure throws {@link ContainerError} or {@link IOException}. */
    public static Outcome run(Setup s, Place p, Container c, String prompt, int timeout, Path outDir) throws IOException {
        Files.createDirectories(outDir);
        if (p.miniBundle() != null) {
            Agents.installMiniBundle(c, p.miniBundle());
        }
        List<String> owned = new ArrayList<>(p.owned());
        owned.addAll(List.of("/jllm/out", "/jllm/home"));
        Tar tar = new Tar().dir("jllm").dir("jllm/out").dir("jllm/home");
        switch (s.agent()) {
            case "opencode" -> {
                c.put(tar.dir("opencode").dir("opencode/home").file("opencode/prompt.txt", prompt.getBytes(StandardCharsets.UTF_8)));
                Agents.installOpencode(c, s.opencode());
                owned.add(Agents.OC_DIR);
            }
            case "mini" -> {
                c.put(tar.dir("mini").dir("mini/home").dir("mini/home/cfg").file("mini/task.txt", prompt.getBytes(StandardCharsets.UTF_8)));
                owned.add(Agents.MINI_HOME);
                owned.add(Agents.MINI_PROMPT);
            }
            default -> {
                tar.file("jllm/jllm-cli.jar", s.jar()).file("jllm/settings.json", s.settings())
                        .file("jllm/prompt.txt", prompt.getBytes(StandardCharsets.UTF_8));
                if (s.systemPromptFile() != null) {
                    tar.file("jllm/system-prompt.md", s.systemPromptFile());
                }
                s.jre().addTo(tar, "jllm");
                c.put(tar);
                s.jre().install(c, "jllm");
            }
        }
        own(c, owned);
        if (!s.fake()) {
            ModelProxy.start(c, p.python(), ModelProxy.upstream(s.provider(), s.baseUrl()), s.tuning());
        }
        long t0 = System.nanoTime();
        Exec ex = switch (s.agent()) {
            case "opencode" -> c.sh(Agents.opencodeCommand(model(s), p.workdir()),
                    Agents.opencodeEnv(Agents.opencodeConfig(s.provider(), model(s), s.agentUrl(), s.tuning()), s.keys(), p.path()),
                    Duration.ofSeconds(timeout + 90L), p.workdir(), "1000");
            case "mini" -> c.sh(Agents.miniCommand(p.mini(), s.provider(), model(s), s.agentUrl(), s.tuning()),
                    Agents.miniEnv(s.provider(), s.keys(), p.path()), Duration.ofSeconds(timeout + 90L), p.workdir(), "1000");
            default -> c.sh(jllmScript(s, p, timeout), jllmEnv(s, p), Duration.ofSeconds(timeout + 90L), p.workdir(), "1000");
        };
        long agentMs = (System.nanoTime() - t0) / 1_000_000L;
        if (ex.rc() == null) {
            c.sh("pkill -f " + switch (s.agent()) {
                case "opencode" -> "/opencode/opencode";
                case "mini" -> "bin/mini";
                default -> "jllm-cli.jar";
            } + "; true", Duration.ofSeconds(30));
        }
        JllmResult cli = switch (s.agent()) {
            case "opencode" -> {
                String events = text(c.read(Agents.OC_EVENTS));
                Files.writeString(outDir.resolve("opencode-events.jsonl"), events, StandardCharsets.UTF_8);
                yield tokensResult(ex, Agents.parseEvents(events));
            }
            case "mini" -> {
                String traj = text(c.read(Agents.MINI_TRAJ));
                Files.writeString(outDir.resolve("mini-traj.json"), traj, StandardCharsets.UTF_8);
                yield tokensResult(ex, Agents.parseTraj(traj));
            }
            default -> {
                byte[] raw = c.read("/jllm/out/result.json");
                if (raw != null) {
                    Files.write(outDir.resolve("jllm-result.json"), raw);
                }
                yield JllmResult.read(outDir.resolve("jllm-result.json"));
            }
        };
        Files.writeString(outDir.resolve("cli-output.txt"), ex.out() + "\n--- stderr ---\n" + ex.err(), StandardCharsets.UTF_8);
        if (ex.rc() == null && JllmResult.MISSING.equals(cli.outcome())) {
            cli = JllmResult.of("timeout", "hard timeout");
        } else if (!cli.completed() && cli.error() == null && ex.rc() != null && ex.rc() != 0) {
            cli = cli.withOutcome(cli.outcome(), JllmResult.exitCodeMeaning(ex.rc()));
        }
        JsonNode proxy = null;
        String error = null;
        if (!s.fake()) {
            proxy = ModelProxy.collect(c, p.python(), outDir);
            error = ModelProxy.mismatch(proxy, Files.readString(outDir.resolve("proxy-calls.jsonl")));
        }
        return new Outcome(cli, ex.err(), proxy, error, agentMs);
    }

    /** The agent's result with what the runner measured itself: its time and, with a proxy, turns, tokens and cost. */
    public static JllmResult measured(JllmResult c, long agentMs, JsonNode p, Map<String, Double> pricing) {
        if (p == null) {
            return new JllmResult(c.outcome(), c.chatId(), c.turns(), agentMs, c.usage(), c.costUsd(), c.denied(), c.deniedCount(),
                    c.error());
        }
        JllmResult.Usage u = new JllmResult.Usage(p.path("input").asLong(0), p.path("output").asLong(0), p.path("cache_read").asLong(0),
                p.path("cache_write").asLong(0), p.path("thinking").asLong(0));
        double cost = pricing.isEmpty() ? c.costUsd() : (u.input() * pricing.getOrDefault("input", 0.0)
                + u.output() * pricing.getOrDefault("output", 0.0) + u.cacheRead() * pricing.getOrDefault("cache-read", 0.0)
                + u.cacheCreation() * pricing.getOrDefault("cache-write", 0.0)) / 1_000_000.0;
        return new JllmResult(c.outcome(), c.chatId(), p.path("calls").asLong(0), agentMs, u, cost, c.denied(), c.deniedCount(),
                c.error());
    }

    /** The first of the proxy's token sources with calls ({@code reported}, {@code counted}, {@code estimated}), else null. */
    public static String tokenSource(JsonNode proxy) {
        if (proxy == null) {
            return null;
        }
        for (String s : List.of("estimated", "counted", "reported")) {
            if (proxy.path("sources").path(s).asLong(0) > 0) {
                return s;
            }
        }
        return null;
    }

    private static String model(Setup s) {
        return s.model() == null ? "" : s.model();
    }

    private static void own(Container c, List<String> dirs) {
        String list = String.join(" ", dirs.stream().map(Container::quote).toList());
        Exec r = c.sh("chmod -R a+rwX " + list + " && chown -R 1000:1000 " + list, Duration.ofMinutes(5));
        if (r.rc() == null || r.rc() != 0) {
            String err = PyFmt.strip(r.err());
            throw new ContainerError("prepare failed: " + err.substring(0, Math.min(300, err.length())));
        }
    }

    static List<String> jllmArgs(Setup s, String workdir, int timeout) {
        List<String> args = new ArrayList<>(List.of("--trust-project", "--mode", "auto", "--sandbox", "none", "--workdir", workdir,
                "--settings", "/jllm/settings.json", "--max-turns", Integer.toString(s.tuning().maxTurns()), "--timeout",
                Integer.toString(timeout), "--json-result", "/jllm/out/result.json"));
        if (s.fake()) {
            args.addAll(List.of("--provider", "fake"));
        } else {
            args.addAll(List.of("--provider", s.provider() == null ? "" : s.provider(), "--model", model(s)));
            args.addAll(List.of("--base-url", s.agentUrl(), "--thinking", s.tuning().thinking(),
                    "--max-tokens", Integer.toString(s.tuning().maxOutput()), "--context-tokens", Integer.toString(s.tuning().context()),
                    "--temperature", PyFmt.floatRepr(s.tuning().temperature())));
        }
        if (s.systemPromptFile() != null) {
            args.addAll(List.of("--system-prompt-file", "/jllm/system-prompt.md"));
        }
        s.pricing().forEach((k, v) -> args.addAll(List.of("--pricing." + k + "-per-million", PyFmt.floatRepr(v))));
        return args;
    }

    /**
     * The CLI call. The prompt is read from {@code /jllm/prompt.txt} into one argument (exactly, a final newline
     * included), so it never passes through the docker command line.
     */
    static String jllmScript(Setup s, Place p, int timeout) {
        List<String> cmd = new ArrayList<>(List.of("/jllm/jre/bin/java", "-Xmx" + s.xmx(), "-Djllm.home=/jllm/home",
                "-Duser.home=/jllm/home", "-jar", "/jllm/jllm-cli.jar"));
        cmd.addAll(jllmArgs(s, p.workdir(), timeout));
        return "p=\"$(cat /jllm/prompt.txt; printf x)\"; p=\"${p%x}\"; exec " + Container.join(cmd) + " --prompt \"$p\"";
    }

    static Map<String, String> jllmEnv(Setup s, Place p) {
        Map<String, String> env = new LinkedHashMap<>(s.keys());
        env.put("HOME", "/jllm/home");
        env.put("LANG", "C.UTF-8");
        env.put("PYTHONDONTWRITEBYTECODE", "1");
        env.put("GIT_TERMINAL_PROMPT", "0");
        env.put("GIT_CONFIG_GLOBAL", "/jllm/home/gitconfig");
        env.put("PATH", p.path());
        return env;
    }

    /** The result of an agent that writes no result file: outcome from the exit code, usage from its events or trajectory. */
    static JllmResult tokensResult(Exec ex, com.fasterxml.jackson.databind.node.ObjectNode tok) {
        String outcome = ex.rc() == null ? JllmResult.MISSING : ex.rc() == 0 ? "completed" : "exit_" + ex.rc();
        return new JllmResult(outcome, null, tok.path("steps").asLong(0), 0, new JllmResult.Usage(tok.path("input").asLong(0),
                tok.path("output").asLong(0), tok.path("cache_read").asLong(0), tok.path("cache_creation").asLong(0),
                tok.path("reasoning").asLong(0)), 0.0, List.of(), 0, null);
    }

    private static String text(byte[] b) {
        return b == null ? "" : new String(b, StandardCharsets.UTF_8);
    }
}
