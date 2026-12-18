package org.kendar.llm.evalrunner.report;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DatasetIdsTest {
    @TempDir
    Path tmp;
    private HttpServer server;
    private final AtomicInteger rowsCalls = new AtomicInteger();
    private final List<String> queries = new CopyOnWriteArrayList<>();
    private final Map<String, String> auth = new ConcurrentHashMap<>();
    private volatile boolean splitsFail;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/splits", ex -> {
            String body = splitsFail ? "{\"error\":\"x\"}"
                    : "{\"splits\":[{\"dataset\":\"o/d\",\"config\":\"cfg\",\"split\":\"train\"},{\"dataset\":\"o/d\",\"config\":\"cfg\",\"split\":\"test\"}]}";
            reply(ex, splitsFail ? 404 : 200, body);
        });
        server.createContext("/rows", ex -> {
            rowsCalls.incrementAndGet();
            String q = ex.getRequestURI().getRawQuery();
            queries.add(q);
            auth.put("h", String.valueOf(ex.getRequestHeaders().getFirst("Authorization")));
            if (q.contains("dataset=o%2Fnone")) {
                reply(ex, 404, "{\"error\":\"not found\"}");
                return;
            }
            int offset = Integer.parseInt(q.replaceAll(".*offset=(\\d+).*", "$1"));
            int total = 230;
            StringBuilder rows = new StringBuilder();
            for (int i = offset; i < Math.min(offset + DatasetIds.PAGE, total); i++) {
                rows.append(rows.isEmpty() ? "" : ",").append("{\"row_idx\":").append(i)
                        .append(",\"row\":{\"instance_id\":\"repo__x-").append(1000 - i).append("\",\"patch\":\"p\"}}");
            }
            reply(ex, 200, "{\"rows\":[" + rows + "],\"num_rows_total\":" + total + "}");
        });
        server.start();
    }

    private static void reply(com.sun.net.httpserver.HttpExchange ex, int code, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(code, b.length);
        ex.getResponseBody().write(b);
        ex.close();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private DatasetIds ids(String token) {
        return new DatasetIds(tmp.resolve("cache"), URI.create("http://127.0.0.1:" + server.getAddress().getPort()), token);
    }

    @Test
    void pagedSortedAndCached() throws IOException {
        List<String> all = ids("tok").ids("o/d", "test", null);
        assertEquals(230, all.size());
        List<String> sorted = new ArrayList<>(all);
        sorted.sort(String::compareTo);
        assertEquals(sorted, all);
        assertEquals("repo__x-999", all.get(all.size() - 1)); // string order, as sorted() in Python
        assertEquals(3, rowsCalls.get());
        assertTrue(queries.get(0).contains("config=cfg") && queries.get(0).contains("split=test") && queries.get(2).contains("offset=200"));
        assertEquals("Bearer tok", auth.get("h"));
        assertTrue(Files.isRegularFile(tmp.resolve("cache/o_d__test.json")));
        assertEquals(all.subList(0, 5), ids(null).ids("o/d", "test", 5));
        assertEquals(3, rowsCalls.get()); // from the cache
    }

    @Test
    void rowsInDatasetOrderSelectedByIdOrLimitAndCached() throws IOException {
        DatasetIds d = ids(null);
        List<com.fasterxml.jackson.databind.node.ObjectNode> rows = d.rows("o/d", "test");
        assertEquals(230, rows.size());
        assertEquals("repo__x-1000", rows.get(0).get("instance_id").asText()); // dataset order, not sorted
        assertEquals("p", rows.get(0).get("patch").asText());
        assertTrue(Files.isRegularFile(tmp.resolve("dataset-rows/o_d__test.jsonl")));
        assertEquals(List.of("repo__x-990", "repo__x-1000"), d.select("o/d", "test", List.of("repo__x-990", "repo__x-1000"), null)
                .stream().map(r -> r.get("instance_id").asText()).toList());
        assertEquals(2, d.select("o/d", "test", null, 2).size());
        IllegalArgumentException missing = assertThrows(IllegalArgumentException.class,
                () -> d.select("o/d", "test", List.of("nope"), null));
        assertEquals("not in o/d: nope", missing.getMessage());
        assertEquals(230, d.ids("o/d", "test", null).size());
        assertEquals(3, rowsCalls.get()); // ids and selections from the cached rows
    }

    @Test
    void defaultConfigWhenSplitsFailAndErrorsSurface() {
        splitsFail = true;
        assertThrows(IOException.class, () -> ids(null).ids("o/none", "test", null));
        assertTrue(queries.get(0).contains("config=default"));
        assertEquals("null", auth.get("h"));
    }
}
