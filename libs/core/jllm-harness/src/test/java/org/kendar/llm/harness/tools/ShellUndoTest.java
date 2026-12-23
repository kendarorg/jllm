package org.kendar.llm.harness.tools;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/** {@code /undo} of the files a shell command changed (the work dir is scanned around the command). */
class ShellUndoTest {

    @TempDir
    Path root;

    private final Checkpoints cp = new Checkpoints();

    private ToolContext ctx() {
        return new ToolContext("c1", root);
    }

    @Test
    void aShellEditCreationAndDeletionAreUndone() throws Exception {
        Files.writeString(root.resolve("edit.txt"), "old");
        Files.writeString(root.resolve("gone.txt"), "keep me");
        Files.writeString(root.resolve("same.txt"), "untouched");
        cp.beginTurn("c1", root);

        cp.beforeShell(ctx());
        Files.writeString(root.resolve("edit.txt"), "new content, longer");
        Files.writeString(root.resolve("made.txt"), "created by the shell");
        Files.delete(root.resolve("gone.txt"));
        cp.afterShell(ctx());
        // a later user edit of a file the shell did not touch must survive the undo
        Files.writeString(root.resolve("same.txt"), "edited later by the user");

        var r = cp.undo("c1", root, 1, ExternalLinks.NONE);

        assertEquals(1, r.turns());
        assertEquals("old", Files.readString(root.resolve("edit.txt")));
        assertEquals("keep me", Files.readString(root.resolve("gone.txt")));
        assertFalse(Files.exists(root.resolve("made.txt")));
        assertEquals("edited later by the user", Files.readString(root.resolve("same.txt")));
        assertFalse(Files.exists(root.resolve(".jllm/checkpoints/c1/shell-base")), "the copies are dropped");
    }

    @Test
    void theFirstStateOfAFileWinsAcrossSeveralCommands() throws Exception {
        Files.writeString(root.resolve("a.txt"), "v0");
        cp.beginTurn("c1", root);

        cp.beforeShell(ctx());
        Files.writeString(root.resolve("a.txt"), "v1-longer");
        cp.afterShell(ctx());
        cp.beforeShell(ctx());
        Files.writeString(root.resolve("a.txt"), "v2-even-longer");
        cp.afterShell(ctx());

        cp.undo("c1", root, 1, ExternalLinks.NONE);
        assertEquals("v0", Files.readString(root.resolve("a.txt")));
    }

    @Test
    void anEditByTheFileToolBeforeTheShellKeepsItsOwnRecord() throws Exception {
        Files.writeString(root.resolve("a.txt"), "orig");
        FileSystemAgentTools fs = new FileSystemAgentTools(null, cp);
        cp.beginTurn("c1", root);

        fs.tools().stream().filter(t -> t.name().equals("write_file")).findFirst().orElseThrow()
                .execute(ctx(), org.kendar.llm.harness.HarnessTestSupport.json("{\"path\":\"a.txt\",\"content\":\"by tool\"}"));
        cp.beforeShell(ctx());
        Files.writeString(root.resolve("a.txt"), "by the shell, longer");
        cp.afterShell(ctx());

        cp.undo("c1", root, 1, ExternalLinks.NONE);
        assertEquals("orig", Files.readString(root.resolve("a.txt")));
    }

    @Test
    void aLargeFileThatChangedIsReportedNotRestored() throws Exception {
        byte[] big = new byte[(int) Checkpoints.SHELL_MAX_FILE_BYTES + 1];
        Files.write(root.resolve("big.bin"), big);
        cp.beginTurn("c1", root);

        cp.beforeShell(ctx());
        Files.write(root.resolve("big.bin"), new byte[big.length + 5]);
        Files.writeString(root.resolve("small.txt"), "x");
        cp.afterShell(ctx());

        var r = cp.undo("c1", root, 1, ExternalLinks.NONE);
        assertEquals(1, r.notTracked().size());
        assertTrue(r.notTracked().get(0).startsWith("big.bin"), r.notTracked().toString());
        assertTrue(r.message().contains("not tracked big.bin"), r.message());
        assertFalse(Files.exists(root.resolve("small.txt")));
        assertEquals(big.length + 5, Files.size(root.resolve("big.bin")));
    }

    @Test
    void ignoredDirectoriesAndPlanModeAreNotTracked() throws Exception {
        Files.createDirectories(root.resolve("node_modules/x"));
        Files.writeString(root.resolve("node_modules/x/f.js"), "a");
        cp.beginTurn("c1", root);

        cp.beforeShell(ctx());
        Files.writeString(root.resolve("node_modules/x/f.js"), "changed");
        cp.afterShell(ctx());
        assertEquals(0, cp.undo("c1", root, 1, ExternalLinks.NONE).turns(), "nothing recorded: nothing to undo");

        cp.beginTurn("c1", root);
        ToolContext plan = new ToolContext("c1", root, root, true, "t1");
        cp.beforeShell(plan);
        Files.writeString(root.resolve("p.txt"), "x");
        cp.afterShell(plan);
        assertEquals(0, cp.undo("c1", root, 1, ExternalLinks.NONE).turns());
    }

    @Test
    void aTurnWithoutShellChangesLeavesNothing() throws Exception {
        Files.writeString(root.resolve("a.txt"), "x");
        cp.beginTurn("c1", root);
        cp.beforeShell(ctx());
        cp.afterShell(ctx());
        assertEquals(0, cp.undo("c1", root, 1, ExternalLinks.NONE).turns());
    }

    @Test
    void theShellToolRecordsWhenTrackingIsOn() throws Exception {
        var cfg = org.kendar.llm.harness.HarnessTestSupport.config(root.resolve("sb"));
        var sandbox = org.kendar.llm.harness.sandbox.LocalSandboxExecutor.of(cfg);
        Path work = sandbox.workDir("c1");
        Files.createDirectories(work);
        Path scratch = Files.createDirectories(root.resolve("scratch"));
        ToolContext ctx = new ToolContext("c1", work, scratch, false, "t1");
        var on = new ShellAgentTools(sandbox, cfg, AddressPolicy.OPEN, cp, true).tools().get(0);
        var off = new ShellAgentTools(sandbox, cfg, AddressPolicy.OPEN, new Checkpoints(), false).tools().get(0);
        var json = org.kendar.llm.harness.HarnessTestSupport.json("{\"command\":\"echo hi > made.txt\"}");

        cp.beginTurn("c1", work);
        assertTrue(on.execute(ctx, json).startsWith("exit code: 0"));
        assertTrue(Files.exists(work.resolve("made.txt")));
        cp.undo("c1", work, 1, ExternalLinks.NONE);
        assertFalse(Files.exists(work.resolve("made.txt")), "the file the command created is removed");

        cp.beginTurn("c1", work);
        assertTrue(off.execute(ctx, json).startsWith("exit code: 0"));
        assertEquals(0, cp.undo("c1", work, 1, ExternalLinks.NONE).turns(), "tracking off: nothing recorded");
    }
}
