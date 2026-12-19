package org.kendar.llm.setup.probe;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.kendar.llm.setup.group.CatalogGroup;
import org.kendar.llm.web.commons.admin.ImageSettings;

import java.io.IOException;
import java.net.http.HttpClient;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DockerProbeTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String DIGEST = "sha256:" + "b".repeat(64);

    private static ImageSettings.Entry entry(String json) throws IOException {
        return CatalogGroup.check(MAPPER.readTree(json));
    }

    private static Probes probes(List<List<String>> calls, Probes.DockerCli docker) {
        return new Probes(HttpClient.newHttpClient(), Map.<String, String>of()::get, argv -> {
            calls.add(argv);
            return docker.run(argv);
        });
    }

    @Test
    void reachableDaemonAndImageIsOk() throws Exception {
        List<List<String>> calls = new ArrayList<>();
        Probes probes = probes(calls, argv -> 0);

        Probes.Probe result = probes.dockerImage(entry(
                "{\"name\":\"tools\",\"image\":\"ghcr.io/example/tools:1.4\",\"mode\":\"isolated\"}"));

        assertTrue(result.ok());
        assertTrue(result.message().contains("ghcr.io/example/tools:1.4"));
        assertEquals(List.of("docker", "manifest", "inspect", "ghcr.io/example/tools:1.4"), calls.get(1));
    }

    @Test
    void pinnedEntryIsReadByItsDigestReference() throws Exception {
        List<List<String>> calls = new ArrayList<>();
        Probes probes = probes(calls, argv -> 0);

        probes.dockerImage(entry("{\"name\":\"tools\",\"image\":\"ghcr.io/example/tools:1.4\","
                + "\"digest\":\"" + DIGEST + "\",\"mode\":\"exposed\"}"));

        assertEquals("ghcr.io/example/tools:1.4@" + DIGEST, calls.get(1).get(3));
    }

    @Test
    void daemonNotRunningIsAWarning() throws Exception {
        Probes probes = probes(new ArrayList<>(), argv -> 1);

        Probes.Probe result = probes.dockerImage(entry("{\"name\":\"t\",\"image\":\"x/y:1\",\"mode\":\"isolated\"}"));

        assertFalse(result.ok());
        assertTrue(result.message().contains("not reachable"));
    }

    @Test
    void missingDockerCommandIsAWarning() throws Exception {
        Probes probes = probes(new ArrayList<>(), argv -> {
            throw new IOException("docker: no such file");
        });

        Probes.Probe result = probes.dockerImage(entry("{\"name\":\"t\",\"image\":\"x/y:1\",\"mode\":\"isolated\"}"));

        assertFalse(result.ok());
        assertTrue(result.message().contains("not found"));
    }

    @Test
    void unreadableImageIsAWarningNamingTheReference() throws Exception {
        Probes probes = probes(new ArrayList<>(), argv -> argv.contains("manifest") ? 1 : 0);

        Probes.Probe result = probes.dockerImage(entry("{\"name\":\"t\",\"image\":\"x/y:9\",\"mode\":\"isolated\"}"));

        assertFalse(result.ok());
        assertTrue(result.message().contains("x/y:9"));
    }
}
