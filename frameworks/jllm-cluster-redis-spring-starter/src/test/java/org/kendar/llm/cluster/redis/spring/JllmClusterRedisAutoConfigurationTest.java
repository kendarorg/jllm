package org.kendar.llm.cluster.redis.spring;

import org.junit.jupiter.api.Test;
import org.kendar.llm.cluster.Cluster;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.junit.jupiter.api.Assertions.*;

/** The starter's selection and checks; Redis itself is not reached (the cluster connects lazily). */
class JllmClusterRedisAutoConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(JllmClusterRedisAutoConfiguration.class));

    @Test
    void nothingWithoutRedisSelected() {
        runner.run(c -> assertEquals(0, c.getBeansOfType(Cluster.class).size()));
        runner.withPropertyValues("jllm.cluster=memory").run(c -> assertEquals(0, c.getBeansOfType(Cluster.class).size()));
    }

    @Test
    void redisClusterWithItsNodeId() {
        runner.withPropertyValues("jllm.cluster=redis", "jllm.store=sql", "jllm.cluster.redis.url=redis://127.0.0.1:1",
                "jllm.cluster.node-id=node-7").run(c -> {
            assertNull(c.getStartupFailure());
            Cluster cluster = c.getBean(Cluster.class);
            assertTrue(cluster.shared());
            assertEquals("redis", cluster.backend());
            assertEquals("node-7", cluster.nodeId());
        });
    }

    @Test
    void theFileStoreIsRefused() {
        runner.withPropertyValues("jllm.cluster=redis", "jllm.store=file", "jllm.cluster.redis.url=redis://127.0.0.1:1")
                .run(c -> {
                    assertNotNull(c.getStartupFailure());
                    assertTrue(rootMessage(c.getStartupFailure()).contains("jllm.store=sql"));
                });
    }

    @Test
    void aMissingUrlIsNamed() {
        runner.withPropertyValues("jllm.cluster=redis").run(c -> {
            assertNotNull(c.getStartupFailure());
            assertTrue(rootMessage(c.getStartupFailure()).contains("jllm.cluster.redis.url"));
        });
    }

    private static String rootMessage(Throwable t) {
        while (t.getCause() != null) t = t.getCause();
        return String.valueOf(t.getMessage());
    }
}
