package org.kendar.llm.harness.agent;

import org.kendar.llm.cluster.Cluster;
import org.kendar.llm.cluster.redis.RedisClusterConfig;
import org.kendar.llm.cluster.redis.RedisClusters;
import org.kendar.llm.harness.testsupport.docker.RequiresDocker;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ClusterRunsTest} on a real Redis started with Testcontainers: each node is a client of its own. Skipped when
 * no docker daemon answers.
 */
@Testcontainers
@RequiresDocker
class RedisClusterRunsTest extends ClusterRunsTest {

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    /** Keys of one test apart from those of the others. */
    private final String prefix = "runs-" + UUID.randomUUID() + ":";
    private final List<Cluster> opened = new ArrayList<>();

    @Override
    protected Cluster node(String nodeId) {
        Cluster c = RedisClusters.open(new RedisClusterConfig("redis://" + REDIS.getHost() + ":"
                + REDIS.getMappedPort(6379), null, prefix, Duration.ofSeconds(2)), nodeId);
        opened.add(c);
        listening(c);
        return c;
    }

    /** Waits until the node hears signals (its pub/sub connection is up). */
    private static void listening(Cluster c) {
        CountDownLatch heard = new CountDownLatch(1);
        try (var s = c.signals().subscribe("probe", x -> heard.countDown())) {
            for (int i = 0; i < 100 && heard.getCount() > 0; i++) {
                c.signals().publish("probe", "");
                heard.await(100, TimeUnit.MILLISECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        assertTrue(heard.getCount() == 0, "the pub/sub connection of the node");
    }

    @Override
    protected void closeNodes() {
        opened.forEach(Cluster::close);
    }
}
