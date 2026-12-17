package org.kendar.llm.evalrunner.harness;

import org.kendar.llm.evalrunner.docker.DockerCli;
import org.kendar.llm.evalrunner.docker.Tar;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * The images, built on the daemon from a context tar on stdin (nothing is bind-mounted), once per tag.
 * <pre>
 *     agent   python 3.12 with upstream's task toolchain + git + sqlite3 + node 22 + ripgrep; the jar and the JRE are put into each container
 *     mini    the agent image + mini-swe-agent
 *     grader  upstream's docker/grader/Dockerfile unchanged, context = only the files it COPYs; tagged with the upstream commit
 * </pre>
 */
public final class Images {

    public static final String AGENT_TAG = "jllm-hb-agent:2";
    static final String AGENT_DOCKERFILE = """
            FROM node:22-bookworm-slim AS node
            FROM python:3.12-slim-bookworm
            RUN apt-get update && apt-get install -y --no-install-recommends bash git ripgrep sqlite3 ca-certificates procps \\
                && rm -rf /var/lib/apt/lists/* \\
                && pip install --no-cache-dir et_xmlfile==2.0.0 iniconfig==2.0.0 lxml==5.3.1 openpyxl==3.1.5 packaging==24.2 \\
                   Pillow==11.1.0 pluggy==1.5.0 pypdf==5.3.1 pytest==8.3.5 python-docx==1.1.2 python-pptx==1.0.2 \\
                   python-slugify==8.0.4 PyYAML==6.0.2 text-unidecode==1.3 typing_extensions==4.12.2 XlsxWriter==3.2.2 \\
                && useradd -u 1000 -m -d /home/agent -s /bin/bash agent
            COPY --from=node /usr/local/bin/node /usr/local/bin/node
            ENV PYTHONDONTWRITEBYTECODE=1 GIT_TERMINAL_PROMPT=0
            """;
    public static final String MINI_TAG = "jllm-hb-mini:2";
    static final String MINI_DOCKERFILE = "FROM " + AGENT_TAG + "\nARG MINI_VERSION=\nRUN pip install --no-cache-dir \"mini-swe-agent${MINI_VERSION}\"\n";
    static final List<String> GRADER_FILES = List.of("docker/grader/Dockerfile", "docker/grader/requirements.lock",
            "docker/grader/grade_entrypoint.py", "src/harnessbench/__init__.py");
    static final String GRADER_DOCKERFILE = "docker/grader/Dockerfile";

    private Images() {
    }

    public static String graderTag(String upstreamCommit) {
        return "jllm-hb-grader:" + upstreamCommit.substring(0, Math.min(12, upstreamCommit.length()));
    }

    private static void build(DockerCli docker, String tag, String dockerfile, Tar context, Consumer<String> log) {
        log.accept("building image " + tag + " (first time only)");
        docker.build(tag, dockerfile, context);
    }

    public static String ensureAgent(DockerCli docker, Consumer<String> log) {
        if (!docker.imageExists(AGENT_TAG)) {
            build(docker, AGENT_TAG, "Dockerfile", new Tar().file("Dockerfile", AGENT_DOCKERFILE.getBytes(StandardCharsets.UTF_8)), log);
        }
        return AGENT_TAG;
    }

    public static String ensureMini(DockerCli docker, Consumer<String> log) {
        ensureAgent(docker, log);
        if (!docker.imageExists(MINI_TAG)) {
            build(docker, MINI_TAG, "Dockerfile", new Tar().file("Dockerfile", MINI_DOCKERFILE.getBytes(StandardCharsets.UTF_8)), log);
        }
        return MINI_TAG;
    }

    /** The grader context: {@link #GRADER_FILES} and every file of {@code src/harnessbench/grading} (no caches). */
    static Tar graderContext(Path upstream) throws IOException {
        Tar tar = new Tar();
        for (String name : GRADER_FILES) {
            tar.file(name, upstream.resolve(name));
        }
        Path grading = upstream.resolve("src").resolve("harnessbench").resolve("grading");
        try (Stream<Path> s = Files.walk(grading)) {
            for (Path p : s.filter(Files::isRegularFile).sorted().toList()) {
                Path rel = upstream.relativize(p);
                boolean cache = false;
                for (Path part : rel) {
                    cache |= "__pycache__".equals(part.toString());
                }
                if (!cache && !p.getFileName().toString().endsWith(".pyc")) {
                    tar.file(rel.toString().replace('\\', '/'), p);
                }
            }
        }
        return tar;
    }

    public static String ensureGrader(DockerCli docker, Path upstream, String commit, Consumer<String> log) throws IOException {
        String tag = graderTag(commit);
        if (!docker.imageExists(tag)) {
            build(docker, tag, GRADER_DOCKERFILE, graderContext(upstream), log);
        }
        return tag;
    }
}
