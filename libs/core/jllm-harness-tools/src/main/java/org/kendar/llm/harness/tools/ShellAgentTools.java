package org.kendar.llm.harness.tools;

import java.io.IOException;
import org.kendar.llm.harness.HarnessConfig;
import org.kendar.llm.harness.sandbox.ExecutionResult;
import org.kendar.llm.harness.sandbox.SandboxExecutor;

import java.time.Duration;
import java.util.List;

public class ShellAgentTools implements HarnessToolSet {

    private final SandboxExecutor sandbox;
    private final HarnessConfig config;
    private final AddressPolicy addresses;
    private final Checkpoints checkpoints;
    private final boolean trackChanges;

    /**
     * @param addresses    the SSRF guard ({@code web.blockLocalHost}, {@code web.blockExtraAddresses}), applied to the command lines of a sandbox with network access
     * @param checkpoints  where the files a command changed are recorded for {@code /undo}
     * @param trackChanges record them ({@code files.undoShellChanges}); only for a work dir on this machine
     */
    public ShellAgentTools(SandboxExecutor sandbox, HarnessConfig config, AddressPolicy addresses,
                           Checkpoints checkpoints, boolean trackChanges) {
        this.sandbox = sandbox;
        this.config = config;
        this.addresses = addresses;
        this.checkpoints = checkpoints;
        this.trackChanges = trackChanges;
    }

    /** The shell syntax lives here, not in the system prompt: a chat without the tool hears nothing about a shell. */
    static String description(SandboxExecutor sandbox) {
        String d = "Run a shell command in the working directory (also usable for python scripts). In plan mode it runs "
                + "in the scratch directory and must not change the working directory.";
        String shell = sandbox.shellDescription();
        return shell == null || shell.isBlank() ? d : d + " " + shell;
    }

    @Override
    public List<HarnessTool> tools() {
        return List.of(new SimpleTool("bash", description(sandbox),
                SimpleTool.schema(
                        "command", "Command line to execute",
                        "timeout_seconds:integer?", "Timeout in seconds (default from config)"),
                "Shell", ToolKind.OTHER, (ctx, in) -> {
            boolean track = trackChanges && ctx.files() == null && !ctx.readOnlyWork();
            if (track) checkpoints.beforeShell(ctx);
            try {
                return run(ctx, in);
            } finally {
                if (track) checkpoints.afterShell(ctx);
            }
        }, null, TruncationMode.TAIL));
    }

    private String run(ToolContext ctx, com.fasterxml.jackson.databind.JsonNode in) throws Exception {
        {
            int secs = in.path("timeout_seconds").asInt(config.sandbox().timeoutSeconds());
            Duration timeout = Duration.ofSeconds(Math.clamp(secs, 1, 600));
            String command = in.path("command").asText();
            if (addresses.blocksAnything() && sandbox.networkAccess(ctx.chatId())) {
                String refused = ShellAddresses.blocked(command, addresses);
                if (refused != null) return refused;
            }
            ExecutionResult r = sandbox.execute(ctx.chatId(), ctx.scratchDir(), ctx.readOnlyWork(), command, timeout);
            StringBuilder sb = new StringBuilder();
            sb.append("exit code: ").append(r.exitCode());
            if (r.timedOut()) sb.append(" (timed out)");
            if (r.logFile() != null) {
                // the log is capped too (sandbox.outputLogMaxBytes): say so when it hit the cap
                boolean logCut = logTruncated(r.logFile());
                sb.append("\n[output truncated: ").append(r.omittedLines()).append(" lines omitted; log")
                        .append(logCut ? " (itself truncated)" : "").append(": ")
                        .append(ctx.files() != null ? sandbox.displayPath(r.logFile()) : keepLog(ctx, r.logFile())).append("]");
            }
            if (!r.stdout().isBlank()) sb.append("\n[stdout]\n").append(r.stdout());
            if (!r.stderr().isBlank()) sb.append("\n[stderr]\n").append(r.stderr());
            return sb.toString();
        }
    }

    private static final java.util.concurrent.atomic.AtomicInteger LOGS = new java.util.concurrent.atomic.AtomicInteger();

    /** Moves the full log into the agent scratch dir (readable by the file tools); falls back to its temp path. */
    private static String keepLog(ToolContext ctx, java.nio.file.Path log) {
        try {
            if (ctx.scratchDir() != null) {
                java.nio.file.Files.createDirectories(ctx.scratchDir());
                java.nio.file.Path target = ctx.scratchDir().toAbsolutePath()
                        .resolve("bash-" + LOGS.incrementAndGet() + ".log");
                java.nio.file.Files.move(log, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                return target.toString();
            }
        } catch (java.io.IOException ignored) {
        }
        return log.toString();
    }

    /** True when a local spill log ends with the cap marker written by the capture; false when unreadable. */
    static boolean logTruncated(java.nio.file.Path log) {
        try (var ch = java.nio.channels.FileChannel.open(log, java.nio.file.StandardOpenOption.READ)) {
            long size = ch.size();
            int n = (int) Math.min(size, 128);
            java.nio.ByteBuffer buf = java.nio.ByteBuffer.allocate(n);
            ch.position(size - n);
            while (buf.hasRemaining() && ch.read(buf) > 0) {
                // read the tail
            }
            String tail = new String(buf.array(), 0, buf.position(), java.nio.charset.StandardCharsets.UTF_8);
            return tail.contains("[log truncated at ");
        } catch (IOException e) {
            return false;
        }
    }
}
