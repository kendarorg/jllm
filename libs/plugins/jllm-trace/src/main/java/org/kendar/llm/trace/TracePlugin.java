package org.kendar.llm.trace;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.InvalidPathException;
import org.kendar.llm.harness.hooks.HookContext;
import org.kendar.llm.harness.hooks.HookEvent;
import org.kendar.llm.harness.hooks.HookResult;
import org.kendar.llm.harness.llm.Usage;
import org.kendar.llm.harness.plugin.HarnessPlugin;
import org.kendar.llm.harness.plugin.PluginDescriptor;
import org.kendar.llm.harness.plugin.PluginRegistrar;
import org.kendar.llm.harness.plugin.PluginSettings;
import org.kendar.llm.harness.plugin.SettingField;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Writes one JSONL file per run (one user turn of the main agent) to {@code <dir>/<chatId>/<start>_<runId>.jsonl}, from
 * the {@code PRE_AGENT}, {@code POST_LLM}, {@code POST_TOOL} and {@code POST_AGENT} hooks. {@code /trace} prints the
 * newest run of the chat ({@code /trace list}, {@code /trace <runId>}); {@link TraceReader} reads the files.
 * <p>
 * The directory is {@code plugins.trace.settings.dir}, else the constructor argument, else {@code ~/.jllm/trace}.
 */
public final class TracePlugin implements HarnessPlugin {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final DateTimeFormatter STAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmssSSS").withZone(ZoneOffset.UTC);

    private final Path configuredDir;
    /** The settings of the host; null when the plugin was installed without. */
    private volatile PluginSettings settings;
    private final Map<String, Run> runs = new ConcurrentHashMap<>();

    public TracePlugin() {
        this(null);
    }

    /** @param dir where the runs go; null for {@code ~/.jllm/trace} */
    public TracePlugin(Path dir) {
        this.configuredDir = dir;
    }

    public static Path defaultDir() {
        return Path.of(System.getProperty("user.home"), ".jllm", "trace");
    }

    /** The directory new runs go to, as it is set now. */
    public Path dir() {
        PluginSettings s = settings;
        return s == null ? initialDir() : dirOf(s.effective((String) null));
    }

    @Override
    public String id() {
        return "trace";
    }

    @Override
    public PluginDescriptor describe() {
        return new PluginDescriptor("Writes a trace file of every run: agents, model calls, tool calls, times and tokens. "
                + "/trace prints the last one.",
                List.of(SettingField.of("dir", SettingField.Type.STRING, "Trace directory")
                        .withHelp("A directory of the server; one folder per chat is created in it. "
                                + "After a change /trace no longer finds the runs of the old one")
                        .withDefault(initialDir().toString())), null, null);
    }

    @Override
    public void validateSettings(JsonNode settings) {
        dirOf(settings);
    }

    /** The directory without the setting. */
    private Path initialDir() {
        return configuredDir != null ? configuredDir : defaultDir();
    }

    /** The setting {@code dir}, else {@link #initialDir()}; throws {@link IllegalArgumentException} when it is not a path. */
    private Path dirOf(JsonNode settings) {
        JsonNode d = settings == null ? null : settings.get("dir");
        if (d == null || !d.isTextual() || d.asText().isBlank()) return initialDir();
        try {
            return Path.of(d.asText().strip()).toAbsolutePath().normalize();
        } catch (InvalidPathException e) {
            throw new IllegalArgumentException("Plugin 'trace': 'dir' is not a valid path: " + e.getMessage(), e);
        }
    }

    @Override
    public void install(PluginRegistrar r, JsonNode settings) {
        dirOf(settings); // a bad value stops the start
        this.settings = r.pluginSettings();
        install(r);
    }

    @Override
    public void install(PluginRegistrar r) {
        r.hook(HookEvent.PRE_AGENT, c -> {
            agentStart(c);
            return HookResult.allow();
        });
        r.hook(HookEvent.POST_LLM, c -> {
            llm(c);
            return HookResult.allow();
        });
        r.hook(HookEvent.POST_TOOL, c -> {
            tool(c);
            return HookResult.allow();
        });
        r.hook(HookEvent.POST_AGENT, c -> {
            agentEnd(c);
            return HookResult.allow();
        });
        r.command("/trace", "Print the trace of the last run (/trace list, /trace <runId>)", (chatId, arg, history) -> {
            TraceReader reader = new TraceReader(dir());
            String a = arg == null ? "" : arg.trim();
            if (a.equals("list")) {
                List<Path> all = reader.runs(chatId);
                if (all.isEmpty()) return "No trace for this chat.";
                StringBuilder sb = new StringBuilder();
                for (Path p : all) sb.append(TraceReader.runIdOf(p)).append("  ").append(p.getFileName()).append('\n');
                return sb.toString().stripTrailing();
            }
            var file = a.isEmpty() ? reader.last(chatId) : reader.find(chatId, a);
            if (file.isEmpty()) return a.isEmpty() ? "No trace for this chat." : "No run " + a + " in this chat.";
            return file.get() + "\n" + TraceReader.format(TraceReader.read(file.get()));
        });
    }

    private static final class Run {
        final String id;
        final Path file;
        int depth;

        Run(String id, Path file) {
            this.id = id;
            this.file = file;
        }
    }

    private Run run(String chatId, boolean create) throws IOException {
        String key = chatId == null ? "" : chatId;
        Run r = runs.get(key);
        if (r != null || !create) return r;
        synchronized (runs) {
            r = runs.get(key);
            if (r == null) {
                Path chatDir = dir().resolve(safe(chatId));
                Files.createDirectories(chatDir);
                String id = UUID.randomUUID().toString().substring(0, 8);
                r = new Run(id, chatDir.resolve(STAMP.format(Instant.now()) + "_" + id + ".jsonl"));
                runs.put(key, r);
                write(r, new TraceEvent(now(), "run_start", r.id, chatId, null, 0, null, null, null, null, null, null,
                        null));
            }
            return r;
        }
    }

    private void agentStart(HookContext c) throws IOException {
        if (HookContext.MAIN.equals(c.agent())) runs.remove(c.chatId() == null ? "" : c.chatId());
        Run r = run(c.chatId(), true);
        synchronized (r) {
            r.depth++;
            write(r, new TraceEvent(now(), "agent_start", r.id, c.chatId(), c.agent(), r.depth, null, null, null, null,
                    null, null, null));
        }
    }

    private void llm(HookContext c) throws IOException {
        Run r = run(c.chatId(), true);
        Usage u = c.usage();
        synchronized (r) {
            write(r, new TraceEvent(now(), "llm", r.id, c.chatId(), c.agent(), r.depth, null, c.durationMs(),
                    c.isError(), u == null ? null : u.inputTokens(), u == null ? null : u.outputTokens(),
                    u == null ? null : u.cacheReadTokens(), u == null ? null : u.cacheCreationTokens()));
        }
    }

    private void tool(HookContext c) throws IOException {
        Run r = run(c.chatId(), true);
        synchronized (r) {
            write(r, new TraceEvent(now(), "tool", r.id, c.chatId(), null, r.depth, c.tool(), c.durationMs(),
                    c.isError(), null, null, null, null));
        }
    }

    private void agentEnd(HookContext c) throws IOException {
        Run r = run(c.chatId(), false);
        if (r == null) return;
        synchronized (r) {
            write(r, new TraceEvent(now(), "agent_end", r.id, c.chatId(), c.agent(), r.depth, null, null, c.isError(),
                    null, null, null, null));
            r.depth = Math.max(0, r.depth - 1);
        }
        if (HookContext.MAIN.equals(c.agent())) runs.remove(c.chatId() == null ? "" : c.chatId());
    }

    private static String now() {
        return Instant.now().toString();
    }

    private static void write(Run r, TraceEvent e) throws IOException {
        String line;
        try {
            line = MAPPER.writeValueAsString(e) + "\n";
        } catch (JsonProcessingException ex) {
            throw new IOException(ex);
        }
        Files.writeString(r.file, line, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    /** A chat id as a folder name: letters, digits, dot, dash and underscore only. */
    static String safe(String chatId) {
        if (chatId == null || chatId.isBlank()) return "_no-chat";
        String s = chatId.replaceAll("[^A-Za-z0-9._-]", "_");
        return s.equals(".") || s.equals("..") ? "_" + s : s;
    }
}
