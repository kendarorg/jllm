package org.kendar.llm.harness;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

/** The {@code src/main/java} roots of the harness and of every jllm module bundled into it (siblings under core/). */
public final class ModuleSources {

    private ModuleSources() {
    }

    public static List<Path> roots() {
        Path core = Path.of("..").toAbsolutePath().normalize();
        try (Stream<Path> dirs = Files.list(core)) {
            return dirs.filter(d -> d.getFileName().toString().startsWith("jllm-"))
                    .map(d -> d.resolve("src").resolve("main").resolve("java"))
                    .filter(Files::isDirectory).sorted().toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static Stream<Path> walk(Path root) {
        try {
            return Files.walk(root);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
