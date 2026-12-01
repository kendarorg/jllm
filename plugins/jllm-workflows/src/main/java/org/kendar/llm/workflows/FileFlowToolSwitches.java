package org.kendar.llm.workflows;

import org.kendar.llm.harness.auth.FlowToolSwitches;
import org.kendar.llm.harness.workflows.FlowToolSwitchService;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

/**
 * The tools a user switched off per flow, in files ({@code dir/<user>.json}, the JSON of {@link FlowToolSwitches}), for a
 * host that keeps no user profile of its own (the command line).
 */
public final class FileFlowToolSwitches implements FlowToolSwitchService {
    private final Path dir;

    public FileFlowToolSwitches(Path dir) {
        this.dir = dir;
    }

    private Path file(String user) {
        if (user == null || !user.matches("[A-Za-z0-9._@-]+") || user.contains("..")) {
            throw new IllegalArgumentException("Bad user name '" + user + "'");
        }
        return dir.resolve(user + ".json");
    }

    private FlowToolSwitches read(Path f) {
        try {
            if (!Files.exists(f)) return FlowToolSwitches.NONE;
            return FlowToolSwitches.fromJson(Json.parse(Files.readString(f)));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (IllegalArgumentException | FlowException e) { // an unreadable file switches nothing off
            return FlowToolSwitches.NONE;
        }
    }

    private void write(Path f, FlowToolSwitches s) {
        try {
            if (s.isEmpty()) {
                Files.deleteIfExists(f);
                return;
            }
            Files.createDirectories(dir);
            Files.writeString(f, Json.M.writerWithDefaultPrettyPrinter().writeValueAsString(s.toJson()));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public List<String> disabled(String user, String flowKey) {
        return read(file(user)).of(flowKey);
    }

    @Override
    public synchronized void setDisabled(String user, String flowKey, List<String> patterns) {
        FlowToolSwitches.checkKey(flowKey);
        Path f = file(user);
        write(f, read(f).with(flowKey, FlowToolSwitches.check(patterns)));
    }

    @Override
    public synchronized void forget(String user, String flowKey) {
        if (user != null) {
            Path f = file(user);
            write(f, read(f).without(flowKey));
            return;
        }
        if (!Files.isDirectory(dir)) return;
        try (Stream<Path> s = Files.list(dir)) {
            for (Path f : s.filter(p -> p.toString().endsWith(".json")).toList()) write(f, read(f).without(flowKey));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
