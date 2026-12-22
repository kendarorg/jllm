package org.kendar.llm.evalrunner.bench;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.evalrunner.RunnerException;
import org.kendar.llm.evalrunner.Workspace;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CommandBuilderTest {

    @TempDir
    Path root;

    private Workspace workspace;
    private BenchCatalog catalog;

    @BeforeEach
    void setUp() throws IOException {
        Files.createDirectories(root.resolve("eval/results/swe/20261214-203617-b01"));
        Files.createDirectories(root.resolve("eval/results/mini/20261209-120000"));
        workspace = new Workspace(root);
        catalog = BenchCatalog.load();
    }

    private CommandBuilder.Command build(String bench, Map<String, String> values) {
        return CommandBuilder.build(catalog.get(bench), values, workspace);
    }

    @Test
    void sweBenchUsesDefaults() {
        CommandBuilder.Command command = build("swe-bench", Map.of("limit", "3", "batchSize", "4"));
        assertEquals(List.of("--provider", "anthropic", "--model", "claude-haiku-5-5", "--thinking", "high", "--limit", "3",
                "--net", "closed"), command.args());
        assertEquals(4, command.number("batchSize", 0));
        assertFalse(command.resume());
    }

    @Test
    void sizeIsRequired() {
        RunnerException e = assertThrows(RunnerException.class, () -> build("swe-bench", Map.of()));
        assertEquals(400, e.status());
        assertTrue(e.getMessage().startsWith("Choose the size"));
    }

    @Test
    void confirmOnlyBoolSatisfiesTheSizeWithoutAnOption() {
        CommandBuilder.Command command = build("swe-bench", Map.of("all", "true"));
        assertTrue(command.on("all"));
        assertFalse(command.args().contains("--limit"));
    }

    @Test
    void resumeOnlyPassesTheRunAlone() {
        Map<String, String> values = new HashMap<>(Map.of("resume", "20261214-203617-b01", "limit", "9", "model", "m"));
        CommandBuilder.Command command = build("swe-bench", values);
        assertEquals(List.of("--resume", "20261214-203617-b01"), command.args());
        assertTrue(command.resume());
        assertEquals(root.resolve("eval/results/swe/20261214-203617-b01"), command.resumeDir());
    }

    @Test
    void resumeOfAnUnknownRunIsRefused() {
        assertThrows(RunnerException.class, () -> build("swe-bench", Map.of("resume", "nope")));
        assertThrows(RunnerException.class, () -> build("swe-bench", Map.of("resume", "../mini")));
    }

    @Test
    void driverFieldsHaveValuesButNoOptions() {
        CommandBuilder.Command command = build("swe-bench", Map.of("resume", "20261214-203617-b01", "workers", "3"));
        assertEquals(List.of("--resume", "20261214-203617-b01"), command.args());
        assertEquals(3, command.number("workers", 2));
        assertTrue(command.on("prune"));
        assertEquals("claude-haiku-5-5", command.value("model"));
        assertEquals(root.resolve("eval/results/swe/20261214-203617-b01"), command.resumeDir());
        assertNull(build("swe-bench", Map.of("all", "true")).resumeDir());
    }

    @Test
    void boolFlagWhenFalse() {
        assertFalse(build("swe-bench", Map.of("all", "true")).args().contains("--no-prune-images"));
        assertTrue(build("swe-bench", Map.of("all", "true", "prune", "false")).args().contains("--no-prune-images"));
    }

    @Test
    void listRepeatsTheFlag() {
        CommandBuilder.Command command = build("harness-bench", Map.of("ids", "a-1, b-2  c-3"));
        assertEquals(List.of("--provider", "anthropic", "--model", "claude-haiku-5-5", "--thinking", "high", "--net", "closed",
                "--id", "a-1", "--id", "b-2", "--id", "c-3"), command.args());
        assertEquals(List.of("a-1", "b-2", "c-3"), command.list("ids"));
    }

    @Test
    void requiredFields() {
        RunnerException e = assertThrows(RunnerException.class, () -> build("swe-bench", Map.of("run", "", "limit", "1")));
        assertTrue(e.getMessage().startsWith("What to run"), e.getMessage());
        assertThrows(RunnerException.class, () -> build("swe-bench", Map.of("run", "jllm,other", "limit", "1")));
        build("swe-bench", Map.of("run", "jllm,opencode", "limit", "1"));
    }

    @Test
    void thinkingIsMandatoryAndDefaultsToHigh() {
        assertTrue(build("swe-bench", Map.of("limit", "1", "thinking", "")).args().containsAll(List.of("--thinking", "high")));
        assertTrue(build("harness-bench", Map.of("thinking", "low", "limit", "1")).args().containsAll(List.of("--thinking", "low")));
    }

    @Test
    void valuesAreChecked() {
        assertThrows(RunnerException.class, () -> build("swe-bench", Map.of("limit", "-3")));
        assertThrows(RunnerException.class, () -> build("swe-bench", Map.of("limit", "three")));
        assertThrows(RunnerException.class, () -> build("swe-bench", Map.of("limit", "3", "model", "--fake")));
        assertThrows(RunnerException.class, () -> build("swe-bench", Map.of("limit", "3", "model", "a\"b")));
        assertThrows(RunnerException.class, () -> build("swe-bench", Map.of("limit", "3", "model", "a&calc")));
        assertThrows(RunnerException.class, () -> build("jllm-eval", Map.of("TESTS", "A|B")));
        assertThrows(RunnerException.class, () -> build("swe-bench", Map.of("limit", "3", "net", "half")));
        assertThrows(RunnerException.class, () -> build("swe-bench", Map.of("limit", "3", "cpus", "1.5.2")));
        assertTrue(build("swe-bench", Map.of("limit", "3", "cpus", "1.5")).args().containsAll(List.of("--cpus", "1.5")));
    }
}
