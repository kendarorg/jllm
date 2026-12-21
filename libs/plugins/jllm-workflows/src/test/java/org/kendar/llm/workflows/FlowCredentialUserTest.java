package org.kendar.llm.workflows;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.auth.LoginRequiredException;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** Every model call of a flow, tasks and classifier, carries the user the run is for. */
class FlowCredentialUserTest {
    @TempDir
    Path dir;

    private static FlowDef flow(String s) {
        return FlowDef.parse(s.replace('\'', '"'));
    }

    private static final String TWO_TASKS = """
            {'name':'two','start':'a','tasks':{'t':{'agent':'x','prompt':'work','answer':'text','clarify':false}},
             'steps':{'a':{'type':'task','task':'t','next':'op'},
                      'op':{'type':'decide','by':'user','question':'Go on?','who':'operator','outcomes':{'yes':'b'}},
                      'b':{'type':'task','task':'t','next':'end'},
                      'end':{'type':'finish','result':{'r':'ok'}}}}""";

    @Test
    void tasksAndClassifierOfARunUseItsUserWhateverOtherRunsAreActive() {
        List<String> taskUsers = Collections.synchronizedList(new ArrayList<>());
        List<String> classifierUsers = Collections.synchronizedList(new ArrayList<>());
        java.util.Map<String, java.util.concurrent.atomic.AtomicInteger> calls = new java.util.concurrent.ConcurrentHashMap<>();
        Registry reg = new Registry().model(Models.text(c -> {
            taskUsers.add(c.user());
            // per user, so the interleaving of the two runs does not matter: the first call asks, the second is done
            int n = calls.computeIfAbsent(String.valueOf(c.user()), k -> new java.util.concurrent.atomic.AtomicInteger())
                    .incrementAndGet();
            return n % 2 == 1 ? "Should I use tabs?" : "done";
        })).classifier((p, s, u) -> {
            classifierUsers.add(p);
            return "proceed";
        });
        var engine = FlowEngine.simple(reg);
        FlowDef f = flow("{'name':'c','start':'a','tasks':{'t':{'agent':'x','prompt':'work','answer':'text'}},"
                + "'steps':{'a':{'type':'task','task':'t','next':'end'},'end':{'type':'finish','result':{'r':'ok'}}}}");
        assertEquals(FlowEngine.Status.COMPLETED, engine.run(f, Json.parse("{}"), "alice").status());
        taskUsers.clear();
        classifierUsers.clear();
        calls.clear();
        // two runs at once, for two users
        Thread t1 = new Thread(() -> engine.run(f, Json.parse("{}"), "alice"));
        Thread t2 = new Thread(() -> engine.run(f, Json.parse("{}"), "bob"));
        t1.start();
        t2.start();
        join(t1);
        join(t2);
        assertEquals(2, classifierUsers.size());
        assertEquals(2, classifierUsers.stream().filter("alice"::equals).count() + classifierUsers.stream()
                .filter("bob"::equals).count());
        assertTrue(classifierUsers.contains("alice") && classifierUsers.contains("bob"));
        assertEquals(4, taskUsers.size());
        assertEquals(2, taskUsers.stream().filter("alice"::equals).count());
        assertEquals(2, taskUsers.stream().filter("bob"::equals).count());
    }

    private static void join(Thread t) {
        try {
            t.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    void aResumedRunUsesTheUserOfTheRunNotWhoResumesIt() {
        List<String> users = new ArrayList<>();
        Registry reg = new Registry().model(Models.text(c -> {
            users.add(c.user());
            return "done";
        }));
        var first = new FlowEngine(reg, new RunStore.Files(dir), FlowLibrary.empty());
        var r1 = first.run(flow(TWO_TASKS), Json.parse("{}"), "alice");
        assertEquals(FlowEngine.Status.WAITING, r1.status());
        // another process resumes it, for someone else
        var second = new FlowEngine(reg, new RunStore.Files(dir), FlowLibrary.empty());
        var r2 = second.resume(r1.runId(), Json.parse("\"yes\""), "operator-bob");
        assertEquals(FlowEngine.Status.COMPLETED, r2.status());
        assertEquals(List.of("alice", "alice"), users);
    }

    @Test
    void aClassifierAfterAResumeStillUsesTheUserOfTheRun() {
        List<String> classifierUsers = new ArrayList<>();
        AtomicInteger n = new AtomicInteger();
        Registry reg = new Registry().model(Models.text(c -> n.incrementAndGet() == 1 ? "Which database should I use?" : "done"))
                .classifier((p, s, u) -> {
                    classifierUsers.add(p);
                    return "ask";
                });
        var first = new FlowEngine(reg, new RunStore.Files(dir), FlowLibrary.empty());
        FlowDef f = flow("{'name':'c','start':'a','tasks':{'t':{'agent':'x','prompt':'work','answer':'text'}},"
                + "'steps':{'a':{'type':'task','task':'t','next':'end'},'end':{'type':'finish','result':{'r':'ok'}}}}");
        var r1 = first.run(f, Json.parse("{}"), "alice");
        assertEquals(FlowEngine.Status.WAITING, r1.status());
        var second = new FlowEngine(reg, new RunStore.Files(dir), FlowLibrary.empty());
        assertEquals(FlowEngine.Status.COMPLETED, second.resume(r1.runId(), Json.parse("\"postgres\""), "bob").status());
        assertEquals(List.of("alice"), classifierUsers);
    }

    @Test
    void aMissingLoginInATaskFailsTheTaskWithTheConnectMessageWithoutRetrying() {
        AtomicInteger calls = new AtomicInteger();
        Registry reg = new Registry().model(Models.text(c -> {
            calls.incrementAndGet();
            throw new LoginRequiredException("provider:claude");
        }));
        FlowDef f = flow("{'name':'c','start':'a','tasks':{'t':{'agent':'x','prompt':'work','answer':'text'}},"
                + "'steps':{'a':{'type':'task','task':'t','retries':3,'next':'end'},"
                + "'end':{'type':'finish','result':{'r':'ok'}}}}");
        var r = FlowEngine.simple(reg).run(f, Json.parse("{}"), "alice");
        assertEquals(FlowEngine.Status.FAILED, r.status());
        assertTrue(r.error().toString().contains("provider:claude") && r.error().toString().contains("/login"),
                r.error().toString());
        assertEquals(1, calls.get());
    }
}
