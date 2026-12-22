package org.kendar.llm.harness.sandbox.testing;

import org.kendar.llm.harness.sandbox.ExecutionResult;
import org.kendar.llm.harness.sandbox.SandboxExecutor;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

/** A {@link SandboxExecutor} that runs nothing: answers commands from a script and records them. */
public final class FakeSandboxExecutor implements SandboxExecutor {

    private final Path location;
    private final List<String> commands = new CopyOnWriteArrayList<>();
    private final List<Function<String, ExecutionResult>> script = new ArrayList<>();
    private int next;

    public FakeSandboxExecutor(Path location) {
        this.location = location.toAbsolutePath().normalize();
    }

    /** The result for the next command; the last one repeats. Default: exit 0, no output. */
    public FakeSandboxExecutor then(ExecutionResult result) {
        script.add(c -> result);
        return this;
    }

    public FakeSandboxExecutor then(Function<String, ExecutionResult> result) {
        script.add(result);
        return this;
    }

    public List<String> commands() {
        return List.copyOf(commands);
    }

    private synchronized ExecutionResult answer(String command) {
        commands.add(command);
        if (script.isEmpty()) return new ExecutionResult("", "", 0, false);
        return script.get(Math.min(next++, script.size() - 1)).apply(command);
    }

    @Override
    public Path location() {
        return location;
    }

    @Override
    public Path workDir(String chatId) {
        return org.kendar.llm.harness.sandbox.Layout.resolveJailed(location.toString(), chatId);
    }

    @Override
    public Path scratchDir(String chatId, String agentId) {
        return workDir(chatId).resolve(".scratch-" + agentId);
    }

    @Override
    public void deleteWorkDir(String chatId) {
        // nothing is created
    }

    @Override
    public ExecutionResult execute(String chatId, String command, Duration timeout) {
        return answer(command);
    }

    @Override
    public ExecutionResult execute(String chatId, Path scratchDir, boolean planMode, String command,
                                   Duration timeout) {
        return answer(command);
    }
}
