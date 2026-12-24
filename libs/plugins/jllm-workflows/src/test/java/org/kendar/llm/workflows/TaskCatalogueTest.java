package org.kendar.llm.workflows;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class TaskCatalogueTest {
    @TempDir
    Path dir;

    private static TaskDef task(String s) {
        return TaskDef.parse(s.replace('\'', '"'));
    }

    private static JsonNode j(String s) {
        return Json.parse(s.replace('\'', '"'));
    }

    private static final String GREET = "{'name':'%s','version':%d,'description':'d','agent':'a','system':'You help {{who}}.',"
            + "'vars':{'who':{},'tone':{'default':'kind'}},'prompt':'Greet {{who}} in a {{tone}} way','answer':'text'}";

    private final List<String> prompts = new ArrayList<>();
    private final List<String> systems = new ArrayList<>();

    private Workflows wf(Registry reg) {
        Map<String, Set<String>> roles = Map.of("root", Set.of("admin"), "ann", Set.of("user"), "bob", Set.of("user"));
        return new Workflows(reg, new RunStore.Files(dir.resolve("runs")), new FlowStore.Files(dir.resolve("flows")),
                new TaskStore.Files(dir.resolve("tasks")), u -> roles.getOrDefault(u, Set.of()), () -> "admin", null);
    }

    private Registry reg() {
        return new Registry().model(Models.text(c -> {
            prompts.add(c.prompt());
            systems.add(c.system());
            return "hello";
        }));
    }

    @Test
    void runsOneTaskWithoutAFlowAndSubstitutesVariables() {
        var w = wf(reg());
        w.saveTask("ann", "personal", task(GREET.formatted("greet", 1)));
        var r = w.startTask("ann", "greet", null, 1, j("{'who':'Bob','tone':'dry'}"));
        assertEquals(FlowEngine.Status.COMPLETED, r.status());
        assertEquals("hello", r.result().asText());
        assertEquals("Greet Bob in a dry way", prompts.get(0));
        assertEquals("You help Bob.", systems.get(0));
        // defaults fill the gaps; the run belongs to the user
        w.startTask("ann", "greet", null, null, j("{'who':'Eve'}"));
        assertEquals("Greet Eve in a kind way", prompts.get(1));
        assertEquals(2, w.runs("ann").size());
        assertTrue(w.runs("bob").isEmpty());
    }

    @Test
    void aTypedTaskReturnsTheStructuredAnswer() {
        var reg = new Registry().model(Models.text(c -> "{\"n\":3}"));
        var w = wf(reg);
        w.saveTask("ann", "personal", task("{'name':'t','version':1,'agent':'a','prompt':'go','clarify':false,"
                + "'answer':{'jsonSchema':{'type':'object','required':['n'],'properties':{'n':{'type':'integer'}}}}}"));
        var r = w.startTask("ann", "t", null, null, null);
        assertEquals(3, r.result().path("n").asInt());
    }

    @Test
    void valuesAreSubstitutedOnceAndNeverReadAsTemplates() {
        var w = wf(reg());
        w.saveTask("ann", "personal", task(GREET.formatted("greet", 1)));
        String evil = "{{input.who}} {{steps.x}} {{user}} {{runId}}";
        w.startTask("ann", "greet", null, null, Json.M.createObjectNode().put("who", evil));
        assertEquals("Greet " + evil + " in a kind way", prompts.get(0));
        assertEquals("You help " + evil + ".", systems.get(0));
    }

    @Test
    void variableMisuseIsRefused() {
        var w = wf(reg());
        w.saveTask("ann", "personal", task(GREET.formatted("greet", 1)));
        assertThrows(FlowException.class, () -> w.startTask("ann", "greet", null, null, j("{'tone':'x'}"))); // who missing
        assertThrows(FlowException.class, () -> w.startTask("ann", "greet", null, null, j("{'who':'a','other':'b'}")));
        assertThrows(FlowException.class, () -> w.startTask("ann", "greet", null, null, j("{'who':{'a':1}}")));
        assertThrows(FlowException.class, () -> w.startTask("ann", "greet", null, null,
                Json.M.createObjectNode().put("who", "x".repeat(TaskDef.MAX_VALUE + 1))));
        assertTrue(prompts.isEmpty());
    }

    @Test
    void templateProblemsAreFoundAtSaveTime() {
        var w = wf(reg());
        String base = "{'name':'t','version':1,'agent':'a','vars':{'a':{}},'prompt':'%s'}";
        for (String bad : new String[]{"{{b}}", "{{input.a}}", "{{steps.x}}", "{{ }}", "{{a", "{{a.b}}"}) {
            assertFalse(w.validateTask("ann", "personal", task(base.formatted(bad))).isEmpty(), bad);
        }
        assertTrue(w.validateTask("ann", "personal", task(base.formatted("{{ a }}"))).isEmpty());
    }

    @Test
    void namesAndFieldsAreValidated() {
        var w = wf(reg());
        for (String bad : new String[]{"../x", "a/b", "a\\\\b", ".hidden", "", "x".repeat(65), "a b", "c:d"}) {
            assertFalse(w.validateTask("ann", "personal", task(GREET.formatted(bad, 1))).isEmpty(), bad);
            assertThrows(FlowException.class, () -> w.resolveTask("ann", bad, "personal"));
            assertThrows(FlowException.class, () -> w.deleteTask("ann", "personal", bad));
        }
        assertFalse(w.validateTask("ann", "personal", task(GREET.formatted("ok", 0))).isEmpty());
        assertFalse(w.validateTask("ann", "personal", task(GREET.formatted("ok", 1).replace("'agent'", "'agnt'"))).isEmpty());
        assertThrows(FlowException.class, () -> w.saveTask("ann", "elsewhere", task(GREET.formatted("ok", 1))));
        assertEquals(0, dir.resolve("tasks").toFile().list() == null ? 0 : dir.resolve("tasks").toFile().list().length);
    }

    @Test
    void aSchemaProblemBlocksTheSave() {
        var w = wf(reg());
        var t = task("{'name':'t','version':1,'agent':'a','prompt':'go','answer':{'jsonSchema':{'$ref':'http://x/y'}}}");
        assertThrows(FlowException.class, () -> w.saveTask("ann", "personal", t));
    }

    @Test
    void aChangedTaskNeedsAHigherVersion() {
        var w = wf(reg());
        w.saveTask("ann", "personal", task(GREET.formatted("greet", 2)));
        w.saveTask("ann", "personal", task(GREET.formatted("greet", 2))); // identical: fine
        assertThrows(FlowException.class, () -> w.saveTask("ann", "personal",
                task(GREET.formatted("greet", 2).replace("Greet", "Hail"))));
        assertThrows(FlowException.class, () -> w.saveTask("ann", "personal", task(GREET.formatted("greet", 1))));
        w.saveTask("ann", "personal", task(GREET.formatted("greet", 3).replace("Greet", "Hail")));
        assertEquals(3, w.resolveTask("ann", "greet", "personal").version());
        // a caller that expects another version is refused
        assertThrows(FlowException.class, () -> w.startTask("ann", "greet", null, 2, j("{'who':'x'}")));
        assertEquals(FlowEngine.Status.COMPLETED, w.startTask("ann", "greet", null, 3, j("{'who':'x'}")).status());
    }

    @Test
    void personalTasksArePrivateAndGlobalOnesAreManagedByAdministrators() {
        var w = wf(reg());
        w.saveTask("ann", "personal", task(GREET.formatted("mine", 1)));
        w.saveTask("root", "global", task(GREET.formatted("shared", 1)));
        assertThrows(FlowException.class, () -> w.saveTask("ann", "global", task(GREET.formatted("x", 1))));
        assertThrows(FlowException.class, () -> w.deleteTask("ann", "global", "shared"));
        assertEquals(2, w.listTasks("ann").size());
        assertEquals(1, w.listTasks("bob").size());
        assertThrows(FlowException.class, () -> w.resolveTask("bob", "mine", null));
        assertThrows(FlowException.class, () -> w.startTask("bob", "mine", null, null, j("{'who':'x'}")));
        assertEquals(FlowEngine.Status.COMPLETED, w.startTask("bob", "shared", null, null, j("{'who':'x'}")).status());
        w.deleteTask("bob", "personal", "mine"); // bob's own space: nothing there, ann's task is untouched
        assertEquals("mine", w.resolveTask("ann", "mine", null).name());
        var ownEntry = w.listTasks("ann").stream().filter(e -> e.name().equals("shared")).findFirst().orElseThrow();
        assertFalse(ownEntry.canEdit());
        w.deleteTask("root", "global", "shared");
        assertEquals(1, w.listTasks("ann").size());
    }

    @Test
    void roleRestrictedGlobalTaskIsHiddenFromOthers() {
        var w = wf(reg());
        w.saveTask("root", "global", task(GREET.formatted("sec", 1).replace("'description'", "'roles':['finance'],'description'")));
        assertTrue(w.listTasks("ann").isEmpty());
        assertThrows(FlowException.class, () -> w.startTask("ann", "sec", null, null, j("{'who':'x'}")));
        assertEquals(1, w.listTasks("root").size());
    }

    @Test
    void anActionOfAGlobalTaskMustBeAllowedForEveryoneItIsSharedWith() {
        var reg = reg().action("pay", c -> Json.parse("{}")).restrict("pay", "finance");
        var w = wf(reg);
        String t = "{'name':'p','version':1,'before':'pay','agent':'a','prompt':'go'}";
        assertThrows(FlowException.class, () -> w.saveTask("root", "global", task(t)));
        w.saveTask("ann", "personal", task(t));
    }

    @Test
    void sameNameInBothScopesNeedsAScope() {
        var w = wf(reg());
        w.saveTask("root", "global", task(GREET.formatted("dup", 1)));
        w.saveTask("ann", "personal", task(GREET.formatted("dup", 1)));
        assertThrows(FlowException.class, () -> w.resolveTask("ann", "dup", null));
        assertEquals("personal", w.resolveTask("ann", "dup", "personal").scope());
    }

    @Test
    void aTaskThatAsksWaitsLikeAnyRun() {
        var reg = new Registry().model(Models.text(c -> c.prompt().contains("The user answered") ? "done" : "Which one should I use?")).classifier((p, s, u) -> "ask");
        var w = wf(reg);
        w.saveTask("ann", "personal", task("{'name':'q','version':1,'agent':'a','prompt':'go'}"));
        var r = w.startTask("ann", "q", null, null, null);
        assertEquals(FlowEngine.Status.WAITING, r.status());
        var done = w.answer("ann", r.runId(), j("'the first'"));
        assertEquals(FlowEngine.Status.COMPLETED, done.status());
    }

    @Test
    void storesRoundTrip() {
        for (TaskStore s : new TaskStore[]{new TaskStore.Memory(), new TaskStore.Files(dir.resolve("t2"))}) {
            s.save("personal", "ann", task(GREET.formatted("a", 1)));
            s.save("global", null, task(GREET.formatted("g", 1)));
            assertEquals(1, s.listPersonal("ann").size());
            assertEquals(1, s.listGlobal().size());
            assertTrue(s.get("personal", "bob", "a").isEmpty());
            assertThrows(FlowException.class, () -> s.get("personal", "ann", "../a"));
            if (s instanceof TaskStore.Files) assertThrows(FlowException.class, () -> s.listPersonal("../bob"));
            s.delete("personal", "ann", "a");
            assertTrue(s.get("personal", "ann", "a").isEmpty());
        }
    }
}
