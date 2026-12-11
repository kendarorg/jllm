package org.kendar.llm.web;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.kendar.llm.harness.testsupport.docker.RequiresDocker;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;

/** The {@link BackupRestoreTest} round trip on a real PostgreSQL (Testcontainers; skipped without Docker); source and target are two databases. */
@Testcontainers
@RequiresDocker
class PostgresBackupRestoreTest {

    @Container
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");

    @TempDir
    Path tmp;

    @Test
    void aPopulatedInstanceRestoresIntoAnEmptyOne() throws Exception {
        BackupRestoreTest t = new BackupRestoreTest();
        t.tmp = tmp;
        t.sqlArgs = this::database;
        t.roundTrip("sql");
    }

    private String[] database(String name) {
        String db = "t" + Long.toString(System.nanoTime(), 36);
        try (Connection c = DriverManager.getConnection(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
             var st = c.createStatement()) {
            st.execute("CREATE DATABASE " + db);
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot create the test database", e);
        }
        return new String[]{"--jllm.sql.url=jdbc:postgresql://" + PG.getHost() + ":" + PG.getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT) + "/" + db,
                "--jllm.sql.user=" + PG.getUsername(), "--jllm.sql.password=" + PG.getPassword()};
    }
}
