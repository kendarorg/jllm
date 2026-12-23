package org.kendar.llm.cli;

import org.jline.terminal.Terminal;
import org.jline.terminal.TerminalBuilder;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TermTest {

    private static final String UP = "\u001b[A", DOWN = "\u001b[B", ESC = "\u001b";

    private final PipedOutputStream keys = new PipedOutputStream();
    private final ByteArrayOutputStream screen = new ByteArrayOutputStream();

    private Term term() throws Exception {
        Terminal t = TerminalBuilder.builder().streams(new PipedInputStream(keys), screen).type("xterm-256color")
                .encoding(StandardCharsets.UTF_8).build();
        t.setSize(new org.jline.terminal.Size(60, 12));
        return Term.over(t, Map.of("/help", "help", "/status", "status"), null);
    }

    private void type(String s) throws Exception {
        keys.write(s.getBytes(StandardCharsets.UTF_8));
        keys.flush();
    }

    /**
     * Whether the text reaches the screen. On Linux and macOS JLine puts a pty between the terminal and the stream and
     * copies its output on another thread, so what was written may arrive a moment later.
     */
    private boolean onScreen(String text) throws InterruptedException {
        long end = System.nanoTime() + 5_000_000_000L;
        while (!screen.toString(StandardCharsets.UTF_8).contains(text)) {
            if (System.nanoTime() > end) return false;
            Thread.sleep(10);
        }
        return true;
    }

    @Test
    void readsALine() throws Exception {
        Term term = term();
        type("hello\r");
        assertEquals("hello", term.readLine(Term.PROMPT, () -> { }));
        term.close();
    }

    @Test
    void arrowsMoveToTheAgentListAndEnterOpensItsContext() throws Exception {
        Term term = term();
        term.update(List.of("status"), List.of("explore #1"), List.of("explore #1 · starting"));
        term.agentLine("explore #1", "task: look");
        assertNull(term.context());
        // down from the command line: the agent list; down again: the agent; enter: its context
        type(DOWN + DOWN + "\r" + "steer it\r");
        assertEquals("steer it", term.readLine(Term.PROMPT, () -> { }));
        assertEquals("explore #1", term.context());
        // esc: back to the main agent
        type(ESC + "x\r");
        assertEquals("x", term.readLine(Term.PROMPT, () -> { }));
        assertNull(term.context());
        term.close();
    }

    @Test
    void upScrollsTheResultsAndDownLeavesThemForTheCommandLine() throws Exception {
        Term term = term();
        for (int i = 0; i < 40; i++) term.println("line " + i);
        AtomicReference<String> got = new AtomicReference<>();
        // up goes to the results and scrolls; end then down return to the command line, where typing continues
        type(UP + UP + UP + "\u001b[F" + DOWN + "ok\r");
        got.set(term.readLine(Term.PROMPT, () -> { }));
        assertEquals("ok", got.get());
        assertTrue(onScreen("line 39"));
        term.close();
    }
}
