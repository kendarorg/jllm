package org.kendar.llm.evalrunner.bench;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BenchCatalogTest {

    @Test
    void loadsEveryBench() {
        BenchCatalog catalog = BenchCatalog.load();
        assertEquals(List.of("jllm-eval", "llama-server", "harness-bench", "swe-bench", "reports"),
                catalog.all().stream().map(Bench::id).toList());
    }

    /** The folders and presets named in benches.json exist in the repository (the module is wizards/jllm-eval-runner). */
    @Test
    void foldersExist() {
        Path repo = Path.of("").toAbsolutePath().getParent().getParent();
        for (Bench bench : BenchCatalog.load().all()) {
            assertTrue(Files.isDirectory(repo.resolve(bench.workdir())), bench.workdir());
        }
        assertTrue(Files.isDirectory(repo.resolve(org.kendar.llm.evalrunner.Workspace.PRESET_DIR)));
        for (String model : List.of("strong", "alt", "small")) {
            assertTrue(Files.isRegularFile(repo.resolve("eval/jllm-eval/docker/" + model + ".env")), model);
        }
        for (String file : List.of("settings.json", "winshim/resource.py", "harnessfix/sitecustomize.py")) {
            assertTrue(Files.isRegularFile(repo.resolve("eval/jllm-swe/" + file)), file);
        }
    }

    @Test
    void refusesBadDefinitions() {
        Bench.Field field = new Bench.Field("a", "A", null, "colour", null, null, "--a", null,
                null, false, false, null, null);
        Bench badType = new Bench("x", "X", null, null, null, "eval", "harness-bench",
                null, null, null, null, List.of(field));
        assertThrows(IllegalArgumentException.class, () -> new BenchCatalog(List.of(badType)));
        Bench badDriver = new Bench("x", "X", null, null, null, "eval", "bash",
                null, null, null, null, List.of());
        assertThrows(IllegalArgumentException.class, () -> new BenchCatalog(List.of(badDriver)));
    }
}
