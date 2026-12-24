package org.kendar.llm.setup.apply;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.setup.SetupException;
import org.kendar.llm.setup.draft.DraftService;
import org.kendar.llm.setup.draft.WizardChoices;
import org.kendar.llm.web.sql.Database;
import org.kendar.llm.web.sql.Dialect;
import org.kendar.llm.web.sql.SqlConfig;
import org.kendar.llm.web.sql.SqlSettingsSink;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.ResultSetMetaData;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * The zip group 8 offers next to the run command, built from the draft exactly as apply writes it, with the start
 * scripts ({@code .sh}, {@code .ps1}) beside the data. Command line: the {@code settings.json} apply writes, which the
 * scripts pass with {@code --settings}. Web: a SQL script for SQLite, MySQL or PostgreSQL that creates the jllm tables
 * in an empty database and fills them with the settings, roles, users and global skills; the scripts start jllm-web on
 * that SQL store.
 */
public final class Export {

    /** A file to download. */
    public record File(String name, byte[] content) {
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern CREATE_TABLE = Pattern.compile("(?m)^CREATE TABLE (?:IF NOT EXISTS )?(\\w+)");

    private Export() {
    }

    /**
     * The zip of the interface chosen in group 0.
     *
     * @param dialect web only: {@code sqlite}, {@code mysql} or {@code postgres}; ignored for the command line
     */
    public static File bundle(DraftService drafts, String dialect) {
        WizardChoices choices = drafts.choices().orElse(null);
        Target target = Target.of(choices);
        Map<String, String> files = new LinkedHashMap<>();
        String folder;
        if (target.web()) {
            Dialect d = dialect(dialect);
            folder = "jllm-web-" + d.dir();
            files.put("jllm-" + d.dir() + ".sql", sql(drafts, choices, d, Map.of()));
        } else {
            folder = "jllm-cli";
            files.put(Target.CLI_SETTINGS, settings(drafts, target, choices));
        }
        ObjectNode entry = RunCommand.bundleEntry(drafts);
        String solution = entry.get("solution").asText();
        files.put("start-jllm-" + solution + ".sh", entry.at("/scripts/sh").asText());
        files.put("start-jllm-" + solution + ".ps1", entry.at("/scripts/ps1").asText());
        return new File(folder + ".zip", zip(folder, files));
    }

    private static String settings(DraftService drafts, Target target, WizardChoices choices) {
        Path stage = new Applier(drafts).stageChecked(target, choices);
        try {
            return Files.readString(stage.resolve(Target.CLI_SETTINGS), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read the staged settings", e);
        } finally {
            Applier.deleteTree(stage);
        }
    }

    /**
     * The rows come from a scratch SQLite store that apply's own SQL write fills, so they are what apply would store.
     *
     * @param sections settings sections stored on top of the draft (the Docker bundle's snapshot store)
     */
    static String sql(DraftService drafts, WizardChoices choices, Dialect target, Map<String, JsonNode> sections) {
        Path stage = new Applier(drafts).stageChecked(new Target(true, null, true), choices);
        try {
            try (Database db = Database.open(sqlite(fill(stage, sections)))) {
                return script(db, target);
            }
        } finally {
            Applier.deleteTree(stage);
        }
    }

    /** A SQLite database file with the jllm schema, filled as apply's SQL write fills a store. */
    static byte[] sqliteDatabase(DraftService drafts, WizardChoices choices, Map<String, JsonNode> sections) {
        Path stage = new Applier(drafts).stageChecked(new Target(true, null, true), choices);
        try {
            return Files.readAllBytes(fill(stage, sections));
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read the SQLite database", e);
        } finally {
            Applier.deleteTree(stage);
        }
    }

    /** Fills {@code export.db} in the stage from the staged tree and closes it; returns the file. */
    private static Path fill(Path stage, Map<String, JsonNode> sections) {
        Path file = stage.resolve("export.db");
        try (Database db = Database.open(sqlite(file))) {
            Applier.replaceSql(db, stage, true);
            SqlSettingsSink sink = new SqlSettingsSink(db);
            sections.forEach(sink::put);
        }
        return file;
    }

    private static SqlConfig sqlite(Path file) {
        return new SqlConfig("jdbc:sqlite:" + file.toAbsolutePath().toString().replace('\\', '/'), null, null, 1, null);
    }

    private static byte[] zip(String folder, Map<String, String> files) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes, StandardCharsets.UTF_8)) {
            for (Map.Entry<String, String> file : files.entrySet()) {
                zip.putNextEntry(new ZipEntry(folder + "/" + file.getKey()));
                zip.write(file.getValue().getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot build the zip", e);
        }
        return bytes.toByteArray();
    }

    static Dialect dialect(String name) {
        for (Dialect d : Dialect.values()) {
            if (d.dir().equals(name)) {
                return d;
            }
        }
        throw SetupException.badRequest("The SQL dialect must be sqlite, mysql or postgres");
    }

    /** The target schema, then every row of the scratch store, table by table in schema order (parents first). */
    static String script(Database source, Dialect target) {
        StringBuilder out = new StringBuilder();
        out.append("-- jllm SQL store, ").append(target.dir()).append(": the tables, then the settings, roles, users and ")
                .append("global skills of the setup wizard.\n")
                .append("-- Run it on a new, empty database").append(target == Dialect.MYSQL ? " (utf8mb4)" : "")
                .append(", then start jllm-web with the start script of this folder.\n")
                .append("-- It holds password hashes: keep it private.\n\n");
        out.append(schema(target).strip()).append("\n\n");
        // the schema adds the fixed admin role; the rows below hold it as the store has it
        out.append("DELETE FROM role_tools WHERE role = 'admin';\n");
        out.append("DELETE FROM roles WHERE name = 'admin';\n");
        for (String table : tables(schema(Dialect.SQLITE))) {
            for (String insert : inserts(source, table, target)) {
                out.append(insert).append('\n');
            }
        }
        return out.toString();
    }

    private static List<String> inserts(Database source, String table, Dialect target) {
        return source.tx(tx -> tx.query("SELECT * FROM " + table + " ORDER BY rowid", rs -> {
            ResultSetMetaData meta = rs.getMetaData();
            List<String> columns = new ArrayList<>();
            List<String> values = new ArrayList<>();
            for (int i = 1; i <= meta.getColumnCount(); i++) {
                columns.add(meta.getColumnName(i).toLowerCase(Locale.ROOT));
                values.add(literal(rs.getObject(i), target));
            }
            return "INSERT INTO " + table + " (" + String.join(", ", columns) + ") VALUES ("
                    + String.join(", ", values) + ");";
        }));
    }

    /** A SQL literal: numbers as they are, text quoted ({@code ''}; MySQL also reads {@code \} as an escape). */
    static String literal(Object value, Dialect target) {
        if (value == null) {
            return "NULL";
        }
        if (value instanceof Number) {
            return value.toString();
        }
        String text = value.toString();
        if (target == Dialect.MYSQL) {
            text = text.replace("\\", "\\\\");
        }
        return "'" + text.replace("'", "''") + "'";
    }

    static List<String> tables(String schema) {
        List<String> out = new ArrayList<>();
        Matcher m = CREATE_TABLE.matcher(schema);
        while (m.find()) {
            out.add(m.group(1));
        }
        return out;
    }

    private static String schema(Dialect dialect) {
        String path = "/db/" + dialect.dir() + "/schema.sql";
        try (InputStream in = Database.class.getResourceAsStream(path)) {
            if (in == null) {
                throw new IllegalStateException("Missing " + path);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read " + path, e);
        }
    }

    /** The answer of the download endpoint: the file name and its bytes in base64. */
    public static ObjectNode json(File file) {
        ObjectNode out = MAPPER.createObjectNode();
        out.put("name", file.name());
        out.put("base64", Base64.getEncoder().encodeToString(file.content()));
        return out;
    }
}
