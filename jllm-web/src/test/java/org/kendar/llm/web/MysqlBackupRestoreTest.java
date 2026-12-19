package org.kendar.llm.web;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.kendar.llm.harness.testsupport.docker.RequiresDocker;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;

/** The {@link BackupRestoreTest} scenarios (round trip, restore over changes, refusals, rollback after a failure) on a real MySQL (Testcontainers; skipped without Docker); source and target are two databases. */
@Testcontainers
@RequiresDocker
class MysqlBackupRestoreTest {

    private static final String ROOT = "root";

    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4");

    @TempDir
    Path tmp;

    @Test
    void aPopulatedInstanceRestoresIntoAnEmptyOne() throws Exception {
        scenario().roundTrip("sql");
    }

    @Test
    void aRestoreUndoesChangesMadeAfterTheBackup() throws Exception {
        scenario().restoreOverChanges("sql");
    }

    @Test
    void refusalsLeaveTheTargetUnchanged() throws Exception {
        scenario().refusals("sql");
    }

    @Test
    void aFailureMidwayRollsBackAndStaysInMaintenance() throws Exception {
        scenario().failureRollsBack("sql");
    }

    private BackupRestoreTest scenario() {
        BackupRestoreTest t = new BackupRestoreTest();
        t.tmp = tmp;
        t.sqlArgs = this::database;
        return t;
    }

    private String[] database(String name) {
        String db = "t" + Long.toString(System.nanoTime(), 36);
        // the container's root has the same password as its test user, and may create databases
        try (Connection c = DriverManager.getConnection(MYSQL.getJdbcUrl(), ROOT, MYSQL.getPassword());
             var st = c.createStatement()) {
            st.execute("CREATE DATABASE " + db + " CHARACTER SET utf8mb4 COLLATE utf8mb4_bin");
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot create the test database", e);
        }
        return new String[]{"--jllm.sql.url=jdbc:mysql://" + MYSQL.getHost() + ":" + MYSQL.getMappedPort(MySQLContainer.MYSQL_PORT) + "/" + db
                + "?useUnicode=true&characterEncoding=utf8&connectionCollation=utf8mb4_bin",
                "--jllm.sql.user=" + ROOT, "--jllm.sql.password=" + MYSQL.getPassword()};
    }
}
