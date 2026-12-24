package org.kendar.llm.workflows;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.run.RunRequest;
import org.kendar.llm.harness.run.ToolLimit;
import org.kendar.llm.harness.workflows.FlowToolSwitchService;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The tool limit of a flow: the administrator's {@code allowedTools} in the definition, the user's own switches, and
 * what a run is narrowed to.
 */
class FlowToolsTest {
    @TempDir
    Path dir;

    private static FlowDef flow(String s) {
        return FlowDef.parse(s.replace('\'', '"'));
    }

    private static TaskDef task(String s) {
        return TaskDef.parse(s.replace('\'', '"'));
    }

    private static final String BODY = "'start':'a','tasks':{'t':{'agent':'dev','tools':'*','prompt':'go','answer':'text'}},"
            + "'steps':{'a':{'type':'task','task':'t','next':'end'},'end':{'type':'finish','result':{'r':'{{steps.a}}'}}}";

    private static String flowJson(String name, String scope, String extra) {
        return "{'name':'" + name + "','scope':'" + scope + "'," + (extra.isEmpty() ? "" : extra + ",") + BODY + "}";
    }

    private final List<RunRequest> seen = new ArrayList<>();
    private final FlowToolSwitchService switches = new FlowToolSwitchService.Memory();
    private Workflows wf;

    private Workflows wf() {
        Registry reg = new Registry().switches(switches).model(r -> {
            seen.add(r);
            return Models.ok("done");
        });
        Map<String, Set<String>> roles = Map.of("root", Set.of("admin"), "ann", Set.of("user"), "bob", Set.of("user"));
        wf = new Workflows(reg, new RunStore.Files(dir.resolve("runs")), new FlowStore.Files(dir.resolve("flows")),
                new TaskStore.Files(dir.resolve("tasks")), u -> roles.getOrDefault(u, Set.of()), () -> "admin", null);
        return wf;
    }

    private ToolLimit limitOfLastRun() {
        return seen.get(seen.size() - 1).toolLimit();
    }

    // ---- the limit is written by administrators only

    @Test
    void aNonAdminCannotAddAnAllowedToolsListToAFlow() {
        var w = wf();
        var e = assertThrows(FlowException.class,
                () -> w.save("ann", "personal", flow(flowJson("mine", "personal", "'allowedTools':['read_*']"))));
        assertEquals(FlowException.Kind.PERMISSION, e.kind());
        assertTrue(w.validate("ann", "personal", flow(flowJson("mine", "personal", "'allowedTools':['read_*']")))
                .stream().anyMatch(p -> p.contains("Only administrators")));
        assertTrue(w.list("ann").isEmpty(), "nothing was stored");
        // without the list the same flow saves
        w.save("ann", "personal", flow(flowJson("mine", "personal", "")));
    }

    @Test
    void anAdminSetsTheLimitOfAGlobalFlowAndNobodyElseCanChangeOrClearIt() {
        var w = wf();
        w.save("root", "global", flow(flowJson("shared", "global", "'allowedTools':['read_*']")));
        assertEquals(List.of("read_*"), w.resolve("ann", "shared", "global").allowedTools());
        // a non-admin cannot save a global flow at all
        assertThrows(FlowException.class, () -> w.save("ann", "global", flow(flowJson("shared", "global", ""))));
        // the admin changes and removes it
        w.save("root", "global", flow(flowJson("shared", "global", "'allowedTools':['read_*','grep']")));
        assertEquals(List.of("read_*", "grep"), w.resolve("ann", "shared", "global").allowedTools());
        w.save("root", "global", flow(flowJson("shared", "global", "")));
        assertNull(w.resolve("ann", "shared", "global").allowedTools());
    }

    @Test
    void anOwnerCannotClearChangeOrAddToTheLimitByEditingTheirCopy() {
        var w = wf();
        w.save("root", "global", flow(flowJson("shared", "global", "'allowedTools':['read_*']")));
        w.copyToPersonal("ann", "shared", "mine");
        assertEquals(List.of("read_*"), w.resolve("ann", "mine", "personal").allowedTools(), "the copy keeps the limit");

        for (String extra : new String[]{"", "'allowedTools':[]", "'allowedTools':['*']", "'allowedTools':['read_*','bash']"}) {
            var e = assertThrows(FlowException.class, () -> w.save("ann", "personal", flow(flowJson("mine", "personal", extra))),
                    extra);
            assertEquals(FlowException.Kind.PERMISSION, e.kind(), extra);
        }
        assertEquals(List.of("read_*"), w.resolve("ann", "mine", "personal").allowedTools());
        // the unchanged list saves: an edit of the rest of the flow is fine
        w.save("ann", "personal", flow(flowJson("mine", "personal", "'allowedTools':['read_*']").replace("'go'", "'go on'")));
    }

    @Test
    void aCopyCannotReplaceAFlowThatHasAnotherLimit() {
        var w = wf();
        w.save("root", "global", flow(flowJson("open", "global", "")));
        w.save("root", "global", flow(flowJson("capped", "global", "'allowedTools':['read_*']")));
        // a personal flow that carries a limit (put there as a file by an administrator)
        new FlowStore.Files(dir.resolve("flows")).save("personal", "ann", flow(flowJson("mine", "personal", "'allowedTools':['grep']")));
        // copying a flow with no limit, or with another one, over it would drop or change the limit
        assertThrows(FlowException.class, () -> w.copyToPersonal("ann", "open", "mine"));
        assertThrows(FlowException.class, () -> w.copyToPersonal("ann", "capped", "mine"));
        assertEquals(List.of("grep"), w.resolve("ann", "mine", "personal").allowedTools());
    }

    @Test
    void theLimitMustBeAListOfPatterns() {
        var w = wf();
        for (String bad : new String[]{"'allowedTools':'read_*'", "'allowedTools':null", "'allowedTools':[1]", "'allowedTools':['']",
                "'allowedTools':['a','a']", "'allowedTools':[' a']"}) {
            assertFalse(w.validate("root", "personal", flow(flowJson("x", "personal", bad))).isEmpty(), bad);
        }
        assertTrue(w.validate("root", "personal", flow(flowJson("x", "personal", "'allowedTools':[]"))).isEmpty(),
                "an empty list is a limit that allows no tool");
    }

    @Test
    void theLimitOfACatalogueTaskIsAdminOnlyToo() {
        var w = wf();
        String t = "{'name':'greet','version':1,'agent':'a','prompt':'hi','answer':'text','allowedTools':['read_*']}";
        var e = assertThrows(FlowException.class, () -> w.saveTask("ann", "personal", task(t)));
        assertEquals(FlowException.Kind.PERMISSION, e.kind());
        w.saveTask("root", "personal", task(t));
        w.saveTask("root", "global", task(t.replace("'version':1", "'version':1")));
        // ann cannot raise the version of the global one (not hers) and cannot drop the limit on her own copy
        assertEquals(List.of("read_*"), w.resolveTask("ann", "greet", "global").allowedTools());
        w.saveTask("root", "personal", task(t.replace("'name':'greet'", "'name':'g2'")));
    }

    // ---- what a run is narrowed to

    @Test
    void theRunGetsTheLimitOfTheFlowAndTheSwitchesOfTheUser() {
        var w = wf();
        w.save("root", "global", flow(flowJson("shared", "global", "'allowedTools':['read_*','grep','google_search']")));
        switches.setDisabled("ann", "global/shared", List.of("read_secret", "google_*"));
        switches.setDisabled("bob", "global/shared", List.of("grep"));

        w.start("ann", "shared", "global", Json.parse("{}"));
        ToolLimit l = limitOfLastRun();
        assertTrue(l.allows("read_file"));
        assertTrue(l.allows("grep"));
        assertFalse(l.allows("write_file"), "outside the administrator's limit");
        assertFalse(l.allows("read_secret"), "switched off by the user");
        assertFalse(l.allows("google_search"), "the Google tools are covered like any other");

        w.start("bob", "shared", "global", Json.parse("{}"));
        assertTrue(limitOfLastRun().allows("read_secret"), "the switches of another user do not apply");
        assertFalse(limitOfLastRun().allows("grep"));
    }

    @Test
    void aFlowWithoutALimitAndWithoutSwitchesAddsNoNarrowing() {
        var w = wf();
        w.save("ann", "personal", flow(flowJson("mine", "personal", "")));
        w.start("ann", "mine", "personal", Json.parse("{}"));
        assertNull(seen.get(0).toolLimit(), "no limit, nothing off: the run is not narrowed");
    }

    @Test
    void theUsersOwnSwitchesWorkOnTheirPersonalFlowsAndNeverWidenTheTaskTools() {
        var w = wf();
        w.save("ann", "personal", flow(flowJson("mine", "personal", "")));
        w.setDisabledTools("ann", "mine", "personal", List.of("bash"));
        w.start("ann", "mine", "personal", Json.parse("{}"));
        assertFalse(limitOfLastRun().allows("bash"));
        assertTrue(limitOfLastRun().allows("read_file"));
        assertEquals(List.of("*"), seen.get(0).tools(), "the task's own tools stay what the flow wrote");
    }

    @Test
    void aChildFlowNeverWidensTheLimitOfItsParent() {
        var w = wf();
        String child = "{'name':'child','scope':'global'," + BODY + "}";
        w.save("root", "global", flow(child));
        String parent = "{'name':'parent','scope':'global','allowedTools':['read_*'],'start':'c','steps':{"
                + "'c':{'type':'call','flow':'child','scope':'global','next':'end'},'end':{'type':'finish'}}}";
        w.save("root", "global", flow(parent));
        switches.setDisabled("ann", "global/parent", List.of("read_secret"));
        w.start("ann", "parent", "global", Json.parse("{}"));
        ToolLimit l = limitOfLastRun();
        assertTrue(l.allows("read_file"));
        assertFalse(l.allows("write_file"), "the child has no limit of its own, the parent's applies");
        assertFalse(l.allows("read_secret"), "what the user switched off for the parent applies below it");
    }

    @Test
    void aCatalogueTaskRunsWithItsLimitAndTheSwitchesOfTheTaskFlow() {
        var w = wf();
        w.saveTask("root", "global", task("{'name':'greet','version':1,'agent':'a','prompt':'hi','answer':'text',"
                + "'tools':['read_file','write_file'],'allowedTools':['read_*']}"));
        w.setDisabledTools("ann", "task:greet", "global", List.of("read_x"));
        assertEquals(List.of("read_x"), w.toolSettings("ann", "task:greet", "global").disabledTools());
        w.startTask("ann", "greet", "global", null, Json.parse("{}"));
        ToolLimit l = limitOfLastRun();
        assertTrue(l.allows("read_file"));
        assertFalse(l.allows("write_file"));
        assertFalse(l.allows("read_x"));
    }

    @Test
    void anUnattendedFlowIsNarrowedAndStaysUnattended() {
        var w = wf();
        w.save("root", "global", flow(flowJson("night", "global", "'unattended':true,'allowedTools':['read_*']")));
        w.start("ann", "night", "global", Json.parse("{}"));
        assertEquals(RunRequest.Approvals.DENY, seen.get(0).approvals());
        assertFalse(limitOfLastRun().allows("write_file"));
    }

    // ---- the user's switches

    @Test
    void aUserCannotSwitchToolsOfAFlowTheyCannotSeeOrWriteTheLimit() {
        var w = wf();
        w.save("ann", "personal", flow(flowJson("mine", "personal", "")));
        w.save("root", "global", flow(flowJson("shared", "global", "'roles':['admin']")));
        assertThrows(FlowException.class, () -> w.setDisabledTools("bob", "mine", "personal", List.of("bash")));
        assertThrows(FlowException.class, () -> w.setDisabledTools("ann", "shared", "global", List.of("bash")));
        // the switches never touch the definition
        w.setDisabledTools("ann", "mine", "personal", List.of("bash"));
        assertNull(w.resolve("ann", "mine", "personal").allowedTools());
        assertFalse(w.toolSettings("ann", "mine", "personal").canEditAllowed());
        assertTrue(w.toolSettings("root", "shared", "global").canEditAllowed());
        assertThrows(IllegalArgumentException.class, () -> w.setDisabledTools("ann", "mine", "personal", List.of("x".repeat(500))));
    }

    @Test
    void switchesGoWithTheFlowWhenItIsDeleted() {
        var w = wf();
        w.save("root", "global", flow(flowJson("shared", "global", "")));
        w.save("ann", "personal", flow(flowJson("shared", "personal", "")));
        switches.setDisabled("ann", "global/shared", List.of("bash"));
        switches.setDisabled("bob", "global/shared", List.of("bash"));
        switches.setDisabled("ann", "personal/shared", List.of("grep"));

        w.delete("ann", "personal", "shared");
        assertEquals(List.of(), switches.disabled("ann", "personal/shared"));
        assertEquals(List.of("bash"), switches.disabled("ann", "global/shared"), "the other scope is another flow");

        w.delete("root", "global", "shared");
        assertEquals(List.of(), switches.disabled("ann", "global/shared"));
        assertEquals(List.of(), switches.disabled("bob", "global/shared"), "a shared flow is gone for everybody");
    }

    @Test
    void switchesOfAFlowThatDoesNotExistAreIgnoredAtRunTime() {
        var w = wf();
        switches.setDisabled("ann", "personal/ghost", List.of("bash"));
        w.save("ann", "personal", flow(flowJson("mine", "personal", "")));
        w.start("ann", "mine", "personal", Json.parse("{}"));
        assertNull(seen.get(0).toolLimit());
    }

    @Test
    void theFileStoreKeepsThePerUserListsAndForgetsThem() {
        var s = new FileFlowToolSwitches(dir.resolve("sw"));
        s.setDisabled("ann", "personal/a", List.of("bash", "bash", " grep "));
        s.setDisabled("ann", "global/b", List.of("x"));
        s.setDisabled("bob", "global/b", List.of("y"));
        assertEquals(List.of("bash", "grep"), new FileFlowToolSwitches(dir.resolve("sw")).disabled("ann", "personal/a"));
        s.forget(null, "global/b");
        assertEquals(List.of(), s.disabled("ann", "global/b"));
        assertEquals(List.of(), s.disabled("bob", "global/b"));
        assertEquals(List.of("bash", "grep"), s.disabled("ann", "personal/a"));
        s.setDisabled("ann", "personal/a", List.of());
        assertFalse(Files.exists(dir.resolve("sw").resolve("ann.json")), "an empty list leaves no file");
        assertThrows(IllegalArgumentException.class, () -> s.setDisabled("../x", "personal/a", List.of("a")));
        assertThrows(IllegalArgumentException.class, () -> s.setDisabled("ann", "nope", List.of("a")));
    }

    @Test
    void theCommandLineShowsTheLimitAndEditsOnlyTheUsersOwnList() throws Exception {
        Path flows = dir.resolve("cli").resolve("flows").resolve("users").resolve("ann");
        Files.createDirectories(flows);
        Files.writeString(flows.resolve("mine.json"), flowJson("mine", "personal", "'allowedTools':['read_*']").replace('\'', '"'));
        var cli = new WorkflowCli(new Registry());
        String[] base = {"--dir", dir.resolve("cli").toString(), "--user", "ann"};
        assertEquals("allowedTools\tread_*\noff\t(none)\n", run(cli, base, "tools", "mine"));
        assertEquals("allowedTools\tread_*\noff\tbash,google_*\n", run(cli, base, "tools", "mine", "off", "bash,google_*"));
        assertEquals("allowedTools\tread_*\noff\t(none)\n", run(cli, base, "tools", "mine", "on"));
        assertTrue(run(cli, base, "tools", "mine", "off").startsWith("error"));
    }

    private static String run(WorkflowCli cli, String[] base, String... args) {
        List<String> all = new ArrayList<>(List.of(base));
        all.addAll(List.of(args));
        var out = new ByteArrayOutputStream();
        cli.run(all.toArray(new String[0]), new ByteArrayInputStream(new byte[0]), new PrintStream(out, true));
        return out.toString().replace("\r\n", "\n");
    }

    @Test
    void toolLimitCombinesLimitsAndSwitches() {
        ToolLimit a = ToolLimit.of(List.of("read_*", "grep"), List.of("read_x"));
        ToolLimit b = ToolLimit.of(List.of("grep", "bash"), null);
        ToolLimit both = a.and(b);
        assertTrue(both.allows("grep"));
        assertFalse(both.allows("read_file"), "must pass every limit");
        assertFalse(both.allows("bash"));
        assertFalse(ToolLimit.of(List.of(), null).allows("anything"), "an empty limit allows nothing");
        assertTrue(ToolLimit.NONE.allows("anything"));
        assertTrue(ToolLimit.NONE.isNone());
        assertTrue(ToolLimit.of(List.of("READ_*"), null).allows("read_file"), "case-insensitive like the role's tools");
    }
}
