package org.kendar.llm.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.kendar.llm.harness.AgentHarness;
import org.kendar.llm.harness.AgentHarnessBuilder;
import org.kendar.llm.harness.HarnessConfig;
import org.kendar.llm.harness.agent.AgentEvent;
import org.kendar.llm.harness.commands.SlashCommands;
import org.kendar.llm.harness.context.mnemonic.FileMnemonicStore;
import org.kendar.llm.harness.llm.Usage;
import org.kendar.llm.harness.permission.PermissionMode;
import org.kendar.llm.harness.sandbox.CwdLayout;
import org.kendar.llm.harness.session.ChatSessionData;
import org.kendar.llm.harness.session.FileChatSessionStore;
import org.kendar.llm.harness.session.FileHistorySubAgentRunLog;
import org.kendar.llm.harness.session.HistoryRootLock;
import org.kendar.llm.harness.session.InMemorySubAgentRunLog;
import org.kendar.llm.harness.settings.HarnessConfigMapper;
import org.kendar.llm.harness.settings.HarnessSettings;
import org.kendar.llm.harness.settings.HarnessSettingsLoader;
import org.kendar.llm.harness.settings.ProjectTrustFilter;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Command line front end: an interactive chat (or a single {@code --prompt}) over the standard tools.
 *
 * <pre>
 * java -cp ... org.kendar.llm.harness.Main [--provider anthropic|openai|openaiGpt62|gemini|grok|qwen|llamacpp|ollama|fake] [--model M]
 *     [--base-url U] [--api-key K] [--mode plan|edit|auto] [--workdir DIR] [--prompt TEXT]
 *     [--settings FILE] [--system-prompt TEXT] [--system-prompt-file FILE] [--system-prompt-replace FILE] [--max-turns N] [--context-tokens TOKENS]
 *     [--search-api-key BRAVE_KEY] [--context-strategy compaction|mnemonic|scope] [--max-tokens TOKENS] [--small-model]
 *     [--resume prompt|no|CHAT_ID] [--timeout SECONDS] [--json-result FILE] [--sandbox local|docker|none]
 * </pre>
 * With {@code --prompt} the process exits with the code of the run's outcome ({@link RunReport#exitCode(String)}),
 * asks no approval (each is refused) and writes the {@code --json-result} file, also on failure.
 * {@code --temperature} is the sampling temperature of the run's model calls (0 to 2);
 * {@code --max-tokens} is the output limit of one model response (default 32000);
 * {@code --context-tokens} the window. {@code --small-model} (no value) adds the stricter small-model rules to the
 * system prompt, like settings {@code "smallModel": true}.
 * The API key defaults to ANTHROPIC_API_KEY / OPENAI_API_KEY / QWEN_API_KEY; {@code --api-key ASK_TOKEN} asks for it
 * on startup, before the chat begins (hidden when run in a terminal).
 * web_search needs a Brave Search key: --search-api-key or BRAVE_API_KEY. Interactive commands: see /help;
 * Ctrl+C cancels the run. A line typed while a run is active steers it;
 * {@code /followup <text>} queues a message for when the agent would finish.
 */
public final class Main {

    private static final AgentEvent END = new AgentEvent(-1, "end", null);
    /** {@code --api-key} value that makes the CLI ask for the key instead of taking it from the command line. */
    static final String ASK_TOKEN = "ASK_TOKEN";
    /** Default output limit of one response, all providers. */


    /** The JLine terminal, null when stdin/stdout is not a terminal (plain output and input). */
    private static Term term;
    private static Renderer renderer;
    private static volatile boolean running;
    /** A run_js call of the model is in flight: stopping the run asks how to stop the script. */
    private static volatile boolean scriptRunning;
    private static volatile boolean stopPending;
    private static volatile long stopAsked;
    private static final long STOP_ANSWER_MILLIS = 30_000;
    private static volatile long runStart;
    private static volatile long lastInterrupt;
    /** Ctrl+C presses in a row, each within two seconds of the one before. */
    private static int interrupts;
    private static long lastPress;

    private Main() {
    }

    private static void say(String s) {
        if (term != null) term.println(s);
        else System.out.println(s);
    }

    private static void sayErr(String s) {
        if (term != null) term.println(s);
        else System.err.println(s);
    }

    /** Registers the cleanup run when the process ends; tests replace it to run the cleanup themselves. */
    static java.util.function.Consumer<Runnable> atExit = r -> Runtime.getRuntime().addShutdownHook(new Thread(r));

    /** Opens the terminal for the command names and the history file (null: plain input); tests replace it. */
    static java.util.function.BiFunction<Map<String, String>, Path, Term> terminal = Term::open;

    public static void main(String[] argv) {
        org.kendar.llm.commons.ForceQuit.install();
        org.kendar.llm.commons.ForceQuit.exit(exitCode(argv));
    }

    /** How long a run cancelled by {@code --timeout} may take to stop before the CLI stops waiting for it. */
    static long timeoutGraceMillis = 30_000;

    /**
     * Runs the session and maps its end to the process exit code: the outcome of a {@code --prompt} run (see
     * {@link RunReport#exitCode(String)}), 64 for a usage error, 1 for any other failure. A failure before or outside
     * the run still writes the {@code --json-result} file.
     */
    static int exitCode(String[] argv) {
        long start = System.currentTimeMillis();
        int code;
        String message;
        try {
            return run(argv, start);
        } catch (IllegalArgumentException e) { // bad flags or values, NumberFormatException included
            code = RunReport.EXIT_USAGE;
            message = String.valueOf(e.getMessage());
            System.err.println("error: " + message + " (use --help)");
        } catch (Exception e) { // boundary: process top level: any failure ends the process with exit code 1
            code = RunReport.EXIT_FAILED;
            message = String.valueOf(e.getMessage());
            System.err.println("error: " + e);
        }
        String file = CliArgs.rawValue(argv, "json-result");
        if (file != null) {
            RunReport report = new RunReport(new ObjectMapper(), start, 0);
            report.fail(message);
            try {
                report.write(Path.of(file), Usage.ZERO);
            } catch (IOException | RuntimeException e) { // boundary: the exit code still tells the failure
                System.err.println("error: cannot write " + file + ": " + e.getMessage());
            }
        }
        return code;
    }

    /**
     * The whole command line session; returns when it ends (main then exits the process).
     *
     * @param start when the process started, for the duration of a {@code --prompt} run
     * @return the exit code: that of the {@code --prompt} outcome, 0 otherwise
     */
    static int run(String[] argv, long start) throws Exception {
        Map<String, String> a = CliArgs.parse(argv);
        if (a.containsKey("help")) {
            System.out.println(CliArgs.USAGE);
            return 0;
        }
        CliArgs.checkHeadless(a);
        boolean unconfined = SettingsOverrides.unconfined(a);
        if (ASK_TOKEN.equals(a.get("api-key"))) {
            String key = askToken();
            if (key.isEmpty()) throw new IllegalArgumentException("No API key given");
            a.put("api-key", key);
        }
        ObjectMapper mapper = new ObjectMapper();
        Path projectDir = Path.of(a.getOrDefault("workdir", "")).toAbsolutePath().normalize();
        // nobody can answer with --prompt, piped input or a CI environment
        boolean canAsk = !Attendance.unattended(a);
        boolean skipPermissions = CliArgs.skipPermissions(a);
        var trust = org.kendar.llm.harness.settings.FileFolderTrust.user();
        // before anything of the folder is read: its .jllm, instruction files, MCP servers, hooks, git
        Path explicitSettings = a.containsKey("settings") ? Path.of(a.get("settings")) : null;
        HarnessSettings user = HarnessSettingsLoader.loadLayered(
                FileConfigProvider.userOnly(explicitSettings, mapper).settings(),
                null, System::getenv, null, trust, w -> { }, new org.kendar.llm.harness.safety.ContentWarnings());
        if (!FolderTrustGate.allow(projectDir, a, user.trustedProjects(), trust, canAsk, Main::askYesNo,
                w -> System.err.println("warning: " + w))) {
            return RunReport.EXIT_FAILED;
        }
        boolean projectSystem = FolderTrustGate.projectSystemPrompt(projectDir, trust, canAsk, Main::askYesNo,
                w -> System.err.println("warning: " + w));
        // global ~/.jllm/settings.json, then project .jllm/settings.json, then --settings; later wins
        // suspicious content in the loaded files: logged, and printed once the terminal is open
        var contentWarnings = new org.kendar.llm.harness.safety.ContentWarnings();
        // from here the folder is trusted: its files are read
        var provider = FileConfigProvider.trusted(projectDir, explicitSettings, projectSystem, mapper);
        HarnessSettings settings = HarnessSettingsLoader.loadLayered(
                provider.settings(),
                projectDir, System::getenv,
                (dir, server, cmd) -> {
                    if (!canAsk) return null;
                    if (server.startsWith(ProjectTrustFilter.LOOSEN_TRUST_PREFIX)) {
                        return askYesNo("The project settings of " + dir + " loosen your settings:\n  " + cmd
                                + "\nApply it?");
                    }
                    return askYesNo("The project settings of " + dir + " define "
                            + (server.startsWith(ProjectTrustFilter.STOP_HOOK_TRUST_PREFIX) ? "a stop hook"
                            : "the MCP server '" + server + "'") + ", which runs the local command:\n  " + cmd
                            + "\nRun it?");
                },
                trust, org.slf4j.LoggerFactory.getLogger(Main.class)::warn, contentWarnings);
        var instructions = provider.instructions();
        String promptReplace = a.containsKey("system-prompt-replace")
                ? org.kendar.llm.harness.instructions.SystemPromptFiles.readFile(Path.of(a.get("system-prompt-replace")))
                : instructions.systemPromptReplace().orElse(null);
        String promptAppend = org.kendar.llm.harness.instructions.SystemPromptFiles.join(
                org.kendar.llm.harness.instructions.SystemPromptFiles.join(instructions.systemPromptAppend(),
                        a.containsKey("system-prompt-file")
                                ? org.kendar.llm.harness.instructions.SystemPromptFiles.readFile(Path.of(a.get("system-prompt-file")))
                                : null),
                a.get("system-prompt"));
        // the flag wins over the settings file
        settings = SettingsOverrides.applyToSettings(a, settings);
        // the agent works in the project directory; scratch directories go under the settings' sandbox.tempDir
        HarnessConfig config = SettingsOverrides.applyToConfig(a, HarnessConfigMapper.apply(settings, HarnessConfig.defaults()),
                System.getenv("BRAVE_API_KEY"));

        if (a.containsKey("sandbox-clean") || a.containsKey("sandbox-clean-all")) {
            cleanSandbox(config, projectDir, a.containsKey("sandbox-clean-all"));
            return 0;
        }
        CwdLayout cwdSandbox = new CwdLayout(config, projectDir);
        HistoryRootLock historyLock = HistoryRootLock.acquire(cwdSandbox.historyRoot()); // held until the process ends
        org.kendar.llm.harness.sandbox.SandboxExecutor sandbox = new org.kendar.llm.harness.sandbox.SandboxFactory()
                .runner(new org.kendar.llm.harness.sandbox.ProcessDockerCommandRunner())
                .onWarning(w -> System.err.println("warning: " + w))
                .confinePaths(!unconfined)
                .create(settings, config, cwdSandbox, org.kendar.llm.harness.sandbox.RemoteExecSandboxExecutor.Kind.CLI);
        ProviderChooser.ProviderChoice choice = ProviderChooser.choose(a, settings, mapper, config.maxTokens(),
                canAsk && System.console() != null ? Main::askLine : null); // only a real terminal is asked for prices
        AgentHarnessBuilder builder = new AgentHarnessBuilder();
        if (a.containsKey("plugin-dir")) builder.pluginDir(Path.of(a.get("plugin-dir")));
        else if (java.nio.file.Files.isDirectory(Path.of("plugins"))) builder.pluginDir(Path.of("plugins"));
        var services = new org.kendar.llm.harness.plugin.ServiceRegistry(); // the plugins keep their documents in the project
        services.publish(org.kendar.llm.harness.plugin.PluginStorages.class, provider.pluginStorages());
        AgentHarness harness = builder
                .services(services)
                .activeProvider(choice.name())
                .sessionProvider(choice.session())
                .config(config)
                .systemPrompt(promptAppend)
                .systemPromptReplace(promptReplace)
                .sandbox(sandbox)
                .sessionStore(new FileChatSessionStore(cwdSandbox.historyRoot(), mapper))
                .subAgentRunLog(new FileHistorySubAgentRunLog(new InMemorySubAgentRunLog(), cwdSandbox.historyRoot()))
                .mnemonicStore(new FileMnemonicStore(cwdSandbox.historyRoot()))
                .stateStore(new org.kendar.llm.harness.state.FileStateStore(cwdSandbox.historyRoot()))
                .settings(settings)
                .verificationSource(provider.settings())
                .objectMapper(mapper)
                .contentWarnings(contentWarnings)
                .discoverPlugins()
                // nobody to answer: every question is denied (allow rules still run); the bypass allows them instead
                .unattended(!canAsk)
                .dangerouslySkipPermissions(skipPermissions)
                .build();
        if (skipPermissions) {
            sayErr(Renderer.RED + Renderer.BOLD + "WARNING: --dangerously-skip-permissions: every permission question "
                    + "is answered yes, including writes to .jllm, .git and instruction files, and shell commands. "
                    + "Explicit deny rules still deny." + Renderer.RESET);
        }
        // /price writes the user's settings file; the change reloads the providers of the running session
        var settingsSink = new org.kendar.llm.harness.settings.FileSettingsSink(HarnessSettingsLoader.globalFile());
        price = new PriceCommand(harness, settingsSink);
        settingsCommand = new SettingsCommand(settingsSink);
        providersCommand = new ProvidersCommand(harness, settings.defaultProvider());
        settingsSink.onChange(sections -> {
            try {
                var reloaded = SettingsOverrides.applyToSettings(a, HarnessSettingsLoader.loadLayered(
                        provider.settings(), projectDir, System::getenv, (dir, server, cmd) -> null, trust,
                        w -> { }, new org.kendar.llm.harness.safety.ContentWarnings()));
                harness.reloadProviders(reloaded.providers(), reloaded.defaultProvider());
            } catch (RuntimeException e) { // boundary: the file is saved; the running session keeps its providers
                sayErr("warning: saved, but the providers were not reloaded: " + e.getMessage());
            }
        });
        Map<String, String> names = new java.util.TreeMap<>();
        harness.commands().list().forEach(i -> names.put(i.name(), i.description()));
        names.put("/expand", "show a tool call in full");
        names.put("/providers", "list the providers, the default, the fallback order and whether each has a key");
        names.put("/price", "prices of the providers, USD per 1M tokens: /price [provider [in out cacheRead cacheWrite reasoning | clear]]");
        names.put("/settings", "export or import the user settings file: /settings export|import <file>");
        term = a.containsKey("prompt") ? null : terminal.apply(names, cwdSandbox.historyRoot().resolve("cli-history"));
        org.kendar.llm.commons.ForceQuit.install(); // again: the terminal library sets its own handler
        renderer = new Renderer(Main::say, Main::sayErr, term != null);
        say("project dir: " + harness.sandbox().location() + (settings.dockerSandbox()
                ? " (shell commands run in a container from docker image " + config.sandbox().docker().image()
                + ", project mounted at /workspace; /status shows the sandbox)"
                : unconfined ? " (sandbox none: no isolation and no path jail, every tool reaches any path of this machine)"
                : " (local runner, for testing only: no isolation, shell commands run as you, plan mode cannot stop them writing here)"));
        say("scratch dir: " + cwdSandbox.scratchRoot());
        say("history dir: " + cwdSandbox.historyRoot());
        // shown, never stored: not part of any chat
        for (var w : harness.contentWarnings()) {
            renderer.render(new AgentEvent(0, org.kendar.llm.harness.safety.ContentWarnings.EVENT, w.toJson(mapper)));
        }
        PermissionMode initialMode = PermissionMode.parse(a.get("mode"));
        BlockingQueue<AgentEvent> events = new LinkedBlockingQueue<>();
        Chat chat = new Chat();
        // piped input is the script, not an answer: ask only when nothing is waiting on stdin
        boolean interactive = canAsk;
        BlockingQueue<String> in = term == null ? stdin() : new LinkedBlockingQueue<>();
        Term.Tail tail = term == null ? null : new Term.Tail(term);
        // the key of /login <provider> (userAuth: token): the next line, hidden when there is a terminal
        harness.commands().secretInput(prompt -> {
            java.util.function.Supplier<String> next = () -> {
                try {
                    String l = in.take();
                    return l.equals(LineCommands.EOF) || l.equals(LineCommands.INTERRUPTED) ? null : l;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            };
            if (term != null) return term.readSecret(prompt, next);
            System.out.print(prompt);
            System.out.flush();
            return next.get();
        });
        String resumeId = ResumeChooser.choose(harness, a.get("resume"), interactive, () -> {
            if (term != null) return term.readLine(tail.get(), () -> { });
            try {
                String l = in.take();
                return l.equals(LineCommands.EOF) ? null : l;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }, term == null ? System.out : tail);
        if (tail != null) tail.flush();
        String openId = resumeId != null ? resumeId : harness.sessions().create(null).chatId();
        int deleted = harness.enforceChatRetention(settings.chatRetentionLimit(), openId);
        if (deleted > 0) say("chatRetentionLimit: deleted " + deleted + " old chat(s)");
        switchTo(harness, chat, openId, resumeId == null || a.containsKey("mode") ? initialMode : null, events);
        if (resumeId != null) {
            say("resumed chat " + openId);
            ResumeChooser.replay(harness, openId, term == null ? System.out : new Term.Tail(term));
        }
        atExit.accept(() -> {
            harness.cancel(chat.id, false);
            harness.close();
            historyLock.close();
        });

        if (a.containsKey("prompt")) {
            return runHeadless(harness, chat.id, a, events, in, mapper, start);
        }
        say("agent-harness chat " + chat.id + " (type /help for commands, /exit to quit; /cancel or ctrl+c stops a run)");
        if (term != null) {
            startTerminalUi(harness, chat, choice.name(), in);
        }
        while (true) {
            if (term == null) {
                System.out.print(harness.sessions().get(chat.id).mode().toLowerCase() + "> ");
                System.out.flush();
            }
            String line = in.take();
            if (line.equals(LineCommands.EOF)) break;
            if (line.equals(LineCommands.INTERRUPTED)) continue;
            if (LineCommands.isExitCommand(line)) {
                ask("Stop the whole process and exit? [y/N] ");
                String answer = in.take();
                if (answer.equals(LineCommands.EOF) || LineCommands.startsWithYes(answer)) break;
                continue;
            }
            if (harness.commands().menuActive(chat.id)) {
                menu(harness.commands().menuInput(chat.id, line));
                continue;
            }
            if (line.isBlank()) continue;
            if (LineCommands.isExpandCommand(line)) {
                renderer.expand(LineCommands.expandArg(line));
                continue;
            }
            if (SettingsCommand.is(line)) {
                say(settingsCommand.run(line));
                continue;
            }
            if (PriceCommand.is(line)) {
                say(price.run(line));
                continue;
            }
            if (ProvidersCommand.is(line)) {
                say(providersCommand.run(chat.id));
                continue;
            }
            // nothing to steer or follow up while idle: the text is a normal prompt, and the run is followed here
            String queued = LineCommands.idleQueuedText(line);
            if (queued != null) {
                runTurn(harness, chat.id, queued, events, in, null);
                continue;
            }
            if (harness.commands().handles(line.strip())) {
                command(harness, chat, line.strip(), events);
                continue;
            }
            runTurn(harness, chat.id, line, events, in, null);
        }
        return 0;
    }

    /**
     * The {@code --prompt} run: one turn, cancelled at {@code --timeout}; writes {@code --json-result} and returns the
     * exit code of its outcome.
     */
    private static int runHeadless(AgentHarness harness, String chatId, Map<String, String> a,
                                   BlockingQueue<AgentEvent> events, BlockingQueue<String> in, ObjectMapper mapper,
                                   long start) throws Exception {
        RunReport report = new RunReport(mapper, start, CliArgs.timeoutSeconds(a));
        report.chatId(chatId);
        report.skipPermissions(CliArgs.skipPermissions(a));
        ChatSessionData before = harness.sessions().get(chatId);
        runTurn(harness, chatId, a.get("prompt"), events, in, report);
        ChatSessionData after = harness.sessions().get(chatId);
        if (a.containsKey("json-result")) {
            // the chat's totals before and after: sub-agent tokens are included, a resumed chat's earlier turns are not
            Usage used = new Usage(after.inputTokens() - before.inputTokens(),
                    after.outputTokens() - before.outputTokens(), after.cacheReadTokens() - before.cacheReadTokens(),
                    after.cacheCreationTokens() - before.cacheCreationTokens(),
                    after.reasoningTokens() - before.reasoningTokens(),
                    after.estimatedReasoningTokens() - before.estimatedReasoningTokens(),
                    after.costUsd() - before.costUsd(),
                    after.unpricedTurns() - before.unpricedTurns());
            report.write(Path.of(a.get("json-result")), used);
        }
        return report.exitCode();
    }

    /** The {@code /price} command of the running session. */
    private static PriceCommand price;
    private static SettingsCommand settingsCommand;

    /** The {@code /providers} command of the running session. */
    private static ProvidersCommand providersCommand;

    /** Chat and id of the approval the CLI is asking about now, or null. */
    private static volatile String[] pendingApproval;

    /** Set while a /exit typed during a run waits for its y/N answer (the next typed line). */
    private static boolean exitPending;

    /** Line reader thread (the prompt stays up while the agent runs), key bindings and the status bar. */
    private static void startTerminalUi(AgentHarness harness, Chat chat, String provider, BlockingQueue<String> in) {
        PermissionMode[] cycle = {PermissionMode.DEFAULT, PermissionMode.EDIT, PermissionMode.PLAN, PermissionMode.AUTO};
        term.bind("\u001b[Z", () -> { // shift+tab: next permission mode
            PermissionMode cur = PermissionMode.parse(harness.sessions().get(chat.id).mode());
            int i = java.util.Arrays.asList(cycle).indexOf(cur);
            harness.sessions().setMode(chat.id, cycle[(i + 1) % cycle.length]);
            drawStatus(harness, chat, provider);
        });
        term.bind("\u000f", () -> renderer.expand("")); // ctrl+o: the last tool call in full
        Thread reader = getThread(harness, chat, in);
        reader.start();
        Thread bar = new Thread(() -> {
            while (true) {
                drawStatus(harness, chat, provider);
                try {
                    Thread.sleep(500);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }, "status-bar");
        bar.setDaemon(true);
        bar.start();
    }

    private static Thread getThread(AgentHarness harness, Chat chat, BlockingQueue<String> in) {
        Thread reader = new Thread(() -> {
            while (true) {
                String l = term.readLine(Term.PROMPT, () -> {
                    long now = System.currentTimeMillis();
                    interrupts = now - lastPress < 2000 ? interrupts + 1 : 1;
                    lastPress = now;
                    if (interrupts >= 3) { // whatever is asked or still stopping
                        term.close();
                        Runtime.getRuntime().halt(org.kendar.llm.commons.ForceQuit.EXIT_CODE);
                    }
                    if (rejectPendingApproval(harness, in)) {
                        lastInterrupt = 0; // a second ctrl+c stops the run, it does not exit
                        return;
                    }
                    if (running) requestStop(harness, chat.id);
                    else if (now - lastInterrupt < 2000) org.kendar.llm.commons.ForceQuit.exit(0);
                    else say(Renderer.DIM + "(press ctrl+c again to exit)" + Renderer.RESET);
                    lastInterrupt = now;
                });
                in.add(l == null ? LineCommands.EOF : l);
                if (l == null) return;
            }
        }, "terminal-input");
        reader.setDaemon(true);
        return reader;
    }

    private static final String[] SPIN = {"⠋", "⠙", "⠹", "⠸", "⠼", "⠴", "⠦", "⠧", "⠇", "⠏"};

    private static void drawStatus(AgentHarness harness, Chat chat, String provider) {
        int subs = harness.activeSubAgents(chat.id).size();
        String state = running
                ? Renderer.YELLOW + SPIN[(int) (System.currentTimeMillis() / 100 % SPIN.length)] + " working "
                + (System.currentTimeMillis() - runStart) / 1000 + "s"
                + (subs > 0 ? " · " + subs + " sub-agent" + (subs > 1 ? "s" : "") : "")
                + " (ctrl+c to interrupt)" + Renderer.RESET
                : Renderer.GREEN + "idle" + Renderer.RESET;
        List<String> lines = new ArrayList<>();
        lines.add(Renderer.DIM + "─".repeat(term.width()) + Renderer.RESET);
        lines.add(Renderer.BOLD + harness.sessions().get(chat.id).mode().toLowerCase() + Renderer.RESET
                + " · " + provider + " · " + chat.id + " · " + state
                + Renderer.DIM + "  shift+tab mode · ctrl+o expand" + Renderer.RESET);
        // one entry per running agent: id, current tool, elapsed time, what it was asked; the user moves to the list
        // with the arrows and opens an agent's context with enter
        List<String> ids = new ArrayList<>();
        List<String> rows = new ArrayList<>();
        for (var e : agentRows()) {
            Row row = e.getValue();
            String prompt = row.prompt.length() > 40 ? row.prompt.substring(0, 39) + "…" : row.prompt;
            ids.add(e.getKey());
            rows.add(e.getKey() + Renderer.DIM + " · " + row.tool + " · " + (System.currentTimeMillis() - row.start) / 1000
                    + "s · " + prompt + Renderer.RESET);
        }
        lines.remove(0); // the rule: the terminal draws its own
        term.update(lines, ids, rows);
    }

    /** A running sub-agent as the status panel shows it. */
    private static final class Row {
        final String prompt;
        final long start = System.currentTimeMillis();
        volatile String tool = "starting";

        Row(String prompt) {
            this.prompt = prompt;
        }
    }

    /** The running sub-agents by agent id. */
    private static final Map<String, Row> PANEL = new java.util.concurrent.ConcurrentHashMap<>();

    private static List<Map.Entry<String, Row>> agentRows() {
        List<Map.Entry<String, Row>> rows = new ArrayList<>(PANEL.entrySet());
        rows.sort(java.util.Comparator.comparingLong(e -> e.getValue().start));
        return rows;
    }

    /** Reads stdin on a daemon thread, so lines typed while a run is active can be seen (e.g. /cancel). */
    /**
     * Reads the API key: hidden on a terminal, otherwise one plain line (e.g. the IDE console). The plain line is read
     * byte by byte so nothing typed after it is swallowed before the chat's own stdin reader starts.
     */
    private static String askToken() throws IOException {
        java.io.Console console = System.console();
        // up to JDK 21 System.console() is null unless stdin and stdout are a terminal (isTerminal() needs JDK 22)
        if (console != null) {
            char[] key = console.readPassword("API key: ");
            return key == null ? "" : new String(key).strip();
        }
        System.out.print("API key: ");
        System.out.flush();
        String line = LineCommands.readPlainLine(System.in);
        return line == null ? "" : line.strip();
    }

    /**
     * Asks a question before the chat starts and returns the line (null when stdin ended); read as {@link #askYesNo}.
     */
    static String askLine(String question) {
        try {
            java.io.Console console = System.console();
            if (console != null) return console.readLine("%s", question);
            System.out.print(question);
            System.out.flush();
            return LineCommands.readPlainLine(System.in);
        } catch (IOException | RuntimeException e) { // boundary: a terminal that cannot ask means no answer
            return null;
        }
    }

    /**
     * Asks a yes/no question before the chat starts: true for y/yes, false for anything else, null when stdin ended.
     * The plain line is read byte by byte (as {@link #askToken}) so the chat's own stdin reader loses nothing.
     */
    static Boolean askYesNo(String question) {
        try {
            java.io.Console console = System.console();
            if (console != null) return LineCommands.parseYesNo(console.readLine("%s [y/N] ", question));
            return LineCommands.askYesNo(question, System.out, System.in);
        } catch (RuntimeException e) { // boundary: a terminal that cannot ask means no answer
            return null;
        }
    }

    private static BlockingQueue<String> stdin() {
        BlockingQueue<String> lines = new LinkedBlockingQueue<>();
        Thread t = new Thread(() -> {
            try (var r = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
                for (String l = r.readLine(); l != null; l = r.readLine()) lines.add(l);
            } catch (IOException ignored) {
            }
            lines.add(LineCommands.EOF);
        }, "stdin");
        t.setDaemon(true);
        t.start();
        return lines;
    }

    /** The chat the REPL is attached to, and the handle that stops its event subscription. */
    private static final class Chat {
        String id;
        Runnable unsubscribe = () -> { };
    }

    private static void switchTo(AgentHarness harness, Chat chat, String chatId, PermissionMode mode,
                                 BlockingQueue<AgentEvent> events) {
        chat.unsubscribe.run();
        chat.id = chatId;
        if (mode != null) harness.sessions().setMode(chatId, mode);
        events.clear();
        chat.unsubscribe = harness.subscribe(chatId, 0, events::add);
    }

    /** Runs a slash command through the shared {@link SlashCommands}; follows a chat switch it asks for. */
    private static void command(AgentHarness harness, Chat chat, String line, BlockingQueue<AgentEvent> events) {
        var r = harness.commands().execute(chat.id, line);
        if (r.switchToChatId() != null) switchTo(harness, chat, r.switchToChatId(), null, events);
        menu(r);
    }

    private static void menu(SlashCommands.Result r) {
        if (r.output() != null && !r.output().isBlank()) say(r.output());
    }

    /** @param report the result of a {@code --prompt} run, fed with every event; null in the interactive chat */
    private static void runTurn(AgentHarness harness, String chatId, String text, BlockingQueue<AgentEvent> events,
                                BlockingQueue<String> in, RunReport report) throws InterruptedException {
        events.clear();
        runStart = System.currentTimeMillis();
        running = true;
        scriptRunning = false;
        stopPending = false;
        try {
            runLoop(harness, chatId, text, events, in, report);
        } finally {
            running = false;
            scriptRunning = false;
            stopPending = false;
        }
    }

    private static void runLoop(AgentHarness harness, String chatId, String text, BlockingQueue<AgentEvent> events,
                                BlockingQueue<String> in, RunReport report) throws InterruptedException {
        try {
            harness.start(chatId, text);
        } catch (org.kendar.llm.harness.agent.AgentService.RunAlreadyActiveException e) {
            sayErr(Renderer.RED + "[error] " + e.getMessage() + " (/cancel stops it)" + Renderer.RESET);
            if (report != null) report.fail(e.getMessage());
            return;
        }
        int open = 0; // runs started and not finished: a late steer or follow-up can start the next one
        while (true) {
            // Input typed during the run: a command (/cancel, /followup <text>) runs, any other line steers the agent
            for (String typed = in.poll(); typed != null; typed = in.poll()) {
                if (typed.equals(LineCommands.EOF) || typed.equals(LineCommands.INTERRUPTED) || typed.isBlank()) continue;
                if (stopPending) {
                    stopPending = false;
                    harness.cancel(chatId, typed.strip().toLowerCase().startsWith("k"));
                    continue;
                }
                if (exitPending) {
                    exitPending = false;
                    if (typed.strip().toLowerCase().startsWith("y")) {
                        harness.cancel(chatId, false);
                        org.kendar.llm.commons.ForceQuit.exit(0);
                    }
                    say("Continuing.");
                    continue;
                }
                if (LineCommands.isExitCommand(typed)) {
                    ask("The agent is running. Stop it and exit the whole process? [y/N] ");
                    exitPending = true;
                    continue;
                }
                if (typed.strip().equals("/cancel")) requestStop(harness, chatId);
                else if (typed.strip().startsWith("/expand")) renderer.expand(LineCommands.expandArg(typed));
                else if (PriceCommand.is(typed)) say(price.run(typed));
                else if (SettingsCommand.is(typed)) say(settingsCommand.run(typed));
                else if (ProvidersCommand.is(typed)) say(providersCommand.run(chatId));
                else if (harness.commands().handles(typed.strip())) menu(harness.commands().execute(chatId, typed.strip()));
                else if (typed.strip().startsWith("@")) menu(harness.commands().execute(chatId, "/steer " + typed.strip()));
                else {
                    String to = term == null ? null : term.context();
                    try {
                        harness.steer(chatId, to, typed.strip());
                        if (to != null) term.agentLine(to, Renderer.DIM + "you: " + Renderer.RESET + Renderer.clean(typed.strip()));
                    } catch (IllegalArgumentException e) { // the agent finished meanwhile
                        say(Renderer.YELLOW + "[" + e.getMessage() + "]" + Renderer.RESET);
                    }
                }
            }
            if (report != null) {
                long now = System.currentTimeMillis();
                if (report.expire(now)) {
                    sayErr(Renderer.YELLOW + "[timeout] stopping the run" + Renderer.RESET);
                    harness.cancel(chatId, true);
                }
                if (report.overdue(now, timeoutGraceMillis)) {
                    sayErr(Renderer.RED + "[timeout] the run did not stop; giving up on it" + Renderer.RESET);
                    return;
                }
            }
            if (stopPending && System.currentTimeMillis() - stopAsked > STOP_ANSWER_MILLIS) {
                stopPending = false; // no answer: kill, with no further question
                harness.cancel(chatId, true);
            }
            AgentEvent ev = events.poll(100, TimeUnit.MILLISECONDS);
            if (ev == null) continue;
            if (report != null) report.observe(ev);
            JsonNode d = ev.data();
            if (!d.has("parent") && "run_js".equals(d.path("name").asText())) {
                if (ev.type().equals("tool_call")) scriptRunning = true;
                else if (ev.type().equals("tool_result")) scriptRunning = false;
            }
            switch (ev.type()) {
                case "approval_request" -> {
                    if (report == null) {
                        approve(harness, chatId, d, in);
                    } else { // --prompt: nobody to ask, every question is answered no (the turn limit stops the run)
                        sayErr(Renderer.YELLOW + "[approval] " + Renderer.clean(d.path("type").asText()) + " "
                                + Renderer.clean(d.path("title").asText()) + ": refused, a --prompt run asks no one"
                                + Renderer.RESET);
                        harness.resolveApproval(chatId, d.path("id").asText(), false, null, false, false);
                    }
                }
                case "subagent_started" -> {
                    String id = d.path("agentId").asText();
                    PANEL.put(id, new Row(Renderer.clean(d.path("prompt").asText())));
                    if (term != null) term.agentLine(id, Renderer.BOLD + "task" + Renderer.RESET + " "
                            + Renderer.clean(d.path("prompt").asText()));
                }
                case "subagent_activity" -> {
                    String id = d.path("agentId").asText();
                    Row row = PANEL.get(id);
                    if (row != null) {
                        String detail = Renderer.clean(d.path("text").asText());
                        String line;
                        switch (d.path("kind").asText("tool")) {
                            case "text" -> line = Renderer.CYAN + "● " + Renderer.RESET + detail;
                            case "result" -> line = Renderer.DIM + (d.path("isError").asBoolean() ? "✗ " : "← ") + detail
                                    + Renderer.RESET;
                            default -> {
                                row.tool = Renderer.clean(d.path("tool").asText());
                                line = Renderer.YELLOW + "→ " + row.tool + Renderer.RESET + " " + detail;
                            }
                        }
                        if (term != null) term.agentLine(id, line);
                    }
                }
                case "subagent_finished" -> {
                    String id = d.path("agentId").asText();
                    PANEL.remove(id);
                    if (term != null) term.dropAgent(id);
                }
                case "run_started" -> open++;
                case "run_finished" -> {
                    open--;
                    // a message typed as the run ended started another one: follow it too
                    if (open <= 0 && !harness.isRunning(chatId) && events.isEmpty()) return;
                }
                default -> renderer.render(ev);
            }
        }
    }

    /**
     * Stops the run. While a script is running there are two ways: kill it now, or let it clean up (its next tool
     * call fails with a catchable error; it is killed after its grace period). No answer within 30 s kills it.
     */
    private static void requestStop(AgentHarness harness, String chatId) {
        if (!scriptRunning) {
            harness.cancel(chatId, false);
            return;
        }
        if (stopPending) return;
        stopPending = true;
        stopAsked = System.currentTimeMillis();
        ask("A script is running. Stop it how? [k=kill now / g=let it clean up first (default); no answer in 30 s kills it] ");
    }

    private static void approve(AgentHarness harness, String chatId, JsonNode d, BlockingQueue<String> in)
            throws InterruptedException {
        String id = d.path("id").asText();
        pendingApproval = new String[]{chatId, id};
        try {
            new ApprovalPrompter(harness::resolveApproval, Main::say, Main::ask, () -> {
                String a = in.take();
                // on a terminal the typed line is not part of the history: show what answered the question
                if (term != null && !a.equals(LineCommands.EOF) && !a.equals(LineCommands.INTERRUPTED)) {
                    say(Renderer.DIM + "> " + Renderer.clean(a) + Renderer.RESET);
                }
                return a;
            },
                    Path.of("").toAbsolutePath()).prompt(chatId, d);
        } finally {
            pendingApproval = null;
        }
    }

    /**
     * Ctrl+C while an approval question is open: the call is rejected and whatever was typed for it is dropped.
     *
     * @return whether there was a question to reject
     */
    private static boolean rejectPendingApproval(AgentHarness harness, BlockingQueue<String> in) {
        String[] p = pendingApproval;
        if (p == null) return false;
        pendingApproval = null;
        harness.resolveApproval(p[0], p[1], false, null, false, false);
        in.clear();
        in.add(LineCommands.INTERRUPTED);
        say(Renderer.YELLOW + "[approval] rejected (ctrl+c again stops the run)" + Renderer.RESET);
        return true;
    }

    /** A question: above the prompt on a terminal (the answer comes from the input line), inline otherwise. */
    private static void ask(String question) {
        if (term != null) {
            say(Renderer.BOLD + question + Renderer.RESET);
        } else {
            System.out.print(question);
            System.out.flush();
        }
    }

    /** {@code --sandbox-clean[-all]}: removes the sandbox container(s) of the project (or all), prints what went, and exits. */
    private static void cleanSandbox(HarnessConfig config, Path projectDir, boolean all) throws IOException {
        var runner = new org.kendar.llm.harness.sandbox.ProcessDockerCommandRunner();
        List<String> removed = all
                ? org.kendar.llm.harness.sandbox.RemoteExecSandboxExecutor.cleanAllCli(config, runner)
                : org.kendar.llm.harness.sandbox.RemoteExecSandboxExecutor.cleanStartupDir(config, runner, projectDir);
        if (removed.isEmpty()) System.out.println("No sandbox container to remove" + (all ? "." : " for " + projectDir));
        else removed.forEach(n -> System.out.println("removed " + n));
        System.out.println("Project files and .jllm are untouched.");
    }
}
