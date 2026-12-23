package org.kendar.llm.workflows;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.*;

/** The checklist step: fresh context per item, checks run by the harness, ticks, resume, optional commit. */
class ChecklistTest {
    private static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");

    @TempDir
    Path dir;

    private static JsonNode j(String s) {
        return Json.parse(s.replace('\'', '"'));
    }

    /** A check that passes when the file exists. */
    private static String exists(String file) {
        return WINDOWS ? "if exist " + file + " (exit 0) else (exit 1)" : "test -f " + file;
    }

    private static String touch(String file) {
        return WINDOWS ? "echo x> " + file : "echo x > " + file;
    }

    private String dirJson() {
        return dir.toString().replace("\\", "\\\\");
    }

    private FlowDef flow(String commit) {
        return FlowDef.parse(("""
                {'name':'loop','start':'work','tasks':{'impl':{'agent':'dev','prompt':'Do: {{item.title}}',
                   'answer':'text'}},
                 'steps':{'work':{'type':'checklist','task':'impl','items':['a','b','c'],'maxAttempts':2,
                   'checks':[{'command':'%s','cwd':'%s'}]%s,'next':'end'},
                  'end':{'type':'finish','result':{'n':'{{steps.work.done}}'}}}}""")
                .formatted(exists("{{item.title}}.txt"), dirJson(), commit).replace('\'', '"'));
    }

    private void create(String file) {
        try {
            Files.writeString(dir.resolve(file), "x");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The item named in the prompt "Do: x". */
    private static String itemOf(String prompt) {
        return prompt.substring(4, 5);
    }

    @Test
    void everyItemRunsInAFreshContextAndIsTickedByTheChecks() {
        List<String> titles = new ArrayList<>(), prompts = new ArrayList<>();
        Registry reg = new Registry().commandUsers(u -> true).model(Models.text(c -> {
            titles.add(c.title());
            prompts.add(c.prompt());
            create(itemOf(c.prompt()) + ".txt");
            return "all done, trust me";
        }));
        var r = FlowEngine.simple(reg).run(flow(""), j("{}"), "u");
        assertEquals(FlowEngine.Status.COMPLETED, r.status(), String.valueOf(r.error()));
        assertEquals("3", r.result().path("n").asText());
        assertEquals(3, titles.size());
        assertEquals(3, titles.stream().distinct().count(), "one chat per attempt: " + titles);
        assertTrue(prompts.get(1).contains("[x] a") && prompts.get(1).contains("-> [ ] b"), prompts.get(1));
        assertEquals(3, r.history().stream().filter(e -> e.kind().equals("checklist-tick")).count());
    }

    @Test
    void theModelsClaimIsNotACheck() {
        List<String> prompts = new ArrayList<>();
        Registry reg = new Registry().commandUsers(u -> true).model(Models.text(c -> {
            prompts.add(c.prompt());
            if (!itemOf(c.prompt()).equals("a") || prompts.size() > 1) create(itemOf(c.prompt()) + ".txt");
            return "done"; // always claims success; the first try of item a did nothing
        }));
        var r = FlowEngine.simple(reg).run(flow(""), j("{}"), "u");
        assertEquals(FlowEngine.Status.COMPLETED, r.status(), String.valueOf(r.error()));
        assertTrue(prompts.get(1).contains("did not pass the checks run by the harness"), prompts.get(1));
        assertEquals(2, r.history().stream().filter(e -> e.kind().equals("checklist-attempt")
                && e.detail().startsWith("task 1/3")).count());
        assertEquals(1, r.history().stream().filter(e -> e.kind().equals("checklist-failed")).count());
    }

    @Test
    void anItemThatNeverPassesFailsTheStepAfterMaxAttempts() {
        List<String> prompts = new ArrayList<>();
        Registry reg = new Registry().commandUsers(u -> true).model(Models.text(c -> {
            prompts.add(c.prompt());
            return "done";
        }));
        var r = FlowEngine.simple(reg).run(flow(""), j("{}"), "u");
        assertEquals(FlowEngine.Status.FAILED, r.status());
        assertEquals("LIMIT", r.error().path("kind").asText());
        assertTrue(r.error().path("message").asText().contains("maxAttempts"));
        assertEquals(2, prompts.size());
    }

    @Test
    void aResumeContinuesAtTheFirstUntickedItem() {
        List<String> calls = new ArrayList<>();
        Registry reg = new Registry().commandUsers(u -> true).model(c -> {
            String it = itemOf(c.prompt());
            calls.add(it);
            if (it.equals("b") && !c.approved().contains("pay")) return Models.needsApproval("pay");
            create(it + ".txt");
            return Models.ok("done");
        });
        var e = FlowEngine.simple(reg);
        var r = e.run(flow(""), j("{}"), "u");
        assertEquals(FlowEngine.Status.WAITING, r.status());
        assertEquals(List.of("a", "b"), calls);
        r = e.resume(r.runId(), j("'approve'"), "u");
        assertEquals(FlowEngine.Status.COMPLETED, r.status(), String.valueOf(r.error()));
        assertEquals(List.of("a", "b", "b", "c"), calls, "item a is not done again");
    }

    @Test
    void theCommitIsOffUnlessConfigured() {
        Registry reg = new Registry().commandUsers(u -> true).model(Models.text(c -> {
            create(itemOf(c.prompt()) + ".txt");
            return "done";
        }));
        FlowEngine.simple(reg).run(flow(""), j("{}"), "u");
        assertFalse(Files.exists(dir.resolve("commit-a.txt")));
        String off = ",'commit':{'enabled':false,'command':'" + touch("commit-{{item.title}}.txt") + "','cwd':'"
                + dirJson() + "'}";
        FlowEngine.simple(reg).run(flow(off), j("{}"), "u");
        assertFalse(Files.exists(dir.resolve("commit-a.txt")));
        var r = FlowEngine.simple(reg).run(flow(off.replace("false", "true")), j("{}"), "u");
        assertEquals(FlowEngine.Status.COMPLETED, r.status(), String.valueOf(r.error()));
        assertTrue(Files.exists(dir.resolve("commit-a.txt")) && Files.exists(dir.resolve("commit-c.txt")));
    }

    @Test
    void aFlowWithoutChecksIsRefused() {
        FlowDef f = FlowDef.parse("""
                {"name":"x","start":"w","tasks":{"t":{"agent":"a","prompt":"p"}},
                 "steps":{"w":{"type":"checklist","task":"t","items":["a"],"next":"e"},"e":{"type":"finish"}}}""");
        var problems = FlowValidator.check(f, new Registry());
        assertTrue(problems.stream().anyMatch(p -> p.contains("checks")), problems.toString());
    }

    @Test
    void itemsCanComeFromTheInput() {
        List<String> seen = new ArrayList<>();
        Registry reg = new Registry().commandUsers(u -> true).model(Models.text(c -> {
            seen.add(itemOf(c.prompt()));
            create(itemOf(c.prompt()) + ".txt");
            return "ok";
        }));
        FlowDef f = FlowDef.parse(("""
                {'name':'l','start':'w','tasks':{'t':{'agent':'dev','prompt':'Do: {{item.title}}'}},
                 'steps':{'w':{'type':'checklist','task':'t','itemsFrom':'input.todo',
                   'checks':[{'command':'%s','cwd':'%s'}],'next':'e'},
                  'e':{'type':'finish','result':{'n':'{{steps.w.total}}'}}}}""")
                .formatted(exists("{{item.title}}.txt"), dirJson()).replace('\'', '"'));
        var r = FlowEngine.simple(reg).run(f, j("{'todo':['x',{'title':'y','text':'more'}]}"), "u");
        assertEquals(FlowEngine.Status.COMPLETED, r.status(), String.valueOf(r.error()));
        assertEquals(List.of("x", "y"), seen);
        assertEquals("2", r.result().path("n").asText());
    }

    private FlowDef custom(String extra) {
        return FlowDef.parse(("""
                {'name':'l','start':'w','tasks':{'t':{'agent':'dev','prompt':'Do: {{item.title}}'}},
                 'steps':{'w':{'type':'checklist','task':'t','maxAttempts':1,'retries':0,
                   'checks':[{'command':'%s','cwd':'%s'}],%s,'next':'e'},
                  'e':{'type':'finish','result':{'n':'{{steps.w.done}}','s':'{{steps.w.skipped}}'}}}}""")
                .formatted(exists("{{item.title}}.txt"), dirJson(), extra).replace('\'', '"'));
    }

    @Test
    void aMarkdownFileIsTheChecklistAndTicksAreWrittenBack() throws IOException {
        Path md = dir.resolve("todo.md");
        Files.writeString(md, "# Todo\n- [x] a\n- [ ] b\n* [ ] c\nnotes\n");
        List<String> seen = new ArrayList<>();
        Registry reg = new Registry().commandUsers(u -> true).model(Models.text(c -> {
            seen.add(itemOf(c.prompt()));
            create(itemOf(c.prompt()) + ".txt");
            return "ok";
        }));
        String f = "'file':'" + md.toString().replace("\\", "\\\\") + "','tick':'file'";
        var r = FlowEngine.simple(reg).run(custom(f), j("{}"), "u");
        assertEquals(FlowEngine.Status.COMPLETED, r.status(), String.valueOf(r.error()));
        assertEquals(List.of("b", "c"), seen, "a is ticked in the file already");
        assertEquals("# Todo\n- [x] a\n- [x] b\n* [x] c\nnotes\n", Files.readString(md).replace("\r\n", "\n"));
    }

    @Test
    void onFailureSkipGoesOnAndReportsTheSkipped() {
        Registry reg = new Registry().commandUsers(u -> true).model(Models.text(c -> {
            if (!itemOf(c.prompt()).equals("b")) create(itemOf(c.prompt()) + ".txt");
            return "ok";
        }));
        var r = FlowEngine.simple(reg).run(custom("'items':['a','b','c'],'onFailure':'skip'"), j("{}"), "u");
        assertEquals(FlowEngine.Status.COMPLETED, r.status(), String.valueOf(r.error()));
        assertEquals("2", r.result().path("n").asText());
        assertEquals("1", r.result().path("s").asText());
    }

    @Test
    void freshContextOffSharesOneChat() {
        List<String> titles = new ArrayList<>();
        Registry reg = new Registry().commandUsers(u -> true).model(Models.text(c -> {
            titles.add(c.title());
            create(itemOf(c.prompt()) + ".txt");
            return "ok";
        }));
        FlowEngine.simple(reg).run(custom("'items':['a','b'],'freshContext':false"), j("{}"), "u");
        assertEquals(1, titles.stream().distinct().count(), titles.toString());
    }

    @Test
    void perItemChecksOverrideTheGlobalOnes() {
        Registry reg = new Registry().commandUsers(u -> true).model(Models.text(c -> "ok")); // creates nothing: only the item's own check can pass
        String own = "'items':[{'title':'a','checks':[{'command':'" + (WINDOWS ? "exit 0" : "true") + "'}]}]";
        var r = FlowEngine.simple(reg).run(custom(own), j("{}"), "u");
        assertEquals(FlowEngine.Status.COMPLETED, r.status(), String.valueOf(r.error()));
    }

    @Test
    void badChecklistConfigIsRefused() {
        for (String bad : new String[]{"'items':['a'],'onFailure':'x'", "'items':['a'],'tick':'file'",
                "'items':['a'],'freshContext':'no'", "'items':['a'],'file':'x.md'", "'items':['a'],'maxAttempts':0"}) {
            var problems = FlowValidator.check(custom(bad), new Registry());
            assertFalse(problems.isEmpty(), bad);
        }
    }
}
