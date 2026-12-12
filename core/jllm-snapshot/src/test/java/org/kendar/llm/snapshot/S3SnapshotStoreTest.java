package org.kendar.llm.snapshot;

import org.junit.jupiter.api.Test;
import org.kendar.llm.harness.testsupport.docker.RequiresDocker;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The contract on MinIO started with Testcontainers; skipped when no docker daemon answers. The image is the
 * community build {@code pgsty/minio}: MinIO no longer publishes {@code minio/minio} on Docker Hub.
 */
@Testcontainers
@RequiresDocker
class S3SnapshotStoreTest extends SnapshotStoreContractTest {

    @Container
    static final GenericContainer<?> MINIO = new GenericContainer<>("pgsty/minio:latest")
            .withEnv("MINIO_ROOT_USER", "jllmtest")
            .withEnv("MINIO_ROOT_PASSWORD", "jllmtest-secret")
            .withCommand("server", "/data")
            .withExposedPorts(9000)
            .waitingFor(Wait.forHttp("/minio/health/ready").forPort(9000));

    private static final String KEY = SnapshotKeys.generate();
    private S3SnapshotStore store;

    static S3Config config(String bucket, String secret) {
        return new S3Config("http://" + MINIO.getHost() + ":" + MINIO.getMappedPort(9000), null, bucket, "jllm/",
                "jllmtest", secret, null, true, null, null);
    }

    @Override
    protected WorkspaceSnapshotStore store() throws IOException {
        if (store == null) {
            store = new S3SnapshotStore(config("snapshots", "jllmtest-secret"), SnapshotKeys.of(KEY, List.of()))
                    .createBucketIfMissing();
        }
        return store;
    }

    @Test
    void wrongCredentialsFailClearly() throws IOException {
        store(); // the bucket exists
        var bad = new S3SnapshotStore(config("snapshots", "wrong-secret"), SnapshotKeys.of(KEY, List.of()));
        IOException e = assertThrows(IOException.class, bad::ping);
        assertTrue(e.getMessage().contains("403"), e.getMessage());
    }

    @Test
    void manyObjectsAreListedAcrossPages() throws IOException {
        // more than one ListObjectsV2 page (1000 keys): 1100 distinct files in one snapshot
        Map<String, byte[]> ws = new java.util.LinkedHashMap<>();
        for (int i = 0; i < 1100; i++) ws.put("f" + i + ".txt", ("content " + i).getBytes());
        String o = owner("pages");
        Snapshot s = store().save(o, new ByteArrayInputStream(zip(ws)));
        S3BlobStore raw = new S3BlobStore(config("snapshots", "jllmtest-secret"));
        int stored = raw.list(o + "/b/").size();
        assertEquals(1100, stored);
        store().save(o, new ByteArrayInputStream(zip(ws)));
        assertEquals(stored, raw.list(o + "/b/").size(), "every file was seen as stored");
        assertEquals(2, raw.list(o + "/s/").size());
        try (SnapshotFile f = store().restore(o, s.id())) {
            assertEquals(1100, unzip(f.open()).size());
        }
        assertEquals(2, store().deleteOwner(o));
    }
}
