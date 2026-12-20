package org.kendar.llm.evalrunner.harness;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** A small upstream checkout: the catalog and task packages with a prompt, cases, a seed workspace and a contract. */
public final class UpstreamFixture {

    private UpstreamFixture() {
    }

    /** {@code dir} with one runnable task per id of {@code domain}. */
    public static Path write(Path dir, String domain, List<String> ids) throws IOException {
        Path csv = dir.resolve("catalog").resolve("task_catalog.csv");
        Files.createDirectories(csv.getParent());
        StringBuilder rows = new StringBuilder(Files.exists(csv) ? Files.readString(csv) : "task_id,title,domain,collection,difficulty\n");
        for (String id : ids) {
            rows.append(id).append(",\"Title, of ").append(id).append("\",").append(domain).append(",main,easy\n");
            Path task = Files.createDirectories(dir.resolve("tasks").resolve(id));
            Files.writeString(task.resolve("task.yaml"), """
                    prompt_file: instruction.md
                    outcome_test: tests/test_outcome.py
                    timeout_sec: 300
                    required_artifacts: [out.txt]
                    mutation_contract:
                      allowed_created: [out.txt]
                      allowed_modified: []
                    """, StandardCharsets.UTF_8);
            Files.writeString(task.resolve("instruction.md"), "Write $WORKSPACE/out.txt.\r\n\r\n", StandardCharsets.UTF_8);
            Files.createDirectories(task.resolve("tests"));
            Files.writeString(task.resolve("tests").resolve("cases.yaml"), "cases:\n  - id: c1\n    weight: 1.0\n    text: \"é\"\n");
            Files.writeString(task.resolve("tests").resolve("test_outcome.py"), "def test(): pass\n");
            Path seed = Files.createDirectories(task.resolve("workspace").resolve("src"));
            Files.writeString(seed.resolve("a.py"), "x = 1\n");
            Files.writeString(seed.resolve("a.pyc"), "junk");
        }
        Files.writeString(csv, rows.toString(), StandardCharsets.UTF_8);
        return dir;
    }

    /** The pin file of the jllm checkout {@code repo}. */
    public static void pin(Path repo) throws IOException {
        Path pin = repo.resolve(Upstream.PIN_FILE);
        Files.createDirectories(pin.getParent());
        Files.writeString(pin, "repo: https://example.invalid/harness-bench\ncommit: 0123456789abcdef\n");
    }
}
