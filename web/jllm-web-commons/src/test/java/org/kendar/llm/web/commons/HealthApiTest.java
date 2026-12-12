package org.kendar.llm.web.commons;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.AgentHarness;
import org.kendar.llm.harness.sandbox.DockerCommandRunner;

import javax.sql.DataSource;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class HealthApiTest {

    private static HealthApi.Check up(String name) {
        return new HealthApi.Check(name, () -> null);
    }

    private static HealthApi.Check down(String name, String error) {
        return new HealthApi.Check(name, () -> {
            throw new HealthApi.CheckFailed(error);
        });
    }

    private static HealthApi api(HealthApi.Check... checks) {
        return new HealthApi(List.of(checks), Duration.ofSeconds(2));
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> checks(Map<String, Object> detail) {
        return (List<Map<String, Object>>) detail.get("checks");
    }


    @Test
    void anUnexpectedFailureShowsItsTypeNotItsMessage() {
        HealthApi.Check leaky = new HealthApi.Check("db", () -> {
            throw new IOException("jdbc:postgresql://10.1.2.3/secret refused");
        });
        Map<String, Object> d = api(leaky).detail();
        assertEquals("IOException", checks(d).get(0).get("error"));
        assertFalse(d.toString().contains("10.1.2.3"));
    }

    @Test
    void liveIsUp() {
        assertEquals(Map.of("status", "up"), api(down("x", "boom")).live());
    }

    @Test
    void readyWhenEveryCheckIsUp() {
        Reply<Map<String, Object>> r = api(up("store"), up("provider")).ready();
        assertEquals(200, r.status());
        assertEquals(Map.of("status", "ready"), r.body());
    }

    @Test
    void notReadyIs503AndTheBodyCarriesNoDetail() {
        Reply<Map<String, Object>> r = api(up("store"), down("docker", "tcp://10.1.2.3:2376 refused")).ready();
        assertEquals(503, r.status());
        assertEquals(Map.of("status", "not-ready"), r.body());
        assertFalse(r.body().toString().contains("10.1.2.3"));
        assertFalse(r.body().toString().contains("docker"));
    }

    @Test
    void adminDetailHasStatusDurationAndError() {
        Map<String, Object> d = api(up("store"), down("docker", "refused")).detail();
        assertEquals("not-ready", d.get("status"));
        List<Map<String, Object>> c = checks(d);
        assertEquals("store", c.get(0).get("name"));
        assertEquals("up", c.get(0).get("status"));
        assertNotNull(c.get(0).get("durationMs"));
        assertFalse(c.get(0).containsKey("error"));
        assertEquals("down", c.get(1).get("status"));
        assertEquals("refused", c.get(1).get("error"));
    }

    @Test
    void aSlowCheckIsDownAfterTheTimeout() {
        HealthApi.Check slow = new HealthApi.Check("slow", () -> {
            Thread.sleep(10_000);
            return null;
        });
        HealthApi a = new HealthApi(List.of(slow, up("store")), Duration.ofMillis(100));
        long start = System.nanoTime();
        assertEquals(503, a.ready().status());
        assertTrue(Duration.ofNanos(System.nanoTime() - start).toSeconds() < 5);
        assertTrue(String.valueOf(checks(a.detail()).get(0).get("error")).contains("timed out"));
        assertEquals("up", checks(a.detail()).get(1).get("status"));
    }

    @Test
    void resultsAreCachedForFiveSeconds() {
        AtomicInteger calls = new AtomicInteger();
        AtomicLong clock = new AtomicLong();
        HealthApi a = new HealthApi(List.of(new HealthApi.Check("c", () -> {
            calls.incrementAndGet();
            return null;
        })), Duration.ofSeconds(2), HealthApi.CACHE, clock::get);
        a.ready();
        a.ready();
        a.detail();
        assertEquals(1, calls.get());
        clock.addAndGet(Duration.ofSeconds(6).toNanos());
        a.ready();
        assertEquals(2, calls.get());
    }

    @Test
    void anExtraCheckSuchAsMaintenanceModeMakesTheServerNotReady() {
        boolean[] maintenance = {false};
        HealthApi.Check hook = new HealthApi.Check("maintenance", () -> {
            if (maintenance[0]) throw new HealthApi.CheckFailed("maintenance mode is ON");
            return null;
        });
        assertEquals(200, new HealthApi(List.of(up("store"), hook), Duration.ofSeconds(2)).ready().status());
        maintenance[0] = true;
        assertEquals(503, new HealthApi(List.of(up("store"), hook), Duration.ofSeconds(2)).ready().status());
    }

    // ── the real checks ───────────────────────────────────────────────────────

    private static boolean isUp(HealthApi.Check c) {
        return new HealthApi(List.of(c), Duration.ofSeconds(2)).ready().status() == 200;
    }

    @Test
    void fileStoreUpWhenWritableDownWhenMissing(@TempDir Path dir) {
        assertTrue(isUp(HealthChecks.files(dir)));
        assertFalse(isUp(HealthChecks.files(dir.resolve("missing"))));
    }

    @Test
    void fileStoreDownWhenNotADirectory(@TempDir Path dir) throws IOException {
        Path f = Files.writeString(dir.resolve("f"), "x");
        assertFalse(isUp(HealthChecks.files(f)));
    }

    private static DataSource dataSource(boolean works) {
        return (DataSource) Proxy.newProxyInstance(HealthApiTest.class.getClassLoader(), new Class<?>[]{DataSource.class},
                (p, m, a) -> {
                    if (!m.getName().equals("getConnection")) return null;
                    if (!works) throw new SQLException("connection refused");
                    return Proxy.newProxyInstance(HealthApiTest.class.getClassLoader(), new Class<?>[]{Connection.class},
                            (p2, m2, a2) -> {
                                if (m2.getName().equals("createStatement")) {
                                    return Proxy.newProxyInstance(HealthApiTest.class.getClassLoader(),
                                            new Class<?>[]{Statement.class}, (p3, m3, a3) -> {
                                                if (!m3.getName().equals("executeQuery")) return null;
                                                return Proxy.newProxyInstance(HealthApiTest.class.getClassLoader(),
                                                        new Class<?>[]{ResultSet.class}, (p4, m4, a4) ->
                                                                m4.getName().equals("next") ? Boolean.TRUE : null);
                                            });
                                }
                                return null;
                            });
                });
    }

    @Test
    void sqlStoreUpAndDown() {
        assertTrue(isUp(HealthChecks.sql(dataSource(true))));
        assertFalse(isUp(HealthChecks.sql(dataSource(false))));
    }

    @Test
    void providerDownWithoutADefaultUpWithOne(@TempDir Path dir) {
        AgentHarness harness = Fixtures.harness(dir);
        assertFalse(isUp(HealthChecks.provider(harness)));
        harness.reloadProviders(List.of(), "ollama");
        assertTrue(isUp(HealthChecks.provider(harness)));
    }

    private static DockerCommandRunner runner(int exit, boolean timedOut) {
        return (argv, timeout) -> new DockerCommandRunner.Result("27.0", exit == 0 ? "" : "Cannot connect", exit, timedOut);
    }

    @Test
    void dockerIsSkippedWhenNoRoleUsesIt() {
        DockerCommandRunner never = (argv, timeout) -> {
            throw new AssertionError("must not be called");
        };
        HealthApi a = new HealthApi(List.of(HealthChecks.docker(() -> false, never, Duration.ofSeconds(1))),
                Duration.ofSeconds(2));
        assertEquals(200, a.ready().status());
        assertEquals("up", checks(a.detail()).get(0).get("status"));
    }

    @Test
    void dockerUpAndDownWhenARoleUsesIt() {
        assertTrue(isUp(HealthChecks.docker(() -> true, runner(0, false), Duration.ofSeconds(1))));
        assertFalse(isUp(HealthChecks.docker(() -> true, runner(1, false), Duration.ofSeconds(1))));
        assertFalse(isUp(HealthChecks.docker(() -> true, runner(0, true), Duration.ofSeconds(1))));
        DockerCommandRunner missing = (argv, timeout) -> {
            throw new IOException("docker: not found");
        };
        assertFalse(isUp(HealthChecks.docker(() -> true, missing, Duration.ofSeconds(1))));
    }
}
