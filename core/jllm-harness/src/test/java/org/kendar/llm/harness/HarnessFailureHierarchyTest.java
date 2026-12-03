package org.kendar.llm.harness;

import org.junit.jupiter.api.Test;
import org.kendar.llm.harness.error.HarnessException;
import org.kendar.llm.harness.error.HarnessFailure;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.JarURLConnection;
import java.net.URL;
import java.net.URLConnection;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every jllm exception extends HarnessException (or implements HarnessFailure when it must keep a JDK parent);
 * nothing extends RuntimeException directly. Scans the main classes of org.kendar.llm on the classpath.
 */
class HarnessFailureHierarchyTest {

    /** Classes allowed to break the rule. Empty on purpose. */
    private static final Set<String> ALLOWED = Set.of();

    /** Known classes of the modules this test is meant to cover; proves they are on the scanned classpath. */
    private static final List<String> MUST_SEE = List.of("org.kendar.llm.harness.llm.ModelException", "org.kendar.llm.harness.llm.LiteLlmAdminClient$AdminException", "org.kendar.llm.harness.fs.FsException", "org.kendar.llm.harness.sandbox.SandboxDisabledException", "org.kendar.llm.harness.agent.AgentService$RunAlreadyActiveException", "org.kendar.llm.harness.integration.McpUnavailableException", "org.kendar.llm.harness.auth.OAuthException", "org.kendar.llm.harness.error.HarnessException");

    @Test
    void noDirectRuntimeExceptionAndNoUnmarkedCheckedException() throws Exception {
        Set<String> names = classNames();
        for (String known : MUST_SEE) {
            assertTrue(names.contains(known), "not scanned: " + known);
        }
        List<String> offenders = new ArrayList<>();
        for (String name : names) {
            if (ALLOWED.contains(name) || name.equals(HarnessException.class.getName())) continue; // the root itself
            Class<?> c;
            try {
                c = Class.forName(name, false, getClass().getClassLoader());
            } catch (LinkageError e) {
                offenders.add(name + " (cannot be loaded: " + e + ")");
                continue;
            }
            Class<?> parent = c.getSuperclass();
            if (parent == RuntimeException.class) {
                offenders.add(name + " extends RuntimeException; extend HarnessException");
            } else if (parent == Exception.class && !HarnessFailure.class.isAssignableFrom(c)) {
                offenders.add(name + " extends Exception without implementing HarnessFailure");
            }
        }
        assertEquals(List.of(), offenders);
    }

    private static Set<String> classNames() throws IOException {
        Set<String> out = new HashSet<>();
        Enumeration<URL> roots = HarnessFailureHierarchyTest.class.getClassLoader().getResources("org/kendar/llm");
        while (roots.hasMoreElements()) {
            URL url = roots.nextElement();
            if ("file".equals(url.getProtocol())) {
                Path root = Paths.get(java.net.URI.create(url.toString().replace(" ", "%20")));
                if (isTestRoot(root)) continue;
                Path base = root.getParent().getParent().getParent();
                try (Stream<Path> walk = Files.walk(root)) {
                    walk.filter(p -> p.toString().endsWith(".class")).forEach(p -> {
                        StringBuilder sb = new StringBuilder();
                        for (Path part : base.relativize(p)) {
                            if (sb.length() > 0) sb.append('.');
                            sb.append(part);
                        }
                        out.add(strip(sb.toString()));
                    });
                } catch (UncheckedIOException e) {
                    throw e.getCause();
                }
            } else if ("jar".equals(url.getProtocol())) {
                URLConnection conn = url.openConnection();
                conn.setUseCaches(false);
                try (JarFile jar = ((JarURLConnection) conn).getJarFile()) {
                    if (jar.getName().endsWith("-tests.jar")) continue;
                    for (Enumeration<JarEntry> en = jar.entries(); en.hasMoreElements(); ) {
                        String n = en.nextElement().getName();
                        if (n.startsWith("org/kendar/llm/") && n.endsWith(".class")) {
                            out.add(strip(n.replace('/', '.')));
                        }
                    }
                }
            }
        }
        out.removeIf(n -> n.endsWith("module-info") || n.endsWith("package-info"));
        return out;
    }

    private static boolean isTestRoot(Path root) {
        for (Path part : root) {
            if (part.toString().equals("test-classes")) return true;
        }
        return false;
    }

    private static String strip(String dotted) {
        return dotted.substring(0, dotted.length() - ".class".length());
    }
}
