package org.kendar.llm.evalrunner;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Finds executables on the {@code PATH}, with the Windows extensions ({@code .exe}, {@code .cmd}, ...). */
public final class Tools {

    public static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase().startsWith("windows");

    private Tools() {
    }

    /** On the PATH, else in the user folders the installers of uv use ({@code ~/.local/bin}, {@code ~/.cargo/bin}). */
    public static Optional<Path> find(String name, Map<String, String> env) {
        String home = System.getProperty("user.home");
        String path = env.getOrDefault("PATH", env.getOrDefault("Path", "")) + File.pathSeparator
                + Path.of(home, ".local", "bin") + File.pathSeparator + Path.of(home, ".cargo", "bin");
        List<String> extensions = WINDOWS
                ? List.of(env.getOrDefault("PATHEXT", ".COM;.EXE;.BAT;.CMD").toLowerCase().split(";"))
                : List.of("");
        for (String dir : path.split(File.pathSeparator)) {
            if (dir.isBlank()) {
                continue;
            }
            for (String ext : extensions) {
                try {
                    Path candidate = Path.of(dir.strip().replace("\"", ""), name + ext);
                    if (Files.isRegularFile(candidate) && (WINDOWS || Files.isExecutable(candidate))) {
                        return Optional.of(candidate);
                    }
                } catch (RuntimeException ignored) {
                    // an invalid PATH entry
                }
            }
        }
        return Optional.empty();
    }

    /** The java of the running JVM: a JDK 21+ by construction, used as JAVA_HOME for Maven. */
    public static Path javaHome() {
        return Path.of(System.getProperty("java.home"));
    }
}
