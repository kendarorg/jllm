package org.kendar.llm.evalrunner.harness;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.MappingIterator;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.csv.CsvMapper;
import com.fasterxml.jackson.dataformat.csv.CsvSchema;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import org.kendar.llm.evalrunner.report.PyFmt;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The task catalog of the upstream checkout ({@code catalog/task_catalog.csv} and each {@code tasks/<id>/task.yaml}) and
 * the selection of a run by level ({@link Levels}, {@link Task#level()}).
 */
public final class Catalog {

    static final ObjectMapper YAML = new YAMLMapper();

    private Catalog() {
    }

    public static List<Task> load(Path upstream) throws IOException {
        CsvMapper csv = new CsvMapper();
        CsvSchema schema = CsvSchema.emptySchema().withHeader();
        List<Task> out = new ArrayList<>();
        try (Reader in = Files.newBufferedReader(upstream.resolve("catalog").resolve("task_catalog.csv"), StandardCharsets.UTF_8);
             MappingIterator<Map<String, String>> rows = csv.readerFor(Map.class).with(schema).readValues(in)) {
            while (rows.hasNext()) {
                Map<String, String> r = rows.next();
                String id = r.get("task_id");
                Path dir = upstream.resolve("tasks").resolve(id);
                JsonNode meta = YAML.readTree(Files.readString(dir.resolve("task.yaml"), StandardCharsets.UTF_8));
                out.add(new Task(id, r.get("title"), r.get("domain"), r.get("difficulty"), dir, meta));
            }
        }
        return out;
    }

    /**
     * The tasks of {@code levels}, sorted by id; {@code ids} picks exact ids instead (an unknown one, one left out or one
     * of another level: {@link IllegalArgumentException}); the first {@code limit} of the list when given.
     */
    /**
     * The tasks of the levels (and of {@code domain}, when not blank), sorted by id; or the {@code ids}, each of which
     * must be in the levels and the domain. Then the first {@code limit}.
     */
    public static List<Task> select(List<Task> tasks, List<String> levels, String domain, List<String> ids, Integer limit) {
        boolean anyDomain = domain == null || domain.isBlank();
        Map<String, Task> byId = new LinkedHashMap<>();
        tasks.forEach(t -> byId.put(t.taskId(), t));
        List<Task> out;
        if (ids != null && !ids.isEmpty()) {
            List<String> missing = ids.stream().filter(i -> !byId.containsKey(i)).toList();
            if (!missing.isEmpty()) {
                throw new IllegalArgumentException("unknown task id: " + String.join(", ", missing));
            }
            out = ids.stream().map(byId::get).toList();
            List<String> left = out.stream().filter(t -> t.leftOut() != null).map(t -> t.taskId() + ": " + t.leftOut()).toList();
            if (!left.isEmpty()) {
                throw new IllegalArgumentException("task(s) in no level: " + String.join("; ", left));
            }
            List<String> wrong = out.stream().filter(t -> !levels.contains(t.level())).map(t -> t.taskId() + " is in " + t.level())
                    .toList();
            if (!wrong.isEmpty()) {
                throw new IllegalArgumentException("not in the requested levels " + Levels.label(levels) + ": " + String.join(", ", wrong));
            }
            List<String> other = out.stream().filter(t -> !anyDomain && !domain.equals(t.domain()))
                    .map(t -> t.taskId() + " is in " + t.domain()).toList();
            if (!other.isEmpty()) {
                throw new IllegalArgumentException("not in the domain " + domain + ": " + String.join(", ", other));
            }
        } else {
            out = tasks.stream().filter(t -> t.level() != null && levels.contains(t.level()))
                    .filter(t -> anyDomain || domain.equals(t.domain()))
                    .sorted(Comparator.comparing(Task::taskId, PyFmt.CODE_POINT_ORDER)).toList();
        }
        return limit != null && limit != 0 ? out.subList(0, Math.min(limit, out.size())) : out;
    }

    /** The ids of {@link #select} on the catalog of {@code upstream}. */
    public static List<String> ids(Path upstream, List<String> levels, String domain, List<String> ids, Integer limit)
            throws IOException {
        return select(load(upstream), levels, domain, ids, limit).stream().map(Task::taskId).toList();
    }
}
