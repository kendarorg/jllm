package org.kendar.llm.web.users;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.harness.identity.CostBudget;
import org.kendar.llm.harness.identity.SpendingManager;
import org.kendar.llm.harness.identity.UserRepository;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * {@link SpendingManager} as one JSON file per user, {@code <dir>/<userId>.json}:
 * {@code {"periods": {"2026-12": {"costUsd": 1.5, "unpricedTurns": 0}}}}. Every change, and the read-compare-write of
 * {@link #begin}, runs under the lock of {@link JsonFiles} (one for all files: they are small and written rarely) and
 * is moved over the old file, so a reader never sees half a file and concurrent turns of this process never lose cost
 * nor pass the same spend. For one server instance; several instances share a database instead.
 */
public final class FileSpendingManager implements SpendingManager {

    private final Path dir;
    private final ObjectMapper mapper;
    private final Clock clock;

    public FileSpendingManager(Path dir, ObjectMapper mapper, Clock clock) {
        this.dir = dir;
        this.mapper = mapper;
        this.clock = clock;
    }

    private Path file(String userId) {
        if (!UserRepository.validId(userId)) throw new IllegalArgumentException("Invalid user id: " + userId);
        return dir.resolve(userId + ".json");
    }

    private List<String> keys() {
        Instant now = Instant.now(clock);
        List<String> keys = new ArrayList<>();
        for (CostBudget.Period p : CostBudget.Period.values()) keys.add(p.key(now));
        return keys;
    }

    private static void change(ObjectNode periods, String key, double cost, int unpriced) {
        JsonNode old = periods.path(key);
        periods.putObject(key)
                .put("costUsd", old.path("costUsd").asDouble(0) + cost)
                .put("unpricedTurns", old.path("unpricedTurns").asInt(0) + unpriced);
    }

    @Override
    public Admission begin(String userId, String limitPeriodKey, double limitUsd, double provisionalUsd) {
        List<String> keys = keys();
        Admission[] out = new Admission[1];
        JsonFiles.update(mapper, file(userId), n -> {
            ObjectNode periods = n.withObject("periods");
            JsonNode entry = periods.path(limitPeriodKey);
            double used = entry.path("costUsd").asDouble(0);
            int unpriced = entry.path("unpricedTurns").asInt(0);
            if (used >= limitUsd) {
                out[0] = new Admission(false, userId, List.of(), 0, used, unpriced);
                return;
            }
            for (String key : keys) change(periods, key, provisionalUsd, 0);
            out[0] = new Admission(true, userId, keys, provisionalUsd, used, unpriced);
        });
        return out[0];
    }

    @Override
    public void settle(Admission admission, double actualUsd, int unpricedTurns) {
        if (!admission.admitted()) return;
        double delta = actualUsd - admission.provisionalUsd();
        JsonFiles.update(mapper, file(admission.userId()), n -> {
            ObjectNode periods = n.withObject("periods");
            for (String key : admission.periodKeys()) {
                // an admin reset removed the entry (and the provisional amount with it): the real cost starts it again
                change(periods, key, periods.path(key).isObject() ? delta : actualUsd, unpricedTurns);
            }
        });
    }

    @Override
    public void release(Admission admission) {
        if (!admission.admitted()) return;
        JsonFiles.update(mapper, file(admission.userId()), n -> {
            ObjectNode periods = n.withObject("periods");
            for (String key : admission.periodKeys()) {
                if (periods.path(key).isObject()) change(periods, key, -admission.provisionalUsd(), 0);
            }
        });
    }

    @Override
    public void add(String userId, double costUsd, int unpricedTurns) {
        List<String> keys = keys();
        JsonFiles.update(mapper, file(userId), n -> {
            ObjectNode periods = n.withObject("periods");
            for (String key : keys) change(periods, key, costUsd, unpricedTurns);
        });
    }

    @Override
    public Spend get(String userId, String periodKey) {
        return read(file(userId), periodKey);
    }

    private Spend read(Path file, String periodKey) {
        JsonNode p;
        // under the write lock: on Windows an open reader makes the replacing move of a concurrent write fail
        synchronized (JsonFiles.LOCK) {
            if (!Files.isRegularFile(file)) return Spend.ZERO;
            try {
                p = mapper.readTree(file.toFile()).path("periods").path(periodKey);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        return p.isObject()
                ? new Spend(Math.max(0, p.path("costUsd").asDouble(0)), p.path("unpricedTurns").asInt(0))
                : Spend.ZERO;
    }

    @Override
    public Map<String, Spend> list(String periodKey) {
        Map<String, Spend> out = new LinkedHashMap<>();
        if (!Files.isDirectory(dir)) return out;
        try (Stream<Path> files = Files.list(dir)) {
            files.filter(f -> f.getFileName().toString().endsWith(".json")).sorted().forEach(f -> {
                String name = f.getFileName().toString();
                String id = name.substring(0, name.length() - ".json".length());
                Spend s = read(f, periodKey);
                if (!s.equals(Spend.ZERO)) out.put(id, s);
            });
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out;
    }

    @Override
    public void reset(String userId, String periodKey) {
        Path f = file(userId);
        if (!Files.isRegularFile(f)) return;
        JsonFiles.update(mapper, f, n -> n.withObject("periods").remove(periodKey));
    }

    @Override
    public void deleteUser(String userId) {
        JsonFiles.delete(file(userId));
    }
}
