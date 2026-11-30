package org.kendar.llm.cli;

import org.jline.keymap.BindingReader;
import org.jline.keymap.KeyMap;
import org.jline.terminal.Attributes;
import org.jline.terminal.Terminal;
import org.jline.terminal.TerminalBuilder;
import org.jline.utils.AttributedString;
import org.jline.utils.InfoCmp.Capability;
import org.jline.utils.WCWidth;

import java.io.ByteArrayOutputStream;
import java.io.IOError;
import java.io.IOException;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * The full-screen terminal UI: the results area, the command line, then the status line and the list of running agents.
 * Arrows move between the areas: up/down scroll the results (down past the end goes to the command line), down from the
 * command line goes to the agent list, Enter on an agent opens its context (its own results; what is typed steers it),
 * Esc returns to the main agent. When stdin/stdout is not a terminal (pipes, IDE consoles) {@link #open} returns null and
 * the CLI stays plain.
 */
final class Term implements AutoCloseable {

    /** The prompt of the command line. */
    static final String PROMPT = "> ";

    private static final int MAX_LINES = 5000;
    private static final int MAX_INPUT_ROWS = 5;
    private static final String ESC = "\u001b";

    private enum Zone {RESULTS, COMMAND, AGENTS}

    /** One screenful source: the lines of a context (the main agent or one sub-agent) and its scroll position. */
    private static final class Buffer {
        final List<String> lines = new ArrayList<>();
        /** Rows scrolled up from the bottom; 0 follows the output. */
        int offset;
    }

    private final Terminal terminal;
    private final PrintWriter out;
    private final BindingReader keys;
    private final KeyMap<String> map = new KeyMap<>();
    private final Map<String, Runnable> external = new HashMap<>();
    private final Map<String, String> commands;
    private final Path historyFile;
    private final Attributes savedAttributes;
    private final Object lock = new Object();

    private final Buffer main = new Buffer();
    private final Map<String, Buffer> agentBuffers = new LinkedHashMap<>();
    private volatile String context; // agent id, null = main agent

    private Zone zone = Zone.COMMAND;
    private final StringBuilder input = new StringBuilder();
    private int cursor;
    private String promptLabel = PROMPT;
    private volatile boolean secret;
    private boolean closed;

    private List<String> statusLines = List.of();
    private List<String> agentIds = List.of();
    private List<String> agentRows = List.of();
    private int selected; // 0 = main agent, 1.. = agentIds

    private final List<String> history = new ArrayList<>();
    private int historyPos = -1;
    private String historyDraft = "";

    private String[] last; // the rows on the screen, to write only what changed
    private int ticks;

    private Term(Terminal terminal, Map<String, String> commands, Path historyFile, Attributes saved) {
        this.terminal = terminal;
        this.out = terminal.writer();
        this.keys = new BindingReader(terminal.reader());
        this.commands = commands;
        this.historyFile = historyFile;
        this.savedAttributes = saved;
        buildKeyMap();
        loadHistory();
    }

    /** A full-screen terminal, or null when not attached to a real terminal. */
    static Term open(Map<String, String> commands, Path historyFile) {
        try {
            Terminal t = TerminalBuilder.builder().system(true).dumb(true).build();
            if (Terminal.TYPE_DUMB.equals(t.getType()) || Terminal.TYPE_DUMB_COLOR.equals(t.getType())) {
                System.err.println("note: no terminal detected (type " + t.getType() + "); using plain input");
                t.close();
                return null;
            }
            Term term = over(t, commands, historyFile);
            Runtime.getRuntime().addShutdownHook(new Thread(term::close));
            return term;
        } catch (IOException | RuntimeException e) { // boundary: a terminal that cannot edit lines falls back to plain input
            System.err.println("warning: terminal line editing unavailable (" + e + "); using plain input");
            return null;
        }
    }

    /** The UI over an open terminal: raw input, alternate screen. */
    static Term over(Terminal t, Map<String, String> commands, Path historyFile) {
        Attributes saved = t.enterRawMode();
        Attributes raw = t.getAttributes();
        raw.setLocalFlag(Attributes.LocalFlag.ISIG, false); // ctrl+c arrives as a key
        t.setAttributes(raw);
        Term term = new Term(t, commands, historyFile, saved);
        term.out.print(ESC + "[?1049h" + ESC + "[?7l" + ESC + "[2J");
        term.out.flush();
        t.handle(Terminal.Signal.WINCH, s -> term.invalidate());
        term.invalidate();
        return term;
    }

    // ---------------------------------------------------------------- output

    /** Adds lines to the results of the main agent. */
    void println(String s) {
        synchronized (lock) {
            append(main, s);
            render();
        }
    }

    /** Adds lines to the results of a running sub-agent (shown when its context is open). */
    void agentLine(String agentId, String s) {
        synchronized (lock) {
            append(agentBuffers.computeIfAbsent(agentId, k -> new Buffer()), s);
            if (agentId.equals(context)) render();
        }
    }

    /** A sub-agent finished: its results are dropped, and its context closes if it was open. */
    void dropAgent(String agentId) {
        synchronized (lock) {
            agentBuffers.remove(agentId);
            if (agentId.equals(context)) context = null;
            render();
        }
    }

    /** The agent whose context is open (what is typed steers it), or null for the main agent. */
    String context() {
        return context;
    }

    private void append(Buffer b, String text) {
        int added = 0;
        for (String l : text.split("\n", -1)) {
            String line = l.endsWith("\r") ? l.substring(0, l.length() - 1) : l;
            b.lines.add(line);
            added += wrap(line, width()).size();
        }
        if (b.offset > 0) b.offset += added; // scrolled up: the view stays where it is
        while (b.lines.size() > MAX_LINES) b.lines.remove(0);
    }

    /**
     * The status area: the status lines, and the running agents (ids and the text shown for each; the main agent is
     * always the first entry of the list).
     */
    void update(List<String> status, List<String> ids, List<String> rows) {
        synchronized (lock) {
            if (closed) return;
            statusLines = List.copyOf(status);
            agentIds = List.copyOf(ids);
            agentRows = List.copyOf(rows);
            if (context != null && !agentIds.contains(context)) context = null;
            selected = Math.max(0, Math.min(selected, agentIds.size()));
            if (agentIds.isEmpty() && zone == Zone.AGENTS) zone = Zone.COMMAND;
            if (++ticks % 4 == 0) last = null; // something else may have written on the screen: repaint it all
            render();
        }
    }

    int height() {
        return Math.max(8, terminal.getHeight());
    }

    int width() {
        return Math.max(20, terminal.getWidth());
    }

    private void invalidate() {
        synchronized (lock) {
            last = null;
            render();
        }
    }

    // ---------------------------------------------------------------- rendering

    private void render() {
        if (closed) return;
        int h = height(), w = width();
        List<String> bottom = new ArrayList<>();
        Buffer view = context == null ? main : agentBuffers.computeIfAbsent(context, k -> new Buffer());
        bottom.add(rule(w, view));
        int[] cur = {0, 0};
        List<String> inputRows = inputRows(w, cur);
        int inputStart = bottom.size();
        bottom.addAll(inputRows);
        bottom.add(ESC + "[2m" + "─".repeat(w) + ESC + "[0m");
        bottom.addAll(statusLines);
        if (!agentIds.isEmpty()) bottom.addAll(agentList(Math.max(3, h / 5)));
        int resultsH = Math.max(1, h - bottom.size());
        List<String> frame = new ArrayList<>(resultRows(view, resultsH, w));
        frame.addAll(bottom);
        while (frame.size() > h) frame.remove(0);
        int cursorRow = resultsH + inputStart + cur[0];

        StringBuilder sb = new StringBuilder();
        if (last == null || last.length != h) last = new String[h];
        for (int i = 0; i < h; i++) {
            String row = i < frame.size() ? fit(frame.get(i), w) : "";
            if (!row.equals(last[i])) {
                sb.append(ESC).append('[').append(i + 1).append(";1H").append(row).append(ESC).append("[0m").append(ESC)
                        .append("[K");
                last[i] = row;
            }
        }
        if (zone == Zone.COMMAND) {
            sb.append(ESC).append('[').append(cursorRow + 1).append(';').append(cur[1] + 1).append('H')
                    .append(ESC).append("[?25h");
        } else {
            sb.append(ESC).append("[?25l");
        }
        out.print(sb);
        out.flush();
    }

    /** The rule above the status: names the area that has the focus and what moves in it. */
    private String rule(int w, Buffer view) {
        String where = context == null ? "main agent" : "agent " + context + "  (esc: back to main)";
        String scroll = view.offset > 0 ? "  ↑ scrolled up, End: latest" : "";
        boolean focus = zone == Zone.RESULTS;
        String text = " " + where + " · ↑↓ PgUp/PgDn Home/End scroll results" + scroll + " ";
        String line = "──" + text;
        if (line.length() < w) line += "─".repeat(w - line.length());
        return (focus ? ESC + "[1;36m" : ESC + "[2m") + line + ESC + "[0m";
    }

    private List<String> agentList(int maxRows) {
        List<String> rows = new ArrayList<>();
        int n = agentIds.size() + 1;
        int start = Math.max(0, Math.min(selected - maxRows + 1, n - maxRows));
        if (selected < start) start = selected;
        for (int i = start; i < Math.min(n, start + maxRows); i++) {
            boolean active = i == 0 ? context == null : agentIds.get(i - 1).equals(context);
            boolean cursorHere = zone == Zone.AGENTS && i == selected;
            String text = i == 0 ? "main agent" : agentRows.get(i - 1);
            String mark = cursorHere ? "›" : " ";
            String body = (active ? ESC + "[1m" : ESC + "[2m") + (active ? "▸ " : "  ") + text + ESC + "[0m";
            rows.add((cursorHere ? ESC + "[1;36m" : "") + " " + mark + ESC + "[0m" + body);
        }
        if (start + maxRows < n) rows.add(ESC + "[2m   +" + (n - start - maxRows) + " more" + ESC + "[0m");
        return rows;
    }

    /** The command line as rows; {@code cur} receives the cursor's row (within them) and column. */
    private List<String> inputRows(int w, int[] cur) {
        List<String> rows = new ArrayList<>();
        String prompt = promptLabel;
        int promptWidth = AttributedString.fromAnsi(prompt).columnLength();
        StringBuilder row = new StringBuilder(prompt);
        int col = promptWidth;
        boolean placed = false;
        String text = secret ? "" : input.toString();
        for (int i = 0; i <= text.length(); ) {
            if (i == Math.min(cursor, text.length()) && !placed) {
                cur[0] = rows.size();
                cur[1] = col;
                placed = true;
            }
            if (i == text.length()) break;
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            if (cp == '\n') {
                rows.add(row.toString());
                row = new StringBuilder("  ");
                col = 2;
                continue;
            }
            int cw = Math.max(0, WCWidth.wcwidth(cp));
            if (col + cw > w) {
                rows.add(row.toString());
                row = new StringBuilder();
                col = 0;
            }
            row.appendCodePoint(cp);
            col += cw;
        }
        rows.add(row.toString());
        if (!placed) {
            cur[0] = rows.size() - 1;
            cur[1] = col;
        }
        if (rows.size() > MAX_INPUT_ROWS) {
            int start = Math.max(0, Math.min(cur[0] - MAX_INPUT_ROWS + 1, rows.size() - MAX_INPUT_ROWS));
            if (cur[0] < start) start = cur[0];
            rows = new ArrayList<>(rows.subList(start, start + MAX_INPUT_ROWS));
            cur[0] -= start;
        }
        return rows;
    }

    /** The rows of a context for a window of {@code h} rows; clamps the scroll position to the content. */
    private List<String> resultRows(Buffer b, int h, int w) {
        java.util.ArrayDeque<String> rows = new java.util.ArrayDeque<>();
        long need = (long) b.offset + h;
        int i = b.lines.size() - 1;
        while (i >= 0 && rows.size() < need) {
            List<String> wrapped = wrap(b.lines.get(i), w);
            for (int k = wrapped.size() - 1; k >= 0; k--) rows.addFirst(wrapped.get(k));
            i--;
        }
        List<String> all = new ArrayList<>(rows);
        if (i < 0 && all.size() < need) b.offset = Math.max(0, all.size() - h);
        int end = all.size() - b.offset;
        int start = Math.max(0, end - h);
        List<String> view = new ArrayList<>(all.subList(start, end));
        while (view.size() < h) view.add("");
        return view;
    }

    private List<String> wrap(String raw, int w) {
        AttributedString s = AttributedString.fromAnsi(raw.replace("\t", "    "));
        int len = s.columnLength();
        if (len <= w) return List.of(s.toAnsi(terminal));
        List<String> rows = new ArrayList<>();
        for (int c = 0; c < len; c += w) rows.add(s.columnSubSequence(c, Math.min(len, c + w)).toAnsi(terminal));
        return rows;
    }

    /** One row at most {@code w} columns wide. */
    private String fit(String ansi, int w) {
        AttributedString s = AttributedString.fromAnsi(ansi);
        return s.columnLength() <= w ? ansi : s.columnSubSequence(0, w).toAnsi(terminal);
    }

    // ---------------------------------------------------------------- input

    private void buildKeyMap() {
        map.setAmbiguousTimeout(75);
        map.setNomatch("ignore");
        map.bind("insert", KeyMap.range(" -~"));
        map.setUnicode("insert");
        bindKeys("up", ESC + "[A", ESC + "OA", ESC + "[1;2A", ESC + "[1;3A", ESC + "[1;5A", cap(Capability.key_up));
        bindKeys("down", ESC + "[B", ESC + "OB", ESC + "[1;2B", ESC + "[1;3B", ESC + "[1;5B", cap(Capability.key_down));
        bindKeys("left", ESC + "[D", ESC + "OD", ESC + "[1;5D", cap(Capability.key_left));
        bindKeys("right", ESC + "[C", ESC + "OC", ESC + "[1;5C", cap(Capability.key_right));
        bindKeys("pgup", ESC + "[5~", cap(Capability.key_ppage));
        bindKeys("pgdn", ESC + "[6~", cap(Capability.key_npage));
        bindKeys("home", ESC + "[H", ESC + "[1~", ESC + "OH", cap(Capability.key_home));
        bindKeys("end", ESC + "[F", ESC + "[4~", ESC + "OF", cap(Capability.key_end));
        bindKeys("delete", ESC + "[3~", cap(Capability.key_dc));
        bindKeys("backspace", "\u007f", "\b");
        bindKeys("enter", "\r", "\n");
        bindKeys("newline", ESC + "\r", ESC + "\n");
        bindKeys("tab", "\t");
        bindKeys("escape", ESC);
        bindKeys("interrupt", "\u0003");
        bindKeys("eof", "\u0004");
        bindKeys("line-start", "\u0001");
        bindKeys("line-end", "\u0005");
        bindKeys("kill-line", "\u000b");
        bindKeys("kill-all", "\u0015");
        bindKeys("kill-word", "\u0017");
        bindKeys("history-prev", "\u0010");
        bindKeys("history-next", "\u000e");
        bindKeys("redraw", "\f");
    }

    private String cap(Capability c) {
        return terminal.getStringCapability(c) == null ? null : KeyMap.key(terminal, c);
    }

    private void bindKeys(String action, String... seqs) {
        for (String s : seqs) if (s != null && !s.isEmpty()) map.bind(action, s);
    }

    /** Binds a key sequence (e.g. {@code "\e[Z"}) to an action that runs on the reading thread. */
    void bind(String keys, Runnable action) {
        String name = "external:" + keys;
        external.put(name, action);
        map.bind(name, keys);
    }

    /**
     * Reads one line, or null at end of input. Ctrl+C is reported through {@code onInterrupt}; the line is dropped.
     * Only one thread reads at a time.
     */
    String readLine(String prompt, Runnable onInterrupt) {
        synchronized (lock) {
            int nl = prompt.lastIndexOf('\n');
            if (nl >= 0) append(main, prompt.substring(0, nl));
            promptLabel = nl >= 0 ? prompt.substring(nl + 1) : prompt;
            input.setLength(0);
            cursor = 0;
            historyPos = -1;
            if (zone != Zone.AGENTS) zone = Zone.COMMAND;
            render();
        }
        while (true) {
            String action;
            try {
                action = keys.readBinding(map);
            } catch (IOError | RuntimeException e) {
                if (closed) return null; // the process is exiting: the terminal closed under the reader
                throw e;
            }
            if (action == null) return null;
            Runnable run = null;
            boolean interrupted = false;
            String line = null;
            boolean eof = false;
            synchronized (lock) {
                if (closed) return null;
                if (action.startsWith("external:")) {
                    run = external.get(action);
                } else if (action.equals("interrupt")) {
                    input.setLength(0);
                    cursor = 0;
                    interrupted = true;
                } else if (action.equals("eof") && input.length() == 0 && zone == Zone.COMMAND) {
                    eof = true;
                } else {
                    line = handle(action);
                }
                render();
            }
            if (run != null) run.run();
            if (interrupted) onInterrupt.run();
            if (eof) return null;
            if (line != null) return line;
        }
    }

    /** Reads a secret: what is typed is not drawn and not kept in the history. */
    String readSecret(String prompt, Supplier<String> next) {
        secret = true;
        try {
            println(prompt);
            return next.get();
        } finally {
            secret = false;
        }
    }

    /** One key. Returns the submitted line, or null. Called with the lock held. */
    private String handle(String action) {
        Buffer view = context == null ? main : agentBuffers.computeIfAbsent(context, k -> new Buffer());
        int page = Math.max(1, height() - 6);
        switch (action) {
            case "pgup" -> view.offset += page;
            case "pgdn" -> view.offset = Math.max(0, view.offset - page);
            case "redraw" -> last = null;
            case "escape" -> {
                if (context != null) {
                    context = null;
                    zone = Zone.COMMAND;
                } else {
                    zone = Zone.COMMAND;
                }
            }
            default -> {
                return switch (zone) {
                    case RESULTS -> results(action, view);
                    case AGENTS -> agents(action);
                    case COMMAND -> command(action, view);
                };
            }
        }
        return null;
    }

    private String results(String action, Buffer view) {
        switch (action) {
            case "up" -> view.offset++;
            case "down" -> {
                if (view.offset > 0) view.offset--;
                else zone = Zone.COMMAND; // at the end of the results: on to the command line
            }
            case "home" -> view.offset = Integer.MAX_VALUE / 2;
            case "end" -> view.offset = 0;
            case "enter" -> zone = Zone.COMMAND;
            case "insert", "backspace" -> {
                zone = Zone.COMMAND;
                return command(action, view);
            }
            default -> {
            }
        }
        return null;
    }

    private String agents(String action) {
        switch (action) {
            case "up" -> {
                if (selected > 0) selected--;
                else zone = Zone.COMMAND;
            }
            case "down" -> selected = Math.min(agentIds.size(), selected + 1);
            case "enter" -> {
                context = selected == 0 ? null : agentIds.get(selected - 1);
                zone = Zone.COMMAND;
                if (context != null) agentBuffers.computeIfAbsent(context, k -> new Buffer());
            }
            case "insert", "backspace" -> {
                zone = Zone.COMMAND;
                return command(action, main);
            }
            default -> {
            }
        }
        return null;
    }

    private String command(String action, Buffer view) {
        switch (action) {
            case "insert" -> {
                String typed = keys.getLastBinding();
                if (typed != null && !typed.isEmpty()) {
                    input.insert(cursor, typed);
                    cursor += typed.length();
                }
            }
            case "newline" -> {
                input.insert(cursor, '\n');
                cursor++;
            }
            case "enter" -> {
                String line = input.toString();
                if (!secret) remember(line);
                input.setLength(0);
                cursor = 0;
                view.offset = 0; // what is sent shows its answer: follow the output
                return line;
            }
            case "backspace" -> {
                if (cursor > 0) {
                    int start = input.offsetByCodePoints(cursor, -1);
                    input.delete(start, cursor);
                    cursor = start;
                }
            }
            case "delete", "eof" -> {
                if (cursor < input.length()) input.delete(cursor, input.offsetByCodePoints(cursor, 1));
            }
            case "left" -> {
                if (cursor > 0) cursor = input.offsetByCodePoints(cursor, -1);
            }
            case "right" -> {
                if (cursor < input.length()) cursor = input.offsetByCodePoints(cursor, 1);
            }
            case "home", "line-start" -> cursor = lineStart();
            case "end", "line-end" -> cursor = lineEnd();
            case "kill-line" -> input.delete(cursor, lineEnd());
            case "kill-all" -> {
                input.setLength(0);
                cursor = 0;
            }
            case "kill-word" -> {
                int p = cursor;
                while (p > 0 && Character.isWhitespace(input.charAt(p - 1))) p--;
                while (p > 0 && !Character.isWhitespace(input.charAt(p - 1))) p--;
                input.delete(p, cursor);
                cursor = p;
            }
            case "up" -> {
                int ls = lineStart();
                if (ls > 0) { // a line above inside the message
                    int col = cursor - ls;
                    int prevStart = input.lastIndexOf("\n", ls - 2) + 1;
                    cursor = Math.min(prevStart + col, ls - 1);
                } else {
                    zone = Zone.RESULTS;
                }
            }
            case "down" -> {
                int le = lineEnd();
                if (le < input.length()) {
                    int col = cursor - lineStart();
                    int nextStart = le + 1;
                    int nextEnd = input.indexOf("\n", nextStart);
                    if (nextEnd < 0) nextEnd = input.length();
                    cursor = Math.min(nextStart + col, nextEnd);
                } else if (!agentIds.isEmpty()) {
                    zone = Zone.AGENTS;
                    selected = context == null ? 0 : agentIds.indexOf(context) + 1;
                }
            }
            case "history-prev" -> {
                if (history.isEmpty()) break;
                if (historyPos < 0) {
                    historyDraft = input.toString();
                    historyPos = history.size();
                }
                if (historyPos > 0) setInput(history.get(--historyPos));
            }
            case "history-next" -> {
                if (historyPos < 0) break;
                if (historyPos < history.size() - 1) setInput(history.get(++historyPos));
                else {
                    historyPos = -1;
                    setInput(historyDraft);
                }
            }
            case "tab" -> complete();
            default -> {
            }
        }
        return null;
    }

    private int lineStart() {
        return input.lastIndexOf("\n", cursor - 1) + 1;
    }

    private int lineEnd() {
        int e = input.indexOf("\n", cursor);
        return e < 0 ? input.length() : e;
    }

    private void setInput(String s) {
        input.setLength(0);
        input.append(s);
        cursor = s.length();
    }

    /** Completes a slash command: the only match, or the common prefix with the matches listed. */
    private void complete() {
        String word = input.substring(0, cursor);
        if (!word.startsWith("/") || word.contains(" ") || word.contains("\n")) return;
        List<String> matches = commands.keySet().stream().filter(n -> n.startsWith(word)).sorted().toList();
        if (matches.isEmpty()) return;
        if (matches.size() == 1) {
            input.replace(0, cursor, matches.get(0) + " ");
            cursor = matches.get(0).length() + 1;
            return;
        }
        String prefix = matches.get(0);
        for (String m : matches) {
            int i = 0;
            while (i < prefix.length() && i < m.length() && prefix.charAt(i) == m.charAt(i)) i++;
            prefix = prefix.substring(0, i);
        }
        if (prefix.length() > word.length()) {
            input.replace(0, cursor, prefix);
            cursor = prefix.length();
        } else {
            StringBuilder sb = new StringBuilder();
            for (String m : matches) sb.append(ESC).append("[2m").append(m).append("  ").append(commands.get(m))
                    .append(ESC).append("[0m\n");
            append(main, sb.substring(0, sb.length() - 1));
        }
    }

    // ---------------------------------------------------------------- history

    private void loadHistory() {
        if (historyFile == null || !Files.isRegularFile(historyFile)) return;
        try {
            for (String l : Files.readAllLines(historyFile, StandardCharsets.UTF_8)) {
                int colon = l.indexOf(':');
                String text = colon > 0 && l.substring(0, colon).chars().allMatch(Character::isDigit) ? l.substring(colon + 1) : l;
                String s = unescape(text);
                if (!s.isBlank()) history.add(s);
            }
            while (history.size() > 1000) history.remove(0);
        } catch (IOException | RuntimeException e) { // boundary: a history that cannot be read is an empty one
            history.clear();
        }
    }

    private void remember(String line) {
        if (line.isBlank() || (!history.isEmpty() && history.get(history.size() - 1).equals(line))) return;
        history.add(line);
        historyPos = -1;
        if (historyFile == null) return;
        try {
            Files.createDirectories(historyFile.toAbsolutePath().getParent());
            Files.writeString(historyFile, System.currentTimeMillis() + ":" + escape(line) + "\n", StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) { // boundary: the history is a convenience, never an error
            // ignored
        }
    }

    private static String escape(String s) {
        return s.replace("\\", "\\\\").replace("\n", "\\n");
    }

    private static String unescape(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char n = s.charAt(++i);
                sb.append(n == 'n' ? '\n' : n);
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    // ---------------------------------------------------------------- lifecycle

    @Override
    public void close() {
        synchronized (lock) {
            if (closed) return;
            closed = true;
            out.print(ESC + "[0m" + ESC + "[?25h" + ESC + "[?7h" + ESC + "[?1049l");
            // the screen with the chat is gone: leave the conversation in the scrollback
            for (String l : main.lines) out.println(l);
            out.flush();
            try {
                terminal.setAttributes(savedAttributes);
            } catch (RuntimeException ignored) { // boundary: the terminal may be gone already
            }
        }
        try {
            terminal.close();
        } catch (IOException ignored) {
            // nothing more to do
        }
    }

    /**
     * A PrintStream for code written against {@code print}: complete lines go to the results, the unfinished tail is
     * handed to {@code takePrompt} so the next {@link #readLine} can show it as its prompt.
     */
    static final class Tail extends PrintStream implements Supplier<String> {
        private final Term term;
        private final ByteArrayOutputStream buf;

        Tail(Term term) {
            this(term, new ByteArrayOutputStream());
        }

        private Tail(Term term, ByteArrayOutputStream buf) {
            super(buf, true, StandardCharsets.UTF_8);
            this.term = term;
            this.buf = buf;
        }

        private synchronized void drain() {
            String s = buf.toString(StandardCharsets.UTF_8);
            int nl = s.lastIndexOf('\n');
            if (nl < 0) return;
            term.println(s.substring(0, nl));
            buf.reset();
            buf.writeBytes(s.substring(nl + 1).getBytes(StandardCharsets.UTF_8));
        }

        /** The text printed since the last newline; cleared. */
        @Override
        public synchronized String get() {
            flush();
            drain();
            String tail = buf.toString(StandardCharsets.UTF_8);
            buf.reset();
            return tail;
        }

        @Override
        public synchronized void flush() {
            super.flush();
            drain();
        }
    }
}
