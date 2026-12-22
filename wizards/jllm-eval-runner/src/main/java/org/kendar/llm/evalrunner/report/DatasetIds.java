package org.kendar.llm.evalrunner.report;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * The rows of a Hugging Face dataset split, read through the datasets-server API (paged) and cached as JSON lines under
 * {@code <results>/_cache/dataset-rows/}, in dataset order; and their sorted {@code instance_id}s (the same order for
 * every runner), cached as JSON under {@code <results>/_cache/dataset-ids/}.
 */
public final class DatasetIds {
    public static final URI HF_DATASETS_SERVER = URI.create("https://datasets-server.huggingface.co");
    static final int PAGE = 100;
    private static final int ATTEMPTS = 5;

    private final Path cache;
    private final Path rowsCache;
    private final URI server;
    private final String token;
    private final HttpClient http;

    /** {@code results}: the {@code eval/results} folder; HF_TOKEN from the environment is sent as bearer when set. */
    public DatasetIds(Path results) {
        this(results.resolve("_cache").resolve("dataset-ids"), HF_DATASETS_SERVER, System.getenv("HF_TOKEN"));
    }

    /** {@code cacheDir}: the folder of the id lists; the rows go to its sibling {@code dataset-rows}. */
    DatasetIds(Path cacheDir, URI server, String token) {
        this.cache = cacheDir;
        this.rowsCache = cacheDir.resolveSibling("dataset-rows");
        this.server = server;
        this.token = token == null || token.isBlank() ? null : token;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).followRedirects(HttpClient.Redirect.NORMAL).build();
    }

    private static String fileName(String dataset, String split) {
        return (dataset + "__" + split).replaceAll("[^A-Za-z0-9._-]", "_");
    }

    /** The cache file of the ids of a dataset split. */
    public Path cacheFile(String dataset, String split) {
        return cache.resolve(fileName(dataset, split) + ".json");
    }

    /** The cache file of the rows of a dataset split. */
    public Path rowsFile(String dataset, String split) {
        return rowsCache.resolve(fileName(dataset, split) + ".jsonl");
    }

    /**
     * The sorted instance ids of {@code dataset}/{@code split}; the first {@code limit} when it is positive.
     *
     * @throws IOException when they are neither cached nor readable from the server
     */
    public List<String> ids(String dataset, String split, Integer limit) throws IOException {
        Path f = cacheFile(dataset, split);
        List<String> ids = new ArrayList<>();
        if (Files.isRegularFile(f)) {
            RunReport.JSON.readTree(f.toFile()).forEach(x -> ids.add(x.asText()));
        } else {
            for (ObjectNode r : rows(dataset, split)) {
                JsonNode id = r.get("instance_id");
                if (id == null || id.isNull()) {
                    throw new IOException("dataset " + dataset + " has no instance_id column");
                }
                ids.add(id.asText());
            }
            ids.sort(PyFmt.CODE_POINT_ORDER);
            Files.createDirectories(f.getParent());
            Path tmp = f.resolveSibling(f.getFileName() + ".tmp");
            RunReport.JSON.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), ids);
            Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING);
        }
        return limit != null && limit > 0 && limit < ids.size() ? List.copyOf(ids.subList(0, limit)) : List.copyOf(ids);
    }

    /** Every row of {@code dataset}/{@code split}, in dataset order (from the cache when there). */
    public List<ObjectNode> rows(String dataset, String split) throws IOException {
        Path f = rowsFile(dataset, split);
        List<ObjectNode> rows = new ArrayList<>();
        if (Files.isRegularFile(f)) {
            for (String line : PyFmt.splitLines(Files.readString(f, StandardCharsets.UTF_8))) {
                if (!line.isBlank()) {
                    rows.add((ObjectNode) RunReport.JSON.readTree(line));
                }
            }
            return rows;
        }
        rows.addAll(fetch(dataset, split));
        StringBuilder b = new StringBuilder();
        rows.forEach(r -> b.append(PyJson.dumps(r)).append('\n'));
        Files.createDirectories(f.getParent());
        Path tmp = f.resolveSibling(f.getFileName() + ".tmp");
        Files.writeString(tmp, b.toString(), StandardCharsets.UTF_8);
        Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING);
        return rows;
    }

    /**
     * The rows of {@code ids} (all of them, in the order of {@code ids}), else the first {@code limit} of the split in
     * dataset order.
     *
     * @throws IllegalArgumentException when an id is not in the dataset
     */
    public List<ObjectNode> select(String dataset, String split, List<String> ids, Integer limit) throws IOException {
        List<ObjectNode> all = rows(dataset, split);
        List<ObjectNode> out = new ArrayList<>();
        if (ids != null && !ids.isEmpty()) {
            Map<String, ObjectNode> byId = new HashMap<>();
            all.forEach(r -> byId.putIfAbsent(r.path("instance_id").asText(), r));
            TreeSet<String> missing = new TreeSet<>(PyFmt.CODE_POINT_ORDER);
            for (String id : ids) {
                if (!byId.containsKey(id)) {
                    missing.add(id);
                } else if (!out.contains(byId.get(id))) {
                    out.add(byId.get(id));
                }
            }
            if (!missing.isEmpty()) {
                throw new IllegalArgumentException("not in " + dataset + ": " + String.join(", ", missing));
            }
        } else {
            out.addAll(all);
        }
        return limit != null && limit < out.size() ? new ArrayList<>(out.subList(0, limit)) : out;
    }

    private List<ObjectNode> fetch(String dataset, String split) throws IOException {
        String config = config(dataset, split);
        List<ObjectNode> rows = new ArrayList<>();
        int offset = 0;
        while (true) {
            JsonNode page = get("/rows?dataset=" + enc(dataset) + "&config=" + enc(config) + "&split=" + enc(split)
                    + "&offset=" + offset + "&length=" + PAGE);
            JsonNode list = page.path("rows");
            for (JsonNode r : list) {
                if (r.path("truncated_cells").size() > 0) {
                    throw new IOException("dataset " + dataset + ": the server truncated cells " + r.get("truncated_cells")
                            + " of row " + r.path("row_idx").asText());
                }
                JsonNode row = r.get("row");
                if (row == null || !row.isObject()) {
                    throw new IOException("dataset " + dataset + ": a row without data");
                }
                rows.add((ObjectNode) row);
            }
            offset += list.size();
            long total = page.path("num_rows_total").asLong(-1);
            if (list.isEmpty() || (total >= 0 && offset >= total) || (total < 0 && list.size() < PAGE)) {
                return rows;
            }
        }
    }

    /** The config holding {@code split}: from {@code /splits}, {@code default} when the server does not say. */
    private String config(String dataset, String split) {
        try {
            JsonNode splits = get("/splits?dataset=" + enc(dataset)).path("splits");
            String found = null;
            for (JsonNode s : splits) {
                if (split.equals(s.path("split").asText()) && s.hasNonNull("config")) {
                    String c = s.get("config").asText();
                    if ("default".equals(c)) {
                        return c;
                    }
                    found = found == null ? c : found;
                }
            }
            return found == null ? "default" : found;
        } catch (IOException e) {
            return "default";
        }
    }

    private JsonNode get(String pathAndQuery) throws IOException {
        URI uri = URI.create(server.toString().replaceAll("/+$", "") + pathAndQuery);
        HttpRequest.Builder b = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(60)).header("Accept", "application/json");
        if (token != null) {
            b.header("Authorization", "Bearer " + token);
        }
        IOException last = null;
        for (int attempt = 1; attempt <= ATTEMPTS; attempt++) {
            HttpResponse<String> r;
            try {
                r = http.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted", e);
            } catch (IOException e) {
                last = e;
                pause(attempt, null);
                continue;
            }
            if (r.statusCode() == 200) {
                return RunReport.JSON.readTree(r.body());
            }
            last = new IOException("GET " + uri + ": HTTP " + r.statusCode() + " " + abbreviate(r.body()));
            if (r.statusCode() != 429 && r.statusCode() < 500) {
                throw last;
            }
            pause(attempt, r.headers().firstValue("Retry-After").orElse(null));
        }
        throw last;
    }

    private static void pause(int attempt, String retryAfter) throws IOException {
        if (attempt >= ATTEMPTS) {
            return;
        }
        long ms = 1000L * attempt;
        if (retryAfter != null && retryAfter.matches("\\d+")) {
            ms = Math.min(Long.parseLong(retryAfter), 30) * 1000L;
        }
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted", e);
        }
    }

    private static String abbreviate(String s) {
        return s == null ? "" : s.length() > 200 ? s.substring(0, 200) + "..." : s;
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }
}
