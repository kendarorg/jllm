package org.kendar.llm.web.users;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.harness.identity.UserRepository;
import org.kendar.llm.harness.identity.UserSpendRepository;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Stream;

/**
 * {@link UserSpendRepository} as one JSON file per user, {@code <dir>/<userId>.json}:
 * {@code {"periods": {"2026-12": {"costUsd": 1.5, "unpricedTurns": 0}}}}. Every change reads and rewrites the file under
 * the lock of {@link JsonFiles} and is moved over the old file, so a reader never sees half a file and concurrent adds
 * of this process never lose cost. For one server instance; several instances share a database instead.
 */
public final class FileUserSpendRepository implements UserSpendRepository {

    private final Path dir;
    private final ObjectMapper mapper;

    public FileUserSpendRepository(Path dir, ObjectMapper mapper) {
        this.dir = dir;
        this.mapper = mapper;
    }

    private Path file(String userId) {
        if (!UserRepository.validId(userId)) throw new IllegalArgumentException("Invalid user id: " + userId);
        return dir.resolve(userId + ".json");
    }

    @Override
    public void add(String userId, String periodKey, double costUsd, int unpricedTurns) {
        JsonFiles.update(mapper, file(userId), n -> {
            ObjectNode periods = n.withObject("periods");
            JsonNode old = periods.path(periodKey);
            periods.putObject(periodKey)
                    .put("costUsd", old.path("costUsd").asDouble(0) + costUsd)
                    .put("unpricedTurns", old.path("unpricedTurns").asInt(0) + unpricedTurns);
        });
    }

    @Override
    public Spend get(String userId, String periodKey) {
        return read(file(userId), periodKey);
    }

    private Spend read(Path file, String periodKey) {
        if (!Files.isRegularFile(file)) return Spend.ZERO;
        try {
            JsonNode p = mapper.readTree(file.toFile()).path("periods").path(periodKey);
            return p.isObject() ? new Spend(p.path("costUsd").asDouble(0), p.path("unpricedTurns").asInt(0)) : Spend.ZERO;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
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
