package org.kendar.llm.evalrunner.agent;

import com.fasterxml.jackson.databind.JsonNode;
import org.kendar.llm.evalrunner.docker.Container;
import org.kendar.llm.evalrunner.docker.ContainerError;
import org.kendar.llm.evalrunner.docker.Exec;
import org.kendar.llm.evalrunner.docker.Tar;
import org.kendar.llm.evalrunner.report.PyFmt;
import org.kendar.llm.evalrunner.report.PyJson;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * The model proxy of a trial ({@code /harness/trial_proxy.py}): copied into the agent container and started there as
 * root before the agent. It enforces the run's {@link Tuning} and counts the calls and tokens for every harness.
 */
public final class ModelProxy {

    static final int PORT = 8787;
    static final String DIR = "/jllm/proxy";
    static final String SCRIPT = DIR + "/trial_proxy.py";
    static final String OUT = DIR + "/out";
    private static final Map<String, String> DEFAULT_ENDPOINTS = Map.of(
            "anthropic", "https://api.anthropic.com",
            "openai", "https://api.openai.com/v1",
            "openai-responses", "https://api.openai.com/v1",
            "grok", "https://api.x.ai/v1",
            "qwen", "https://dashscope-intl.aliyuncs.com/compatible-mode/v1");

    private ModelProxy() {
    }

    /** The real endpoint of a run; {@link IllegalArgumentException} when the provider has none the proxy can serve. */
    public static String upstream(String provider, String baseUrl) {
        String url = baseUrl != null && !baseUrl.isEmpty() ? baseUrl : DEFAULT_ENDPOINTS.get(provider == null ? "" : provider);
        if (url == null) {
            throw new IllegalArgumentException("provider " + provider + " needs --base-url (an OpenAI-compatible or Anthropic endpoint)");
        }
        return url.replaceAll("/+$", "");
    }

    /** The base URL the harness is given: the proxy, with the path of the real endpoint. */
    static String harnessUrl(String upstream) {
        String path = URI.create(upstream).getRawPath();
        return "http://127.0.0.1:" + PORT + (path == null ? "" : path);
    }

    /** @param python the Python of the container that runs the proxy (stdlib only) */
    static void start(Container c, String python, String upstream, Tuning t) {
        try (InputStream in = ModelProxy.class.getResourceAsStream("/harness/trial_proxy.py")) {
            if (in == null) {
                throw new IllegalStateException("trial_proxy.py is not on the classpath");
            }
            c.put(new Tar().dir("jllm/proxy").file(SCRIPT.substring(1), in.readAllBytes()));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        List<String> cmd = List.of(python, "-B", SCRIPT, "--upstream", upstream, "--out", OUT, "--port", Integer.toString(PORT),
                "--max-calls", Integer.toString(t.maxTurns()), "--temperature", PyFmt.floatRepr(t.temperature()),
                "--max-output", Integer.toString(t.maxOutput()), "--max-model-len", Integer.toString(t.maxModelLen()),
                "--thinking", t.thinking());
        Exec r = c.sh("(nohup " + Container.join(cmd) + " > " + DIR + "/log 2>&1 &); for i in $(seq 50); do "
                + Container.quote(python) + " -c 'import socket; socket.create_connection((\"127.0.0.1\", " + PORT + "), 1)' 2>/dev/null && exit 0; "
                + "sleep 0.2; done; tail -5 " + DIR + "/log >&2; exit 1", Duration.ofSeconds(60));
        if (r.rc() == null || r.rc() != 0) {
            throw new ContainerError("the model proxy did not start: " + PyFmt.strip(r.err()));
        }
    }

    /** Stops the calls still running and copies the call log and the summary into {@code outDir}; returns the summary. */
    static JsonNode collect(Container c, String python, Path outDir) throws IOException {
        c.sh(Container.quote(python) + " -c 'import urllib.request; urllib.request.urlopen(\"http://127.0.0.1:" + PORT + "/_proxy/finish\", timeout=30)'",
                Duration.ofSeconds(60));
        byte[] summary = c.read(OUT + "/summary.json");
        byte[] calls = c.read(OUT + "/calls.jsonl");
        if (summary == null || calls == null) {
            throw new ContainerError("the model proxy left no records");
        }
        Files.write(outDir.resolve("proxy-summary.json"), summary);
        Files.write(outDir.resolve("proxy-calls.jsonl"), calls);
        return PyJson.MAPPER.readTree(summary);
    }

    /** Null when the call log matches what was forwarded, else what is wrong. */
    static String mismatch(JsonNode summary, String calls) {
        long recorded = calls.lines().filter(l -> !l.isBlank() && !l.contains("\"refused\": true")).count();
        long forwarded = summary.path("forwarded").asLong(-1);
        return recorded == forwarded ? null : "proxy: " + recorded + " calls recorded, " + forwarded + " forwarded";
    }
}
