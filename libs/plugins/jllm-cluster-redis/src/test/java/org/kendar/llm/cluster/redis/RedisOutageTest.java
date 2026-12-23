package org.kendar.llm.cluster.redis;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.kendar.llm.cluster.Cluster;
import org.kendar.llm.cluster.ClusterUnavailableException;
import org.kendar.llm.cluster.SharedCounters;

import java.io.IOException;
import java.net.ServerSocket;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Redis down (nothing listens on the port): every port says so with {@link ClusterUnavailableException}, at once,
 * and the node still builds its cluster. No docker needed.
 */
class RedisOutageTest {

    private final Cluster cluster = RedisClusters.open(new RedisClusterConfig("redis://127.0.0.1:" + freePort(), null,
            null, Duration.ofMillis(500)), "node-down");

    private static int freePort() {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @AfterEach
    void close() {
        cluster.close();
    }

    @Test
    void readinessFails() {
        assertThrows(ClusterUnavailableException.class, cluster::ping);
    }

    @Test
    void everyCallThatDoesNotReachRedisIsCounted() {
        long before = cluster.errorCount();
        assertThrows(ClusterUnavailableException.class, cluster::ping);
        assertThrows(ClusterUnavailableException.class, () -> cluster.expiring().get("k"));
        org.junit.jupiter.api.Assertions.assertTrue(cluster.errorCount() >= before + 2, "errors: " + cluster.errorCount());
    }

    @Test
    void expiringStoreFails() {
        assertThrows(ClusterUnavailableException.class, () -> cluster.expiring().put("k", "v", Duration.ofMinutes(1)));
        assertThrows(ClusterUnavailableException.class, () -> cluster.expiring().take("k"));
        assertThrows(ClusterUnavailableException.class, () -> cluster.expiring().keys("k", 10));
    }

    @Test
    void countersFail() {
        assertThrows(ClusterUnavailableException.class, () -> cluster.counters().add("k", 1, Duration.ofMinutes(1)));
        assertThrows(ClusterUnavailableException.class, () -> cluster.counters().bucket("k",
                SharedCounters.BucketOp.TAKE, 1, Duration.ofMinutes(1), 1));
    }

    @Test
    void leasesFailAndTheLeaderSkips() {
        assertThrows(ClusterUnavailableException.class, () -> cluster.locks().acquire("l", "me", Duration.ofMinutes(1)));
        assertFalse(cluster.runAsLeader("job", Duration.ofMinutes(1), () -> fail("must not run")));
    }

    @Test
    void signalsAndEventsFail() {
        try (var s = cluster.signals().subscribe("t", x -> { })) {
            assertNotNull(s, "a listener can register while Redis is down");
        }
        assertThrows(ClusterUnavailableException.class, () -> cluster.signals().publish("t", "x"));
        assertThrows(ClusterUnavailableException.class, () -> cluster.events().append("s", "x", Duration.ofMinutes(1)));
        assertThrows(ClusterUnavailableException.class, () -> cluster.events().read("s", null, 10));
    }

    @Test
    void configIsChecked() {
        assertThrows(IllegalArgumentException.class, () -> new RedisClusterConfig(null, null, null, null));
        assertThrows(IllegalArgumentException.class, () -> new RedisClusterConfig("http://x", null, null, null));
        var c = new RedisClusterConfig("redis://user:secret@host:6379/0", "", null, null);
        assertEquals("redis://***@host:6379/0", c.safeUrl());
        assertEquals(RedisClusterConfig.DEFAULT_PREFIX, c.prefix());
        assertNull(c.password());
    }
}
