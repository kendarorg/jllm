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
 * the selection of a run. Runnable here: tasks with no hook module, no environment Dockerfile overlay, no semantic judge,
 * no legacy oracle, one prompt round and an outcome test (see {@link Task#unsupported()}).
 */
public final class Catalog {

    public static final String DEFAULT_DOMAIN = "Software Engineering";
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
     * Tasks of one domain, sorted by id, minus the unsupported ones; {@code ids} picks exact ids (an unknown, foreign or
     * unsupported one: {@link IllegalArgumentException}); the first {@code limit} when given.
     */
    public static List<Task> select(List<Task> tasks, String domain, List<String> ids, Integer limit) {
        Map<String, Task> byId = new LinkedHashMap<>();
        tasks.forEach(t -> byId.put(t.taskId(), t));
        List<Task> out;
        if (ids != null && !ids.isEmpty()) {
            List<String> missing = ids.stream().filter(i -> !byId.containsKey(i)).toList();
            if (!missing.isEmpty()) {
                throw new IllegalArgumentException("unknown task id: " + String.join(", ", missing));
            }
            out = ids.stream().map(byId::get).toList();
            List<String> wrong = out.stream().filter(t -> !t.domain().equals(domain)).map(Task::taskId).toList();
            if (!wrong.isEmpty()) {
                throw new IllegalArgumentException("not in domain " + PyFmt.stringRepr(domain) + ": " + String.join(", ", wrong));
            }
            List<String> bad = out.stream().filter(t -> t.unsupported() != null).map(t -> t.taskId() + ": " + t.unsupported()).toList();
            if (!bad.isEmpty()) {
                throw new IllegalArgumentException("unsupported task(s): " + String.join("; ", bad));
            }
        } else {
            out = tasks.stream().filter(t -> t.domain().equals(domain))
                    .sorted(Comparator.comparing(Task::taskId, PyFmt.CODE_POINT_ORDER))
                    .filter(t -> t.unsupported() == null).toList();
        }
        return limit != null && limit != 0 ? out.subList(0, Math.min(limit, out.size())) : out;
    }

    /** The ids of {@link #select} on the catalog of {@code upstream}. */
    public static List<String> ids(Path upstream, String domain, List<String> ids, Integer limit) throws IOException {
        return select(load(upstream), domain == null || domain.isEmpty() ? DEFAULT_DOMAIN : domain, ids, limit).stream()
                .map(Task::taskId).toList();
    }
}
