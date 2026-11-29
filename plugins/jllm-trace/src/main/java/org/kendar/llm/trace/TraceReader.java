package org.kendar.llm.trace;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

/** Reads the trace files written by {@link TracePlugin}. */
public final class TraceReader {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Path dir;

    public TraceReader(Path dir) {
        this.dir = dir;
    }

    /** The run files of a chat, oldest first (file names start with the start time). */
    public List<Path> runs(String chatId) {
        Path chatDir = dir.resolve(TracePlugin.safe(chatId));
        if (!Files.isDirectory(chatDir)) return List.of();
        try (Stream<Path> s = Files.list(chatDir)) {
            return s.filter(f -> f.getFileName().toString().endsWith(".jsonl"))
                    .sorted(Comparator.comparing(f -> f.getFileName().toString())).toList();
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot list " + chatDir, e);
        }
    }

    /** The newest run of the chat. */
    public Optional<Path> last(String chatId) {
        List<Path> all = runs(chatId);
        return all.isEmpty() ? Optional.empty() : Optional.of(all.get(all.size() - 1));
    }

    /** A run by its id. */
    public Optional<Path> find(String chatId, String runId) {
        return runs(chatId).stream().filter(f -> runIdOf(f).equals(runId)).findFirst();
    }

    /** The run id of a run file (the part of the name after the timestamp). */
    public static String runIdOf(Path file) {
        String n = file.getFileName().toString();
        n = n.substring(0, n.length() - ".jsonl".length());
        int i = n.indexOf('_');
        return i < 0 ? n : n.substring(i + 1);
    }

    /** Parses a trace file; a line that is not valid JSON (a torn last line of a killed process) is skipped. */
    public static List<TraceEvent> read(Path file) {
        List<TraceEvent> out = new ArrayList<>();
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (line.isBlank()) continue;
                try {
                    out.add(MAPPER.readValue(line, TraceEvent.class));
                } catch (IOException ignored) {
                    // torn line
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read " + file, e);
        }
        return out;
    }

    /** A readable listing of a run, indented by agent depth, with totals. */
    public static String format(List<TraceEvent> events) {
        StringBuilder sb = new StringBuilder();
        long input = 0, output = 0, llm = 0, tools = 0, errors = 0;
        for (TraceEvent e : events) {
            boolean agentLine = "agent_start".equals(e.type()) || "agent_end".equals(e.type());
            sb.append("  ".repeat(Math.max(0, e.depth() - (agentLine ? 1 : 0))));
            sb.append(e.ts()).append(' ').append(e.type());
            if (e.agent() != null) sb.append(' ').append(e.agent());
            if (e.tool() != null) sb.append(' ').append(e.tool());
            if (e.durationMs() != null) sb.append(' ').append(e.durationMs()).append("ms");
            if (e.inputTokens() != null) sb.append(" in=").append(e.inputTokens());
            if (e.outputTokens() != null) sb.append(" out=").append(e.outputTokens());
            if (Boolean.TRUE.equals(e.isError())) sb.append(" ERROR");
            sb.append('\n');
            if ("llm".equals(e.type())) {
                llm++;
                input += e.inputTokens() == null ? 0 : e.inputTokens();
                output += e.outputTokens() == null ? 0 : e.outputTokens();
            }
            if ("tool".equals(e.type())) tools++;
            if (Boolean.TRUE.equals(e.isError())) errors++;
        }
        sb.append("llm calls ").append(llm).append(", tool calls ").append(tools).append(", errors ").append(errors)
                .append(", tokens in ").append(input).append(" out ").append(output);
        return sb.toString();
    }
}
