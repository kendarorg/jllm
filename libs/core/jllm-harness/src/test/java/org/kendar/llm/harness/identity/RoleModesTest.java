package org.kendar.llm.harness.identity;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.kendar.llm.harness.auth.UserPolicy;
import org.kendar.llm.harness.permission.PermissionMode;
import org.kendar.llm.harness.sandbox.ShellPaths;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class RoleModesTest {

    private static final ObjectMapper M = new ObjectMapper();

    private static Role role(String approval, Map<String, com.fasterxml.jackson.databind.JsonNode> settings) {
        return new Role("r", List.of("*"), false, approval, false, Map.of(), settings);
    }

    private static Role unattended(String approval, List<String> tools) {
        return new Role("night", tools, false, approval, true, Map.of(), Map.of());
    }

    @Test
    void aRoleWithoutSettingsAllowsEveryModeAndIsAttended() {
        Role r = role("ask", Map.of());
        assertNull(r.allowedModes());
        assertFalse(r.unattended());
        UserPolicy p = r.policy();
        for (PermissionMode m : PermissionMode.values()) assertTrue(p.allowsMode(m));
        assertFalse(p.unattended());
        assertFalse(p.alwaysAsk());
    }

    @Test
    void allowedModesAndUnattendedComeFromTheRoleSettings() throws Exception {
        Role r = new Role("r", List.of("read_file"), false, "whitelist", true, Map.of(),
                Map.of(Role.ALLOWED_MODES, M.readTree("[\"plan\",\"default\"]")));
        UserPolicy p = r.policy();
        assertEquals(Set.of(PermissionMode.PLAN, PermissionMode.DEFAULT), r.allowedModes());
        assertTrue(p.allowsMode(PermissionMode.PLAN));
        assertFalse(p.allowsMode(PermissionMode.AUTO));
        assertFalse(p.allowsMode(PermissionMode.EDIT));
        assertTrue(p.unattended());
        assertTrue(p.whitelist());
        assertFalse(p.alwaysAsk());
        assertEquals(PermissionMode.DEFAULT, p.clampMode(PermissionMode.AUTO));
        assertEquals(PermissionMode.PLAN, p.clampMode(PermissionMode.PLAN));
    }

    @Test
    void anInvalidStoredModeListAllowsOnlyDefault() throws Exception {
        Role r = role("ask", Map.of(Role.ALLOWED_MODES, M.readTree("[\"turbo\"]")));
        assertEquals(Set.of(PermissionMode.DEFAULT), r.allowedModes());
        assertThrows(IllegalArgumentException.class, () -> Role.modes(M.readTree("[]")));
        assertThrows(IllegalArgumentException.class, () -> Role.modes(M.readTree("\"auto\"")));
        assertEquals("[\"default\",\"plan\"]", Role.modesJson(Role.modes(M.readTree("[\"plan\",\"DEFAULT\"]"))).toString());
    }

    @Test
    void approvalAlwaysIsAccepted() {
        assertTrue(role("always", Map.of()).alwaysAsk());
        assertThrows(IllegalArgumentException.class, () -> role("sometimes", Map.of()));
    }

    @Test
    void theShellGuardMessageStatesWhatItChecks() {
        String m = ShellPaths.escapeMessage("../x");
        assertTrue(m.contains("../x") && m.contains("'..'"), m);
        assertFalse(m.contains("every tool"), "it does not promise a jail it does not enforce: " + m);
    }

    @Test
    void anUnattendedRoleMustBeAWhitelist() {
        for (String approval : List.of("ask", "off", "always")) {
            var e = assertThrows(IllegalArgumentException.class, () -> unattended(approval, List.of("read_file")));
            assertTrue(e.getMessage().contains("whitelist"), e.getMessage());
        }
        assertTrue(unattended("whitelist", List.of("read_file")).unattended());
    }

    @Test
    void anUnattendedRoleCannotListAQuestionAskingTool() {
        assertThrows(IllegalArgumentException.class, () -> unattended("whitelist", List.of("read_file", "ask_user")));
        assertThrows(IllegalArgumentException.class, () -> unattended("whitelist", List.of("ask_*")));
        assertThrows(IllegalArgumentException.class, () -> unattended("whitelist", List.of("*")));
        // an attended whitelist may list anything
        assertTrue(new Role("day", List.of("*"), false, "whitelist", false, Map.of(), Map.of()).whitelist());
    }

    @Test
    void anUnknownApprovalFailsWithoutFallback() {
        for (String bad : List.of("Whitelist", "allow", "", "none", "ASK")) {
            assertThrows(IllegalArgumentException.class, () -> role(bad, Map.of()), bad);
        }
        assertEquals("ask", role(null, Map.of()).approval());
    }

    @Test
    void theAdminRoleCannotBeAWhitelistOrUnattended() {
        assertThrows(IllegalArgumentException.class, () -> Role.admin("whitelist", Map.of(), Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> new Role("admin", List.of("*"), false, "ask", true, Map.of(), Map.of()));
        assertFalse(Role.ADMIN.unattended());
        assertFalse(Role.ADMIN.whitelist());
    }

    @Test
    void unattendedIsNoLongerASettingsKey() throws Exception {
        assertFalse(Role.settingKey("unattended"));
        assertThrows(IllegalArgumentException.class,
                () -> role("ask", Map.of("unattended", M.readTree("true"))));
        assertFalse(role("whitelist", Map.of()).unattended());
        assertTrue(role("whitelist", Map.of()).policy().whitelist());
        assertFalse(role("ask", Map.of()).policy().whitelist());
    }
}
