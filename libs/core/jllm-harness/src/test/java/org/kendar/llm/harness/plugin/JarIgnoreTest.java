package org.kendar.llm.harness.plugin;

import org.junit.jupiter.api.Test;

import javax.tools.ToolProvider;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class JarIgnoreTest {

    @Test
    void namesDropTheVersion() {
        assertEquals("jllm-foo", JarIgnore.name(Path.of("jllm-foo-2.3.1.jar")));
        assertEquals("jllm-foo", JarIgnore.name(Path.of("jllm-foo.jar")));
        assertEquals("jllm-foo-bar", JarIgnore.name(Path.of("jllm-foo-bar-1.0-SNAPSHOT.jar")));
        assertTrue(JarIgnore.ignored(Set.of("jllm-foo-2.3.1.jar"), Path.of("jllm-foo-2.3.1.jar")));
        assertFalse(JarIgnore.ignored(Set.of("JLLM-FOO"), Path.of("jllm-foo-1.jar")));
        assertFalse(JarIgnore.ignored(Set.of("jllm-foo"), Path.of("jllm-foo-bar-1.jar")));
    }

    @Test
    void readSkipsCommentsAndBlanks() throws Exception {
        Path dir = Files.createTempDirectory("ji");
        assertTrue(JarIgnore.read(dir).isEmpty()); // missing file
        Files.writeString(dir.resolve(".jarignore"), "# c\n\n  a-b  \r\nc\n");
        assertEquals(Set.of("a-b", "c"), JarIgnore.read(dir));
    }

    /** A jar with one provider of {@code iface} whose static initializer sets the system property {@code flag}. */
    static Path plantedJar(Path dir, String fileName, String iface, String body, String flag) throws Exception {
        Path src = Files.createTempDirectory("src");
        Path java = src.resolve("Planted.java");
        Files.writeString(java, "public class Planted implements " + iface + " {\n"
                + "  static { System.setProperty(\"" + flag + "\", \"1\"); }\n"
                + "  public String id() { return \"planted\"; }\n"
                + "  public org.kendar.llm.harness.plugin.PluginDescriptor describe() {"
                + " return org.kendar.llm.harness.plugin.PluginDescriptor.of(\"planted\"); }\n" + body + "}\n");
        String cp = Path.of(HarnessPlugin.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
        int rc = ToolProvider.getSystemJavaCompiler().run(null, null, null, "-cp", cp, "-d", src.toString(), java.toString());
        assertEquals(0, rc);
        Path jar = dir.resolve(fileName);
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(new JarEntry("Planted.class"));
            out.write(Files.readAllBytes(src.resolve("Planted.class")));
            out.putNextEntry(new JarEntry("META-INF/services/" + iface));
            out.write("Planted\n".getBytes());
        }
        return jar;
    }

    private static final String HP = "org.kendar.llm.harness.plugin.HarnessPlugin";
    private static final String WP = "org.kendar.llm.harness.plugin.WebPlugin";
    private static final String WP_BODY = "  public void install(org.kendar.llm.harness.plugin.WebContext c) {}\n";

    @Test
    void pluginLoaderSkipsListedJarWithoutRunningIt() throws Exception {
        Path dir = Files.createTempDirectory("pl");
        plantedJar(dir, "jllm-planted-1.0.jar", HP, "", "jarignore.hp");
        Files.writeString(dir.resolve(".jarignore"), "# no\njllm-planted\n");
        List<String> warnings = new ArrayList<>();
        assertTrue(PluginLoader.discover(dir, true, warnings).isEmpty());
        assertNull(System.getProperty("jarignore.hp"));
        assertEquals(1, warnings.size());
        assertTrue(warnings.get(0).contains("ignored by .jarignore"));

        Files.writeString(dir.resolve(".jarignore"), "# jllm-planted\n\nother\n");
        var found = PluginLoader.discover(dir, true, new ArrayList<>());
        assertEquals(1, found.size());
        assertEquals("1", System.getProperty("jarignore.hp"));
    }

    @Test
    void webPluginHostSkipsListedJarWithoutRunningIt() throws Exception {
        Path dir = Files.createTempDirectory("wp");
        plantedJar(dir, "jllm-planted-1.0.jar", WP, WP_BODY, "jarignore.wp");
        Files.writeString(dir.resolve(".jarignore"), "jllm-planted\n");
        assertTrue(WebPluginHost.discover(dir).isEmpty());
        assertNull(System.getProperty("jarignore.wp"));

        Files.delete(dir.resolve(".jarignore")); // missing file: nothing ignored
        assertEquals(1, WebPluginHost.discover(dir).size());
        assertEquals("1", System.getProperty("jarignore.wp"));
    }
}
