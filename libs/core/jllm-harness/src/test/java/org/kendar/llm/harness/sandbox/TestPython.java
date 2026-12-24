package org.kendar.llm.harness.sandbox;

import java.util.List;

/**
 * The Python interpreter of this machine for the tests that run the sandbox daemon: {@code python}, then
 * {@code python3}, then {@code py} (the Windows launcher; on Windows {@code python} may be the Store redirector, which
 * answers but runs nothing). Looked up once.
 */
final class TestPython {

    private static final String COMMAND = find();

    private TestPython() {
    }

    /** The command, or null when none answers. */
    static String command() {
        return COMMAND;
    }

    static boolean available() {
        return COMMAND != null;
    }

    private static String find() {
        for (String c : List.of("python", "python3", "py")) {
            try {
                Process p = new ProcessBuilder(c, "--version").redirectErrorStream(true).start();
                String out = new String(p.getInputStream().readAllBytes()).strip();
                if (p.waitFor() == 0 && out.startsWith("Python 3")) return c;
            } catch (Exception e) {
                // not this one
            }
        }
        return null;
    }
}
