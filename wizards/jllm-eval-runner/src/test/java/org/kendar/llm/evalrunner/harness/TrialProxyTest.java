package org.kendar.llm.evalrunner.harness;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Runs the Python tests of the trial proxy (fake model server, the three API styles); skipped without Python 3. */
class TrialProxyTest {

    private static List<String> python() {
        List<List<String>> candidates = List.of(List.of("python3"), List.of("python"), List.of("uv", "run", "--no-project", "python"));
        for (List<String> c : candidates) {
            try {
                List<String> probe = new ArrayList<>(c);
                probe.addAll(List.of("-c", "import sys; sys.exit(sys.version_info < (3, 8))"));
                Process p = new ProcessBuilder(probe).redirectErrorStream(true).start();
                p.getInputStream().readAllBytes();
                if (p.waitFor() == 0) {
                    return c;
                }
            } catch (IOException e) {
                // not installed
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        return null;
    }

    @Test
    void proxyTests() throws Exception {
        List<String> python = python();
        Assumptions.assumeTrue(python != null, "no Python 3");
        List<String> command = new ArrayList<>(python);
        command.addAll(List.of("-B", Path.of("src", "test", "resources", "harness", "test_trial_proxy.py").toString(),
                Path.of("src", "main", "resources", "harness").toAbsolutePath().toString()));
        Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, p.waitFor(), out);
    }
}
