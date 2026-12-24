package org.kendar.llm.workflows;

import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** The roles a host passes with each call decide which global flows a user sees and may start. */
class RoleSharingTest {

    private static final String FLOW = """
            {"name":"payout","roles":["finance"],"start":"e","steps":{"e":{"type":"finish"}}}""";

    private static WorkflowApiImpl api() {
        Registry r = new Registry();
        new BuiltinActions().register(r);
        WorkflowApiImpl api = WorkflowApiImpl.create(r, new RunStore.Memory(), new FlowStore.Memory(),
                new TaskStore.Memory(), () -> "admin", null);
        // the admin identity is known to the facade through the roles of its own call
        api.list("root", Set.of("admin"));
        api.workflows().save("root", FlowLibrary.GLOBAL, FlowDef.parse(FLOW));
        return api;
    }

    private static boolean sees(WorkflowApiImpl api, String user, Set<String> roles) {
        for (var n : api.list(user, roles)) if ("payout".equals(n.path("name").asText())) return true;
        return false;
    }

    @Test
    void aGlobalFlowSharedWithARoleIsForThatRoleOnly() {
        WorkflowApiImpl api = api();
        assertTrue(sees(api, "ann", Set.of("finance")));
        assertFalse(sees(api, "bob", Set.of("dev")));
        assertFalse(sees(api, "cid", Set.of()));
        assertTrue(sees(api, "root", Set.of("admin")));
    }

    @Test
    void startFollowsTheSameRoles() {
        WorkflowApiImpl api = api();
        api.list("ann", Set.of("finance"));
        assertNotNull(api.workflows().start("ann", "payout", FlowLibrary.GLOBAL, null));
        api.list("bob", Set.of("dev"));
        assertThrows(FlowException.class, () -> api.workflows().start("bob", "payout", FlowLibrary.GLOBAL, null));
    }
}
