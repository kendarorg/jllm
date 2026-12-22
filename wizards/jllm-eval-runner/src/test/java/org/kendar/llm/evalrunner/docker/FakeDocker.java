package org.kendar.llm.evalrunner.docker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A docker CLI test double, run as its own process like the real one: records each call ({@code log.jsonl}: the
 * arguments, and the values the {@code -e NAME} variables have in its environment) and answers from the state folder
 * {@code FAKE_DOCKER_DIR}:
 * <ul>
 *     <li>{@code info.json}: the answer of {@code docker info}; {@code networks/<name>.json}: of {@code network inspect};</li>
 *     <li>{@code images/<key>}: an existing image; {@code pull-error}: pulls fail with its text;</li>
 *     <li>{@code containers/<name>/}: a running container, its files below {@code fs/};</li>
 *     <li>{@code rules.json}: {@code [{match, rc, out, err, hang, files}]}: what a {@code docker exec -d} script does (first rule
 *     whose {@code match} is in the script; none: exit 0, no output; {@code hang}: never ends; {@code files}: path to
 *     content, written into the container).</li>
 *     <li>{@code build}: the image exists afterwards, its context in {@code builds/<key>.tar}; {@code build-error}: builds
 *     fail with its text;</li>
 *     <li>{@code run -i --rm}: its stdin in {@code stdin.json}, answers {@code mutation.json} (default {@code {}});</li>
 *     <li>{@code wait} / {@code logs} of a created container: {@code grader-rc} (default 0), {@code grader-out},
 *     {@code grader-err}.</li>
 * </ul>
 */
public final class FakeDocker {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern WRAPPED = Pattern.compile("^\\( (.*) \\) > (\\S+)\\.out 2> \\S+\\.err; echo \\$\\? > \\S+\\.rc$", Pattern.DOTALL);

    private FakeDocker() {
    }

    /** A {@link DockerCli} on this fake (this JVM's java with the test class path), its state in {@code state}. */
    public static DockerCli cli(Path state) {
        java.util.Map<String, String> env = new java.util.HashMap<>(System.getenv());
        env.put("FAKE_DOCKER_DIR", state.toString());
        env.put("DOCKER_HOST", "tcp://fake:2375");
        return new DockerCli(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp",
                System.getProperty("java.class.path"), FakeDocker.class.getName()), env);
    }

    public static void main(String[] args) throws IOException {
        Path state = Path.of(System.getenv("FAKE_DOCKER_DIR"));
        ObjectNode entry = JSON.createObjectNode();
        ArrayNode argv = entry.putArray("args");
        Arrays.stream(args).forEach(argv::add);
        ObjectNode env = entry.putObject("env");
        for (int i = 0; i + 1 < args.length; i++) {
            if ("-e".equals(args[i])) {
                env.put(args[i + 1], System.getenv(args[i + 1]));
            }
        }
        entry.put("docker_host", System.getenv("DOCKER_HOST"));
        Files.writeString(state.resolve("log.jsonl"), JSON.writeValueAsString(entry) + "\n", StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        System.exit(answer(state, List.of(args), System.out, System.err));
    }

    private static Path fs(Path state, String container) {
        return state.resolve("containers").resolve(container).resolve("fs");
    }

    /** The path below {@code root}. @throws IOException when it leaves it ({@code ..}) */
    private static Path inside(Path root, String path) throws IOException {
        Path base = root.normalize();
        Path p = base.resolve(path.replaceFirst("^/+", "")).normalize();
        if (!p.startsWith(base)) throw new IOException("Path outside " + base + ": " + path);
        return p;
    }

    static int answer(Path state, List<String> a, PrintStream out, PrintStream err) throws IOException {
        switch (a.get(0)) {
            case "info" -> {
                out.print(Files.readString(state.resolve("info.json")));
                return 0;
            }
            case "network" -> {
                Path f = state.resolve("networks").resolve(a.get(2) + ".json");
                if (!Files.isRegularFile(f)) {
                    out.print("[]");
                    err.println("Error response from daemon: network " + a.get(2) + " not found");
                    return 1;
                }
                out.print("[" + Files.readString(f) + "]");
                return 0;
            }
            case "image" -> {
                String key = a.get(a.size() - 1);
                return Files.exists(state.resolve("images").resolve(key.replace('/', '_').replace(':', '_'))) ? 0 : 1;
            }
            case "pull" -> {
                if (Files.exists(state.resolve("pull-error"))) {
                    err.println(Files.readString(state.resolve("pull-error")).strip());
                    return 1;
                }
                Files.createDirectories(state.resolve("images"));
                Files.writeString(state.resolve("images").resolve(a.get(1).replace('/', '_').replace(':', '_')), "");
                return 0;
            }
            case "rmi" -> {
                Files.deleteIfExists(state.resolve("images").resolve(a.get(1).replace('/', '_').replace(':', '_')));
                return 0;
            }
            case "rm" -> {
                Path c = state.resolve("containers").resolve(a.get(a.size() - 1));
                if (Files.isDirectory(c)) {
                    try (var s = Files.walk(c)) {
                        s.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
                    }
                }
                return 0;
            }
            case "build" -> {
                byte[] context = System.in.readAllBytes();
                if (Files.exists(state.resolve("build-error"))) {
                    err.println(Files.readString(state.resolve("build-error")).strip());
                    return 1;
                }
                String key = a.get(a.indexOf("-t") + 1).replace('/', '_').replace(':', '_');
                Files.createDirectories(state.resolve("images"));
                Files.writeString(state.resolve("images").resolve(key), "");
                Files.createDirectories(state.resolve("builds"));
                Files.write(state.resolve("builds").resolve(key + ".tar"), context);
                return 0;
            }
            case "volume", "start" -> {
                return 0;
            }
            case "create" -> {
                Files.createDirectories(fs(state, a.get(a.indexOf("--name") + 1)));
                return 0;
            }
            case "wait" -> {
                Path rc = state.resolve("grader-rc");
                out.println(Files.exists(rc) ? Files.readString(rc).strip() : "0");
                return 0;
            }
            case "logs" -> {
                Path o = state.resolve("grader-out");
                Path e = state.resolve("grader-err");
                out.print(Files.exists(o) ? Files.readString(o) : "");
                err.print(Files.exists(e) ? Files.readString(e) : "");
                return 0;
            }
            case "run" -> {
                if (a.contains("-i") && a.contains("--rm")) { // a one-shot command fed on stdin (the mutation report)
                    Files.write(state.resolve("stdin.json"), System.in.readAllBytes());
                    Path answer = state.resolve("mutation.json");
                    out.println(Files.exists(answer) ? Files.readString(answer).strip() : "{}");
                    return 0;
                }
                if (a.contains("alpine")) {
                    if (!Files.exists(state.resolve("free-kb"))) {
                        return 1;
                    }
                    out.println("Filesystem 1024-blocks Used Available Capacity Mounted on");
                    out.println("overlay 100000000 1000 " + Files.readString(state.resolve("free-kb")).strip() + " 1% /r");
                    return 0;
                }
                String name = a.get(a.indexOf("--name") + 1);
                Files.createDirectories(fs(state, name));
                out.println("cid-" + name);
                return 0;
            }
            case "inspect" -> {
                out.println(Files.isDirectory(state.resolve("containers").resolve(a.get(a.size() - 1))) ? "true" : "false");
                return 0;
            }
            case "cp" -> {
                return copy(state, a, out, err);
            }
            case "exec" -> {
                return exec(state, a, err);
            }
            default -> {
                err.println("unknown command " + a.get(0));
                return 1;
            }
        }
    }

    private static int copy(Path state, List<String> a, PrintStream out, PrintStream err) throws IOException {
        if ("-".equals(a.get(1))) { // cp - NAME:/
            String container = a.get(2).substring(0, a.get(2).indexOf(':'));
            Path root = fs(state, container);
            if (!Files.isDirectory(root)) {
                err.println("Error response from daemon: No such container: " + container);
                return 1;
            }
            TarArchiveInputStream tar = new TarArchiveInputStream(System.in);
            TarArchiveEntry e;
            while ((e = tar.getNextEntry()) != null) {
                Path p = inside(root, e.getName());
                if (e.isDirectory()) {
                    Files.createDirectories(p);
                } else {
                    Files.createDirectories(p.getParent());
                    Files.write(p, tar.readAllBytes());
                    Files.writeString(p.resolveSibling(p.getFileName() + ".mode"), Integer.toOctalString(e.getMode() & 0777));
                }
            }
            return 0;
        }
        String container = a.get(1).substring(0, a.get(1).indexOf(':'));
        String path = a.get(1).substring(a.get(1).indexOf(':') + 1);
        Path p = inside(fs(state, container), path);
        if (Files.isDirectory(p)) { // a folder: its tree under its own name
            Tar tar = new Tar();
            try (var s = Files.walk(p)) {
                for (Path x : s.sorted().toList()) {
                    String name = p.getFileName() + (x.equals(p) ? "" : "/" + p.relativize(x).toString().replace('\\', '/'));
                    if (Files.isDirectory(x)) {
                        tar.dir(name);
                    } else if (!x.getFileName().toString().endsWith(".mode")) {
                        tar.file(name, Files.readAllBytes(x));
                    }
                }
            }
            System.out.write(tar.bytes());
            System.out.flush();
            return 0;
        }
        if (!Files.isRegularFile(p)) {
            err.println("Error response from daemon: Could not find the file " + path + " in container " + container);
            return 1;
        }
        System.out.write(new Tar().file(p.getFileName().toString(), Files.readAllBytes(p)).bytes());
        System.out.flush();
        return 0;
    }

    private static int exec(Path state, List<String> a, PrintStream err) throws IOException {
        int i = 2; // after "exec -d"
        while (a.get(i).startsWith("-")) {
            i += 2;
        }
        String container = a.get(i);
        Path root = fs(state, container);
        if (!Files.isDirectory(root)) {
            err.println("Error response from daemon: No such container: " + container);
            return 1;
        }
        String wrapped = a.get(a.size() - 1);
        Matcher m = WRAPPED.matcher(wrapped);
        if (!m.matches()) {
            err.println("not a wrapped script: " + wrapped);
            return 1;
        }
        String script = m.group(1);
        String tag = m.group(2);
        List<JsonNode> rules = new ArrayList<>();
        if (Files.isRegularFile(state.resolve("rules.json"))) {
            JSON.readTree(state.resolve("rules.json").toFile()).forEach(rules::add);
        }
        JsonNode rule = rules.stream().filter(r -> script.contains(r.path("match").asText())).findFirst().orElse(null);
        if (rule != null && rule.path("hang").asBoolean(false)) {
            return 0;
        }
        if (rule != null) {
            for (var it = rule.path("files").fields(); it.hasNext(); ) {
                var f = it.next();
                Path p = inside(root, f.getKey());
                Files.createDirectories(p.getParent());
                Files.writeString(p, f.getValue().asText());
            }
        }
        Path base = inside(root, tag);
        Files.createDirectories(base.getParent());
        Files.writeString(base.resolveSibling(base.getFileName() + ".out"), rule == null ? "" : rule.path("out").asText(""));
        Files.writeString(base.resolveSibling(base.getFileName() + ".err"), rule == null ? "" : rule.path("err").asText(""));
        Files.writeString(base.resolveSibling(base.getFileName() + ".rc"), (rule == null ? 0 : rule.path("rc").asInt(0)) + "\n");
        return 0;
    }
}
