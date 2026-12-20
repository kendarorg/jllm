package org.kendar.llm.evalrunner.bench;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.kendar.llm.evalrunner.RunnerException;
import org.kendar.llm.evalrunner.driver.Drivers;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** The benches of {@code benches.json}, checked when loaded. */
public final class BenchCatalog {

    static final Set<String> TYPES = Set.of("text", "number", "decimal", "select", "checks", "bool", "list", "preset", "run");

    private final List<Bench> benches;

    public BenchCatalog(List<Bench> benches) {
        benches.forEach(BenchCatalog::check);
        Set<String> ids = new HashSet<>();
        benches.forEach(b -> {
            if (!ids.add(b.id())) {
                throw new IllegalArgumentException("Duplicate bench id " + b.id());
            }
        });
        this.benches = List.copyOf(benches);
    }

    public static BenchCatalog load() {
        try (InputStream in = BenchCatalog.class.getResourceAsStream("/benches.json")) {
            if (in == null) {
                throw new IllegalStateException("benches.json missing from the class path");
            }
            return new BenchCatalog(new ObjectMapper().readValue(in, new TypeReference<List<Bench>>() {
            }));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public List<Bench> all() {
        return benches;
    }

    public Bench get(String id) {
        return benches.stream().filter(b -> b.id().equals(id)).findFirst()
                .orElseThrow(() -> RunnerException.notFound("No bench '" + id + "'"));
    }

    private static void check(Bench bench) {
        if (bench.id() == null || bench.driver() == null || bench.workdir() == null) {
            throw new IllegalArgumentException("Bench " + bench.id() + ": id, driver and workdir are required");
        }
        if (!Drivers.names().contains(bench.driver())) {
            throw new IllegalArgumentException("Bench " + bench.id() + ": unknown driver " + bench.driver());
        }
        Set<String> keys = new HashSet<>();
        for (Bench.Field field : bench.fields()) {
            String where = "Bench " + bench.id() + " field " + field.key();
            if (field.key() == null || !keys.add(field.key())) {
                throw new IllegalArgumentException(where + ": missing or duplicate key");
            }
            if (!TYPES.contains(field.type())) {
                throw new IllegalArgumentException(where + ": unknown type " + field.type());
            }
            if ("select".equals(field.type()) && field.options().isEmpty()) {
                throw new IllegalArgumentException(where + ": a select needs options");
            }
            if ("preset".equals(field.type()) && field.presetDir() == null) {
                throw new IllegalArgumentException(where + ": a preset needs presetDir");
            }
            if ("run".equals(field.type()) && (bench.runs() == null || !field.key().equals(bench.runs().resumeField()))) {
                throw new IllegalArgumentException(where + ": a run field must be the resume field of runs");
            }
        }
        for (String key : bench.requireOneOf()) {
            if (bench.field(key) == null) {
                throw new IllegalArgumentException("Bench " + bench.id() + ": requireOneOf names unknown field " + key);
            }
        }
    }
}
