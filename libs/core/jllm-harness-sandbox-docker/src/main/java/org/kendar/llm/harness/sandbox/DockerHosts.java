package org.kendar.llm.harness.sandbox;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

/** Helpers about where the docker daemon is. */
public final class DockerHosts {

    private static final Duration CONTROL_TIMEOUT = Duration.ofSeconds(30);

    private DockerHosts() {
    }

    /**
     * The docker endpoint of the current context ({@code docker context inspect}; DOCKER_CONTEXT is honoured by the
     * CLI): "" when it has none, null when it cannot be read (no docker, old CLI), which callers treat as local.
     */
    static String contextHost(DockerCommandRunner runner, String binary) {
        try {
            DockerCommandRunner.Result r = runner.run(
                    List.of(binary, "context", "inspect", "--format", "{{.Endpoints.docker.Host}}"), CONTROL_TIMEOUT);
            if (r.exitCode() != 0 || r.timedOut()) return null;
            return r.stdout().strip();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (IOException | RuntimeException e) { // boundary: the context is optional
            return null;
        }
    }

    /**
     * True when {@code dockerHost} (a DOCKER_HOST value) points at a daemon that is not on this machine: a remote
     * daemon cannot see host directories, so a bind mount would silently use the wrong files. {@code tcp://localhost}
     * and {@code tcp://127.0.0.1} count as local.
     */
    public static boolean isRemote(String dockerHost) {
        if (dockerHost == null || dockerHost.isBlank() || dockerHost.startsWith("unix:") || dockerHost.startsWith("npipe:")) {
            return false;
        }
        String h = dockerHost.toLowerCase();
        return !(h.contains("://localhost") || h.contains("://127.0.0.1") || h.contains("://[::1]"));
    }

    /**
     * A host directory as docker takes it in {@code -v src:dst} and {@code --mount src=}: absolute, forward slashes
     * (a Windows {@code C:} drive path becomes {@code C:/Data/p}, which Docker Desktop on Windows accepts; a backslash makes docker
     * misparse the option).
     */
    public static String mountSource(Path dir) {
        return mountSource(dir.toAbsolutePath().normalize().toString(), macOs());
    }

    /**
     * The same conversion on the text of an absolute path, so it is testable for every platform on any machine:
     * <ul>
     *   <li>Windows drive paths keep the drive and use forward slashes ({@code C:/Data/p});</li>
     *   <li>a WSL share seen from Windows (UNC {@code //wsl$/Ubuntu/home/u/p} or {@code //wsl.localhost/Ubuntu/...}, backslashes or not) is the
     *   Linux path the daemon of that distribution sees ({@code /home/u/p});</li>
     *   <li>WSL, Docker Desktop with WSL integration: {@code /mnt/c/Data/p} is passed as is, Desktop resolves it;</li>
     *   <li>macOS, Docker Desktop shares {@code /private}, not the firmlink aliases: {@code /tmp}, {@code /var} and
     *   {@code /etc} become {@code /private/tmp}, {@code /private/var} and {@code /private/etc}; {@code /Users} and
     *   {@code /Volumes} are shared as they are.</li>
     * </ul>
     */
    public static String mountSource(String absolutePath) {
        return mountSource(absolutePath, macOs());
    }

    /** @param mac whether the machine is a macOS one (the firmlink aliases are rewritten) */
    static String mountSource(String absolutePath, boolean mac) {
        String p = absolutePath.replace('\\', '/');
        java.util.regex.Matcher wsl = java.util.regex.Pattern
                .compile("(?i)^//wsl(?:\\$|\\.localhost)/[^/]+(/.*)?$").matcher(p);
        if (wsl.matches()) return wsl.group(1) == null ? "/" : wsl.group(1);
        if (p.matches("(?i)^[a-z]:/.*") || p.matches("(?i)^[a-z]:$")) {
            return Character.toUpperCase(p.charAt(0)) + p.substring(1);
        }
        for (String alias : new String[]{"/tmp", "/var", "/etc"}) {
            if (p.equals(alias) || p.startsWith(alias + "/")) {
                return mac ? "/private" + p : p;
            }
        }
        return p;
    }

    private static boolean macOs() {
        return System.getProperty("os.name", "").toLowerCase().contains("mac");
    }
}
