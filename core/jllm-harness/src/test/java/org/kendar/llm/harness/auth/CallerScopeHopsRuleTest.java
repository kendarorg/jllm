package org.kendar.llm.harness.auth;

import org.junit.jupiter.api.Test;
import org.kendar.llm.harness.ModuleSources;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A thread hop that makes a model call must carry the caller ({@code CallerScope}); an unwrapped one has no caller and,
 * in a single-user host, would use the shared key. Source scan of the harness: every {@code submit}, {@code supplyAsync}
 * or {@code runAsync} outside the sandbox package must mention {@code CallerScope} or {@code inChatScope} on the line.
 */
class CallerScopeHopsRuleTest {

    private static final Pattern HOP = Pattern.compile("\\.submit\\(|supplyAsync\\(|runAsync\\(");

    @Test
    void everyThreadHopCarriesTheCaller() throws Exception {
        List<String> bad = new ArrayList<>();
        try (Stream<Path> files = ModuleSources.roots().stream().flatMap(ModuleSources::walk)) {
            for (Path f : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                String unix = f.toString().replace('\\', '/');
                if (unix.contains("/sandbox/")) continue; // output readers and daemons: no model call
                List<String> lines = Files.readAllLines(f);
                for (int i = 0; i < lines.size(); i++) {
                    String l = lines.get(i);
                    if (l.stripLeading().startsWith("*") || l.stripLeading().startsWith("//")) continue;
                    if (HOP.matcher(l).find() && !l.contains("CallerScope") && !l.contains("inChatScope")) {
                        bad.add(unix + ":" + (i + 1) + ": " + l.strip());
                    }
                }
            }
        }
        assertTrue(bad.isEmpty(), "thread hop without CallerScope:\n" + String.join("\n", bad));
    }
}
