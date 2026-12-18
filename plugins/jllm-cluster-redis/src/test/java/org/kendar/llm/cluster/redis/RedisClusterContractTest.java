package org.kendar.llm.cluster.redis;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.kendar.llm.cluster.Cluster;
import org.kendar.llm.cluster.ClusterContractTest;
import org.kendar.llm.harness.testsupport.docker.RequiresDocker;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The contract on a real Redis started with Testcontainers; time moves by sleeping. Skipped when no docker daemon
 * answers. Two node ids are two clients of the same server.
 */
@Testcontainers
@RequiresDocker
class RedisClusterContractTest extends ClusterContractTest {

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    private final Map<String, Cluster> nodes = new HashMap<>();

    @Override
    protected Cluster cluster(String nodeId) {
        return nodes.computeIfAbsent(nodeId, id -> {
            Cluster c = RedisClusters.open(new RedisClusterConfig("redis://" + REDIS.getHost() + ":"
                    + REDIS.getMappedPort(6379), null, "test:", Duration.ofSeconds(2)), id);
            RedisClusterSignals signals = (RedisClusterSignals) c.signals();
            await(signals::connected, "the pub/sub connection");
            return c;
        });
    }

    @Override
    protected void advance(Duration d) {
        sleepQuietly(d.toMillis());
    }

    /** As a Redis restarted without persistence. */
    @Override
    protected boolean loseAllKeys() {
        try {
            var r = REDIS.execInContainer("redis-cli", "FLUSHALL");
            assertEquals(0, r.getExitCode(), r.getStderr());
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
        return true;
    }

    @AfterEach
    void close() {
        nodes.values().forEach(Cluster::close);
        nodes.clear();
    }

    @Test
    void pingAnswersAndTheClusterIsShared() {
        Cluster c = cluster("a");
        c.ping();
        assertTrue(c.shared());
        assertEquals(RedisClusters.REDIS, c.backend());
    }

    @Test
    void aSignalReachesTheOtherNode() {
        Cluster a = cluster("node-a");
        Cluster b = cluster("node-b");
        var got = new java.util.concurrent.CopyOnWriteArrayList<String>();
        try (var s = b.signals().subscribe(p + "t", x -> got.add(x.origin() + "/" + x.payload()))) {
            a.signals().publish(p + "t", "hi");
            await(() -> !got.isEmpty(), "the signal on node b");
            assertEquals("node-a/hi", got.get(0));
        }
    }
}
