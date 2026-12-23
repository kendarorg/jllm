package org.kendar.llm.web.commons.admin;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.settings.FileSettingsSink;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** {@code placement} of the docker host allowlist: the main host, or the least loaded one for users without override. */
class DockerHostPlacementTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    Path tmp;

    private DockerHostSettings settings(String json) throws Exception {
        DockerHostSettings s = new DockerHostSettings(new FileSettingsSink(tmp.resolve("settings.json")), k -> null);
        s.put(JSON.readTree(json), Set.of());
        return s;
    }

    @Test
    void theDefaultIsTheMainHostAndNoPool() throws Exception {
        DockerHostSettings s = settings("{\"main\":\"a\",\"hosts\":[{\"name\":\"a\",\"host\":\"tcp://a:2376\"},"
                + "{\"name\":\"b\",\"host\":\"tcp://b:2376\"}]}");
        assertFalse(s.current().leastLoaded());
        assertTrue(s.pool().isEmpty());
        assertEquals("tcp://a:2376", s.forUsers(null).apply("bob").host());
        assertFalse(s.current().toJson().has("placement"), "the default is not written");
    }

    @Test
    void leastLoadedPoolsEveryHostAndLeavesUsersWithoutOverrideToTheSandbox() throws Exception {
        DockerHostSettings s = settings("{\"main\":\"a\",\"placement\":\"least-loaded\",\"hosts\":["
                + "{\"name\":\"a\",\"host\":\"tcp://a:2376\"},{\"name\":\"b\",\"host\":\"tcp://b:2376\"}]}");
        assertTrue(s.current().leastLoaded());
        assertEquals(List.of("tcp://a:2376", "tcp://b:2376"), s.pool().stream().map(h -> h.host()).toList());
        assertNull(s.forUsers(null).apply("bob"), "no main host: the sandbox picks from the pool");
        assertEquals("least-loaded", s.current().toJson().path("placement").asText());
    }

    @Test
    void aLostHostLeavesThePoolButStaysListedAndCanBeMarkedBack() throws Exception {
        DockerHostSettings s = settings("{\"placement\":\"least-loaded\",\"hosts\":["
                + "{\"name\":\"a\",\"host\":\"tcp://a:2376\"},{\"name\":\"b\",\"host\":\"tcp://b:2376\"}]}");
        assertEquals("tcp://a:2376", s.markLost("a", true).host());
        assertTrue(s.lost("a"));
        assertEquals(List.of("tcp://b:2376"), s.pool().stream().map(h -> h.host()).toList());
        assertEquals(2, s.all().size(), "still swept and covered by a user drop");
        assertEquals(Set.of("tcp://a:2376"), s.lostHosts());
        assertTrue(s.current().toJson().path("hosts").get(0).path("lost").asBoolean());
        var e = assertThrows(IllegalArgumentException.class, () -> s.markLost("b", true));
        assertTrue(e.getMessage().contains("not lost"), e.getMessage());
        assertThrows(IllegalArgumentException.class, () -> s.markLost("nope", true));
        s.markLost("a", false);
        assertEquals(2, s.pool().size());
        assertEquals(Set.of(), s.lostHosts());
    }

    @Test
    void theMainHostCannotBeLost() throws Exception {
        DockerHostSettings s = settings("{\"main\":\"a\",\"hosts\":[{\"name\":\"a\",\"host\":\"tcp://a:2376\"},"
                + "{\"name\":\"b\",\"host\":\"tcp://b:2376\"}]}");
        var e = assertThrows(IllegalArgumentException.class, () -> s.markLost("a", true));
        assertTrue(e.getMessage().contains("choose another main host"), e.getMessage());
        assertFalse(s.lost("a"));
        s.markLost("b", true);
        assertEquals("tcp://a:2376", s.forUsers(null).apply("bob").host());
        assertThrows(IllegalArgumentException.class, () -> DockerHostSettings.parse(JSON.readTree(
                "{\"hosts\":[{\"name\":\"a\",\"host\":\"tcp://a:2376\",\"lost\":\"yes\"}]}")));
    }

    @Test
    void anUnknownPlacementOrAnEmptyPoolIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> DockerHostSettings.parse(JSON.readTree(
                "{\"placement\":\"random\",\"hosts\":[{\"name\":\"a\",\"host\":\"tcp://a:2376\"}]}")));
        assertThrows(IllegalArgumentException.class, () -> DockerHostSettings.parse(JSON.readTree(
                "{\"placement\":\"least-loaded\",\"hosts\":[]}")));
    }
}
