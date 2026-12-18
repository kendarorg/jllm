package org.kendar.llm.evalrunner;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkspaceTest {

    @TempDir
    Path root;

    private Workspace workspace() throws IOException {
        Files.writeString(root.resolve("pom.xml"), "<project/>");
        Files.createDirectories(root.resolve("eval/results/swe/run-1"));
        Files.writeString(root.resolve("eval/README.md"), "# eval");
        Files.writeString(root.resolve("eval/results/swe/run-1/summary.md"), "# run");
        Files.writeString(root.resolve("eval/results/swe/run-1/secret.bin"), "x");
        return new Workspace(root);
    }

    @Test
    void readsOnlyTextFilesUnderEval() throws IOException {
        Workspace workspace = workspace();
        assertEquals("# run", workspace.readFile("eval/results/swe/run-1/summary.md"));
        assertThrows(RunnerException.class, () -> workspace.readFile("pom.xml"));
        assertThrows(RunnerException.class, () -> workspace.readFile("eval/../pom.xml"));
        assertThrows(RunnerException.class, () -> workspace.readFile("eval/results/swe/run-1/secret.bin"));
        assertThrows(RunnerException.class, () -> workspace.list("eval/.."));
        assertEquals(1, workspace.list("eval/results/swe/run-1").size());
    }

    @Test
    void findsTheRepositoryGoingUp() throws IOException {
        workspace();
        Path deep = Files.createDirectories(root.resolve("eval/results/swe/run-1"));
        assertEquals(Optional.of(root.toAbsolutePath().normalize()), Workspace.find(deep, null));
        assertEquals(Optional.of(root.toAbsolutePath().normalize()), Workspace.find(null, deep.resolve("x.jar")));
    }
}
