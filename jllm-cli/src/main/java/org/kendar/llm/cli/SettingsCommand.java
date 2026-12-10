package org.kendar.llm.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.harness.settings.SettingsSink;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * {@code /settings export <file>} writes the sections of the user's settings file (the {@link SettingsSink}) to a JSON
 * file; {@code /settings import <file>} puts each section of such a file into the user's settings file (a section is
 * replaced whole, the others stay) and reloads the running providers. Secrets are never stored, only {@code env:NAME}
 * references, so the file holds none.
 */
final class SettingsCommand {

    private static final ObjectMapper MAPPER = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    private static final String USAGE = "/settings export <file> | /settings import <file>";

    private final SettingsSink sink;

    SettingsCommand(SettingsSink sink) {
        this.sink = sink;
    }

    static boolean is(String line) {
        String s = line.strip();
        return s.equals("/settings") || s.startsWith("/settings ");
    }

    /** @param line the whole line, {@code /settings} included @return the text to show */
    String run(String line) {
        String[] p = line.strip().substring("/settings".length()).strip().split("\\s+", 2);
        if (p.length != 2 || p[1].isBlank() || !(p[0].equals("export") || p[0].equals("import"))) return USAGE;
        Path file = Path.of(p[1].strip());
        try {
            return p[0].equals("export") ? export(file) : importFrom(file);
        } catch (IOException | RuntimeException e) { // boundary: shown to the user, the session goes on
            return "settings " + p[0] + " failed: " + e.getMessage();
        }
    }

    private String export(Path file) throws IOException {
        Map<String, JsonNode> sections = sink.sections();
        ObjectNode doc = MAPPER.createObjectNode();
        sections.forEach(doc::set);
        Path parent = file.toAbsolutePath().getParent();
        if (parent != null) Files.createDirectories(parent);
        Files.writeString(file, MAPPER.writeValueAsString(doc), StandardCharsets.UTF_8);
        return "exported " + sections.size() + " section(s) of " + sink.origin() + " to " + file;
    }

    private String importFrom(Path file) throws IOException {
        JsonNode doc = MAPPER.readTree(Files.readString(file, StandardCharsets.UTF_8));
        if (doc == null || !doc.isObject()) throw new IllegalArgumentException("not a JSON object of sections: " + file);
        int n = 0;
        var names = doc.fieldNames();
        while (names.hasNext()) {
            String name = names.next();
            sink.put(name, doc.get(name));
            n++;
        }
        return "imported " + n + " section(s) into " + sink.origin();
    }
}
