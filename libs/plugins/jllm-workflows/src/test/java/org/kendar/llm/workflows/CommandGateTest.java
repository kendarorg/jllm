package org.kendar.llm.workflows;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** Shell commands from flows (run-command, checklist checks and commit) are for administrators and granted roles only. */
class CommandGateTest {

    private static final String RUN = """
            {'name':'rc','start':'t','steps':{
              't':{'type':'action','action':'run-command','with':{'command':'echo hi','timeoutSeconds':5},'next':'e'},
              'e':{'type':'finish'}}}""";
    private static final String CHECKS = """
            {'name':'cl','start':'w','tasks':{'impl':{'agent':'dev','prompt':'x','answer':'text'}},'steps':{
              'w':{'type':'checklist','task':'impl','items':['a'],'checks':[{'command':'true'}],'next':'e'},
              'e':{'type':'finish'}}}""";
    private static final String ITEM_CHECKS = """
            {'name':'cl','start':'w','tasks':{'impl':{'agent':'dev','prompt':'x','answer':'text'}},'steps':{
              'w':{'type':'checklist','task':'impl','items':[{'title':'a','checks':[{'command':'true'}]}],'next':'e'},
              'e':{'type':'finish'}}}""";
    private static final String PLAIN = """
            {'name':'p','start':'e','steps':{'e':{'type':'finish'}}}""";

    private static FlowDef flow(String s) {
        return FlowDef.parse(s.replace('\'', '"'));
    }

    private static final Map<String, Set<String>> ROLES = Map.of(
            "root", Set.of("admin"), "dev", Set.of("dev"), "ann", Set.of("staff"));

    private Workflows workflows(java.util.function.Predicate<Set<String>> commandRoles) {
        Registry r = new Registry();
        new BuiltinActions().register(r);
        return new Workflows(r, new RunStore.Memory(), new FlowStore.Memory(), new TaskStore.Memory(),
                u -> ROLES.getOrDefault(u, Set.of()), () -> "admin", null, commandRoles);
    }

    @Test
    void nonAdminCannotSaveCommandFlowsByDefault() {
        Workflows w = workflows(null);
        for (String f : List.of(RUN, CHECKS, ITEM_CHECKS)) {
            assertTrue(w.validate("dev", FlowLibrary.PERSONAL, flow(f)).stream()
                    .anyMatch(p -> p.contains("shell commands")), f);
            var e = assertThrows(FlowException.class, () -> w.save("dev", FlowLibrary.PERSONAL, flow(f)));
            assertEquals(FlowException.Kind.INVALID_FLOW, e.kind());
        }
        assertEquals(List.of(), w.validate("dev", FlowLibrary.PERSONAL, flow(PLAIN)));
    }

    @Test
    void adminMaySave() {
        Workflows w = workflows(null);
        for (String f : List.of(RUN, CHECKS, ITEM_CHECKS)) {
            assertEquals(List.of(), w.validate("root", FlowLibrary.PERSONAL, flow(f)), f);
            assertEquals(List.of(), w.validate("root", FlowLibrary.GLOBAL, flow(f)), f);
        }
    }

    @Test
    void configuredRoleMaySave() {
        Workflows w = workflows(roles -> roles.contains("dev"));
        assertEquals(List.of(), w.validate("dev", FlowLibrary.PERSONAL, flow(RUN)));
        assertEquals(List.of(), w.validate("dev", FlowLibrary.PERSONAL, flow(CHECKS)));
        assertFalse(w.validate("ann", FlowLibrary.PERSONAL, flow(RUN)).isEmpty());
    }

    @Test
    void runTimeDeniesAnOwnerWithoutPermission() {
        Workflows denied = workflows(null);
        var e = assertThrows(FlowException.class, () -> denied.registry().action(BuiltinActions.RUN_COMMAND)
                .run(call("dev")));
        assertEquals(FlowException.Kind.PERMISSION, e.kind());
        assertThrows(FlowException.class, () -> denied.registry().requireCommands("ann"));
        denied.registry().requireCommands("root");
        workflows(roles -> roles.contains("dev")).registry().requireCommands("dev");
    }

    private static Registry.ActionCall call(String user) {
        var with = Json.M.createObjectNode();
        with.put("command", "echo hi");
        return new Registry.ActionCall("run", "step", new FlowContext("run", user, null), null, with, q -> {
            throw new AssertionError();
        });
    }
}
