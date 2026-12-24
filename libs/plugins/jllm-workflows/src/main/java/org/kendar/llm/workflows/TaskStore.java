package org.kendar.llm.workflows;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/** Where the task catalogue is kept: one set per user plus the global set, edited in place (the task carries its version). */
public interface TaskStore {
    List<TaskDef> listGlobal();

    List<TaskDef> listPersonal(String user);

    Optional<TaskDef> get(String scope, String user, String name);

    void save(String scope, String user, TaskDef task);

    void delete(String scope, String user, String name);

    /** Volatile store for tests. */
    final class Memory implements TaskStore {
        private final Map<String, String> data = new ConcurrentHashMap<>();

        private static String key(String scope, String user, String name) {
            return FlowLibrary.GLOBAL.equals(scope) ? "g/" + name : "p/" + user + "/" + name;
        }

        @Override
        public List<TaskDef> listGlobal() {
            return data.entrySet().stream().filter(e -> e.getKey().startsWith("g/")).map(e -> TaskDef.parse(e.getValue())).toList();
        }

        @Override
        public List<TaskDef> listPersonal(String user) {
            return data.entrySet().stream().filter(e -> e.getKey().startsWith("p/" + user + "/"))
                    .map(e -> TaskDef.parse(e.getValue())).toList();
        }

        @Override
        public Optional<TaskDef> get(String scope, String user, String name) {
            String s = data.get(key(scope, user, TaskDef.checkName(name)));
            return s == null ? Optional.empty() : Optional.of(TaskDef.parse(s));
        }

        @Override
        public void save(String scope, String user, TaskDef task) {
            data.put(key(scope, user, task.name()), task.doc().toString());
        }

        @Override
        public void delete(String scope, String user, String name) {
            data.remove(key(scope, user, name));
        }
    }

    /** {@code dir/global/<name>.json} and {@code dir/users/<user>/<name>.json}. */
    final class Files implements TaskStore {
        private final Path dir;

        public Files(Path dir) {
            this.dir = dir;
        }

        private static String safeUser(String s) {
            if (s == null || !s.matches("[A-Za-z0-9._@-]+") || s.contains("..")) {
                throw new FlowException(FlowException.Kind.INVALID_FLOW, "Bad name '" + s + "'");
            }
            return s;
        }

        private Path folder(String scope, String user) {
            return FlowLibrary.GLOBAL.equals(scope) ? dir.resolve("global") : dir.resolve("users").resolve(safeUser(user));
        }

        private List<TaskDef> all(Path folder) {
            if (!java.nio.file.Files.isDirectory(folder)) return List.of();
            try (Stream<Path> s = java.nio.file.Files.list(folder)) {
                List<TaskDef> out = new ArrayList<>();
                for (Path p : s.filter(p -> p.toString().endsWith(".json")).sorted().toList()) {
                    out.add(TaskDef.parse(java.nio.file.Files.readString(p)));
                }
                return out;
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        @Override
        public List<TaskDef> listGlobal() {
            return all(folder(FlowLibrary.GLOBAL, null));
        }

        @Override
        public List<TaskDef> listPersonal(String user) {
            return all(folder(FlowLibrary.PERSONAL, user));
        }

        @Override
        public Optional<TaskDef> get(String scope, String user, String name) {
            Path f = folder(scope, user).resolve(TaskDef.checkName(name) + ".json");
            try {
                return java.nio.file.Files.exists(f) ? Optional.of(TaskDef.parse(java.nio.file.Files.readString(f))) : Optional.empty();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        @Override
        public void save(String scope, String user, TaskDef task) {
            try {
                Path d = folder(scope, user);
                java.nio.file.Files.createDirectories(d);
                java.nio.file.Files.writeString(d.resolve(TaskDef.checkName(task.name()) + ".json"),
                        Json.M.writerWithDefaultPrettyPrinter().writeValueAsString(task.doc()));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        @Override
        public void delete(String scope, String user, String name) {
            try {
                java.nio.file.Files.deleteIfExists(folder(scope, user).resolve(TaskDef.checkName(name) + ".json"));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }
}
