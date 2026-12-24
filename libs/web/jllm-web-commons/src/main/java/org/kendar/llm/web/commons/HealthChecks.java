package org.kendar.llm.web.commons;

import org.kendar.llm.harness.AgentHarness;
import org.kendar.llm.harness.HarnessConfig;
import org.kendar.llm.harness.sandbox.DockerCommandRunner;

import javax.sql.DataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.function.BooleanSupplier;

/** The checks of {@link HealthApi}. */
public final class HealthChecks {

    private HealthChecks() {
    }

    /** SQL store: {@code SELECT 1}. */
    public static HealthApi.Check sql(DataSource ds) {
        return new HealthApi.Check("store", () -> {
            try (Connection c = ds.getConnection(); Statement s = c.createStatement();
                 ResultSet r = s.executeQuery("SELECT 1")) {
                if (!r.next()) throw new HealthApi.CheckFailed("SELECT 1 returned nothing");
            }
            return "sql";
        });
    }

    /** File store: the data directory exists and a file can be created in it. */
    public static HealthApi.Check files(Path dir) {
        return new HealthApi.Check("store", () -> {
            if (!Files.isDirectory(dir)) throw new HealthApi.CheckFailed("The data directory does not exist");
            Path probe = Files.createTempFile(dir, ".health", ".tmp");
            Files.deleteIfExists(probe);
            return "file";
        });
    }

    /**
     * The workspace snapshot store answers ({@code ping}: the folder is writable, the bucket or the restic repository
     * is reached), when {@code used} says a role runs in a container: without it no container workspace is kept.
     */
    public static HealthApi.Check snapshots(BooleanSupplier used, org.kendar.llm.web.commons.admin.SnapshotStoreSettings store) {
        return new HealthApi.Check("snapshots", () -> {
            if (!used.getAsBoolean()) return "not used by any role";
            var st = store.status();
            if (!st.ok()) throw new HealthApi.CheckFailed("The " + st.backend() + " snapshot store does not answer: " + st.error());
            return st.backend();
        });
    }

    /** Not ready while the maintenance mode is entering or on. */
    public static HealthApi.Check maintenance(MaintenanceState state) {
        return new HealthApi.Check("maintenance", () -> {
            if (state.active()) throw new HealthApi.CheckFailed("maintenance mode " + state.mode());
            return null;
        });
    }

    /**
     * A provider is configured and known to the catalog (no call to the provider): the default one chosen in admin or,
     * without it, the one the server started with ({@code jllm.provider}, which wins over the admin choice).
     */
    public static HealthApi.Check provider(AgentHarness harness) {
        return new HealthApi.Check("provider", () -> {
            String name = harness.defaultProvider();
            if (name == null || name.isBlank()) name = harness.currentProvider();
            if (name == null || name.isBlank()) throw new HealthApi.CheckFailed("No default provider is configured");
            if (harness.providers().find(name) == null && !org.kendar.llm.harness.llm.ProviderCatalog.isBuiltIn(name)) {
                throw new HealthApi.CheckFailed("The provider " + name + " is not known");
            }
            return null;
        });
    }

    /**
     * The main Docker host answers, when {@code used} says a role runs in a container ({@code docker version} of the
     * main host: the CLI reaches the daemon over whatever {@code DOCKER_HOST} or context says, TLS included).
     */
    public static HealthApi.Check docker(BooleanSupplier used, DockerCommandRunner runner, Duration timeout) {
        String binary = HarnessConfig.defaults().sandbox().docker().binary();
        return new HealthApi.Check("docker", () -> {
            if (!used.getAsBoolean()) return "not used by any role";
            DockerCommandRunner.Result r = runner.run(
                    List.of(binary, "version", "--format", "{{.Server.Version}}"), timeout);
            if (r.timedOut()) throw new HealthApi.CheckFailed("The Docker host did not answer");
            if (r.exitCode() != 0) throw new HealthApi.CheckFailed("The Docker host is not reachable: " + r.stderr().strip());
            return null;
        });
    }
}
