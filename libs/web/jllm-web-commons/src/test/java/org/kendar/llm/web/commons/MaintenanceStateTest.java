package org.kendar.llm.web.commons;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.identity.Principal;
import org.kendar.llm.harness.settings.FileSettingsSink;
import org.kendar.llm.web.commons.limits.RateLimits;

import java.nio.file.Path;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** The maintenance mode: the gate lets only administrators through, readiness follows, the state survives a restart. */
class MaintenanceStateTest {

    @TempDir
    Path dir;

    private static Gate gate(MaintenanceState state) {
        WebAuthentication auth = new WebAuthentication() {
            @Override
            public Optional<Principal> current(Cookies cookies) {
                return Optional.empty();
            }

            @Override
            public Set<String> openPaths() {
                return Set.of("/api/login");
            }
        };
        return new Gate(auth, (u, c) -> true, null, RateLimits.NONE, state);
    }

    @Test
    void gateRefusesNonAdminsWith503AndRetryAfter() {
        MaintenanceState state = MaintenanceState.none();
        Gate gate = gate(state);
        var alice = new Fixtures.User("alice", false);
        var admin = new Fixtures.User("admin", true);
        assertTrue(gate.decide("/api/chat", alice).allowed(), "off: everyone");

        state.enter("restoring");
        assertEquals(MaintenanceState.Mode.ENTERING, state.mode());
        Gate.Decision d = gate.decide("/api/chat", alice);
        assertEquals(503, d.status());
        assertEquals("maintenance", d.message());
        assertEquals(MaintenanceState.RETRY_AFTER_SECONDS, d.retryAfter());
        assertTrue(gate.decide("/api/admin/backups", admin).allowed(), "administrators stay served");
        assertEquals(401, gate.decide("/api/chat", null).status(), "nobody signed in is still asked to sign in");
        assertTrue(gate.decide("/api/login", null).allowed(), "the sign-in page stays open");
        assertTrue(gate.decide("/api/health/ready", null).allowed());
        assertTrue(gate.decide(MaintenanceState.PUBLIC_PATH, null).allowed(), "the message is public");

        state.on();
        assertEquals(503, gate.decide("/api/chat", alice).status());
        state.leave();
        assertTrue(gate.decide("/api/chat", alice).allowed());
    }

    @Test
    void readinessIsNotReadyWhileActive() throws Exception {
        MaintenanceState state = MaintenanceState.none();
        var check = HealthChecks.maintenance(state);
        assertNull(check.probe().run());
        state.enter(null);
        var e = assertThrows(HealthApi.CheckFailed.class, () -> check.probe().run());
        assertTrue(e.getMessage().contains("ENTERING"));
        state.on();
        assertThrows(HealthApi.CheckFailed.class, () -> check.probe().run());
        state.leave();
        assertNull(check.probe().run());
    }

    @Test
    void theStateSurvivesARestartAndNeverLeavesByItself() {
        Path file = dir.resolve("stored-settings.json");
        MaintenanceState a = new MaintenanceState(new FileSettingsSink(file));
        a.enter("restore");
        assertEquals(MaintenanceState.Mode.ENTERING, a.mode());

        // the process died in the middle of entering: nothing drains any more, so it comes back ON
        MaintenanceState b = new MaintenanceState(new FileSettingsSink(file));
        assertEquals(MaintenanceState.Mode.ON, b.mode());
        assertEquals("restore", b.view().message());
        assertNotNull(b.view().since());

        MaintenanceState c = new MaintenanceState(new FileSettingsSink(file));
        assertEquals(MaintenanceState.Mode.ON, c.mode(), "a second restart does not leave it either");
        c.leave();
        assertEquals(MaintenanceState.Mode.OFF, new MaintenanceState(new FileSettingsSink(file)).mode());
    }

    @Test
    void anotherNodeSeesTheChangeOnRefresh() {
        Path file = dir.resolve("stored-settings.json");
        MaintenanceState a = new MaintenanceState(new FileSettingsSink(file));
        MaintenanceState b = new MaintenanceState(new FileSettingsSink(file));
        a.enter("x");
        a.on();
        b.refresh();
        assertEquals(MaintenanceState.Mode.ON, b.mode());
        a.leave();
        b.refresh();
        assertEquals(MaintenanceState.Mode.OFF, b.mode());
    }
}
