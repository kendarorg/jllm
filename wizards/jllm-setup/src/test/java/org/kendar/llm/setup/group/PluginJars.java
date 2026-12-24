package org.kendar.llm.setup.group;

import com.fasterxml.jackson.core.TreeNode;
import com.fasterxml.jackson.databind.JsonNode;
import org.kendar.llm.harness.plugin.HarnessPlugin;

import javax.tools.ToolProvider;
import java.io.File;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Plugin jars compiled on the fly. Their folders are not temporary test folders: Windows keeps a loaded jar open. */
public final class PluginJars {

    public static final String HARNESS = "HarnessPlugin";
    public static final String WEB = "WebPlugin";
    private static final String PACKAGE = "org.kendar.llm.harness.plugin.";

    private PluginJars() {
    }

    public static Path folder() throws Exception {
        return Files.createTempDirectory("setup-plugins").toRealPath();
    }

    /** @param describe the body of {@code describe()} */
    public static void write(Path dir, String jar, String type, String id, String describe, String more) throws Exception {
        String name = "P" + jar.replaceAll("[^A-Za-z0-9]", "");
        Path src = Files.createTempDirectory("setup-plugin-src");
        Path java = src.resolve(name + ".java");
        Files.writeString(java, "import " + PACKAGE + "*;\nimport java.util.*;\n"
                + "public class " + name + " implements " + type + " {\n"
                + "  public String id() { return \"" + id + "\"; }\n"
                + "  public PluginDescriptor describe() { " + describe + " }\n"
                + (WEB.equals(type) ? "  public void install(WebContext c) { throw new IllegalStateException(\"installed\"); }\n"
                : "  public void install(PluginRegistrar r) { throw new IllegalStateException(\"installed\"); }\n")
                + more + "\n}\n");
        String cp = Stream.of(HarnessPlugin.class, JsonNode.class, TreeNode.class).map(PluginJars::location)
                .collect(Collectors.joining(File.pathSeparator));
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, "-cp", cp, "-d", src.toString(),
                java.toString()));
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(dir.resolve(jar)));
             Stream<Path> classes = Files.list(src)) {
            for (Path c : classes.filter(f -> f.toString().endsWith(".class")).toList()) {
                out.putNextEntry(new JarEntry(c.getFileName().toString()));
                out.write(Files.readAllBytes(c));
            }
            out.putNextEntry(new JarEntry("META-INF/services/" + PACKAGE + type));
            out.write((name + "\n").getBytes(StandardCharsets.UTF_8));
        }
    }

    /** A harness and a web plugin with the id {@code mailer}: every kind of field, a login and a shared token. */
    public static Path mailer() throws Exception {
        Path dir = folder();
        write(dir, "mailer-1.0.jar", HARNESS, "mailer", "return new PluginDescriptor(\"Sends mail\", List.of("
                + "SettingField.of(\"limit\", SettingField.Type.INT, \"Limit\").withHelp(\"Mails per call\").withDefault(5).withRange(1, 10),"
                + "SettingField.of(\"last\", SettingField.Type.INT, \"Last\"),"
                + "SettingField.of(\"color\", SettingField.Type.STRING, \"Color\")"
                + ".withLevels(SettingField.Level.ROLE, SettingField.Level.USER),"
                + "SettingField.of(\"hosts\", SettingField.Type.STRING_LIST, \"Hosts\")),"
                + "List.of(new UserConnection(\"mail\", \"Mail\", UserConnection.Kind.OAUTH, true)), null);",
                "  public void validateSettings(com.fasterxml.jackson.databind.JsonNode s) {\n"
                        + "    if (s.has(\"last\") && s.get(\"last\").asInt() < s.get(\"limit\").asInt())\n"
                        + "      throw new IllegalArgumentException(\"last is below limit\");\n  }");
        write(dir, "mailer-web-1.0.jar", WEB, "mailer", "return new PluginDescriptor(\"Mail pages\", List.of("
                + "SettingField.oneOf(\"theme\", \"Theme\", \"dark\", \"light\").needsRestart()), List.of("
                + "new UserConnection(\"files\", \"Files\", UserConnection.Kind.TOKEN, false)), null);", "");
        return dir;
    }

    private static String location(Class<?> type) {
        try {
            return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
        } catch (URISyntaxException e) {
            throw new IllegalStateException(e);
        }
    }
}
