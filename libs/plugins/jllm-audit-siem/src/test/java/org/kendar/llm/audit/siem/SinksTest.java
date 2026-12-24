package org.kendar.llm.audit.siem;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.kendar.llm.harness.audit.AuditRecord;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class SinksTest {
    private static final ObjectMapper M = new ObjectMapper();

    record Req(String path, Map<String, String> headers, String body) {
    }

    private HttpServer server;
    private final BlockingQueue<Req> reqs = new LinkedBlockingQueue<>();
    private int status = 200;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> h = new java.util.HashMap<>();
            ex.getRequestHeaders().forEach((k, v) -> h.put(k.toLowerCase(), v.get(0)));
            reqs.add(new Req(ex.getRequestURI().getPath(), h, body));
            ex.sendResponseHeaders(status, -1);
            ex.close();
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private URI url(String path) {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + path);
    }

    private Req take() throws InterruptedException {
        Req r = reqs.poll(5, TimeUnit.SECONDS);
        assertNotNull(r, "no request received");
        return r;
    }

    static AuditRecord rec(String id) {
        return new AuditRecord(id, Instant.parse("2026-01-02T03:04:05.678Z"), "alice", "role.save", "admin",
                "d \"x\"", "node-1", "chat-1");
    }

    @Test
    void splunkEnvelopeAndHeaders() throws Exception {
        new SplunkHecSink(url("/services/collector/event"), "tok", "audit", null)
                .send(List.of(rec("id-1"), rec("id-2")));
        Req r = take();
        assertEquals("Splunk tok", r.headers().get("authorization"));
        assertEquals("/services/collector/event", r.path());
        try (var it = M.readerFor(JsonNode.class).readValues(r.body())) {
            JsonNode a = (JsonNode) it.next();
            JsonNode b = (JsonNode) it.next();
            assertEquals("id-1", a.at("/fields/audit_id").asText());
            assertEquals("id-2", b.at("/fields/audit_id").asText());
            assertEquals("jllm:audit", a.get("sourcetype").asText());
            assertEquals("audit", a.get("index").asText());
            assertEquals("node-1", a.get("host").asText());
            assertEquals("role.save", a.at("/event/action").asText());
            assertEquals(1767323045.678, a.get("time").asDouble(), 0.0001);
        }
    }

    @Test
    void elasticBulkUsesIndexOpWithRecordIdAsDocId() throws Exception {
        new ElasticBulkSink(url(""), "aud", "KEY").send(List.of(rec("id-1"), rec("id-2")));
        Req r = take();
        assertEquals("/_bulk", r.path());
        assertEquals("ApiKey KEY", r.headers().get("authorization"));
        assertEquals("application/x-ndjson", r.headers().get("content-type"));
        assertTrue(r.body().endsWith("\n"));
        String[] lines = r.body().split("\n");
        assertEquals(4, lines.length);
        JsonNode act = M.readTree(lines[0]);
        assertEquals("aud", act.at("/index/_index").asText());
        assertEquals("id-1", act.at("/index/_id").asText());
        assertNull(act.get("create"));
        JsonNode doc = M.readTree(lines[1]);
        assertEquals("id-1", doc.get("id").asText());
        assertEquals("2026-01-02T03:04:05.678Z", doc.get("@timestamp").asText());
        assertEquals("id-2", M.readTree(lines[2]).at("/index/_id").asText());
    }

    @Test
    void elasticWithoutKeyHasNoAuthHeader() throws Exception {
        new ElasticBulkSink(url("/"), "aud", null).send(List.of(rec("id-1")));
        assertNull(take().headers().get("authorization"));
    }

    @Test
    void httpJsonIsNdjsonWithExtraHeaders() throws Exception {
        new HttpJsonSink(url("/in"), Map.of("X-Key", "k")).send(List.of(rec("id-1"), rec("id-2")));
        Req r = take();
        assertEquals("k", r.headers().get("x-key"));
        assertEquals("application/x-ndjson", r.headers().get("content-type"));
        String[] lines = r.body().split("\n");
        assertEquals(2, lines.length);
        assertEquals("id-2", M.readTree(lines[1]).get("id").asText());
        assertEquals("chat-1", M.readTree(lines[0]).get("chatId").asText());
    }

    @Test
    void non2xxFails() {
        status = 503;
        IOException e = assertThrows(IOException.class,
                () -> new HttpJsonSink(url("/in"), null).send(List.of(rec("id-1"))));
        assertTrue(e.getMessage().contains("503"));
    }

    @Test
    void nonHttpUrlRejected() {
        assertThrows(IllegalArgumentException.class, () -> new HttpJsonSink(URI.create("file:///x"), null));
    }

    @Test
    void syslogLineIsRfc5424() throws Exception {
        String line = SyslogSink.format(rec("id-1"), "jllm", "fallback");
        // <13*8+6=110>1 TIMESTAMP HOST APP PROCID MSGID SD MSG
        assertTrue(line.startsWith("<110>1 2026-01-02T03:04:05.678Z node-1 jllm - role.save "
                + "[jllm@32473 id=\"id-1\" chat=\"chat-1\"] {"), line);
        String json = line.substring(line.indexOf("] {") + 2);
        assertEquals("id-1", M.readTree(json).get("id").asText());
        AuditRecord noNode = new AuditRecord("id-2", Instant.EPOCH, null, "a b", null, null, null, null);
        String l2 = SyslogSink.format(noNode, "jllm", "fb");
        assertTrue(l2.contains(" fb jllm - a_b [jllm@32473 id=\"id-2\"] {"), l2);
    }

    @Test
    void syslogTcpUsesOctetCounting() throws Exception {
        try (ServerSocket ss = new ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
            ss.setSoTimeout(5000);
            SyslogSink sink = new SyslogSink(SyslogSink.Transport.TCP, "127.0.0.1", ss.getLocalPort(), "jllm");
            sink.send(List.of(rec("id-1"), rec("id-2")));
            try (Socket s = ss.accept()) {
                s.setSoTimeout(5000);
                InputStream in = s.getInputStream();
                for (String id : List.of("id-1", "id-2")) {
                    int len = 0, c;
                    while ((c = in.read()) != ' ') {
                        assertTrue(c >= '0' && c <= '9', "bad length char " + c);
                        len = len * 10 + (c - '0');
                    }
                    byte[] b = in.readNBytes(len);
                    assertEquals(len, b.length);
                    String msg = new String(b, StandardCharsets.UTF_8);
                    assertTrue(msg.startsWith("<110>1 "), msg);
                    assertTrue(msg.contains("id=\"" + id + "\""), msg);
                }
            } finally {
                sink.close();
            }
        }
    }

    @Test
    void syslogUdpOneDatagramPerRecord() throws Exception {
        try (DatagramSocket ds = new DatagramSocket(0, java.net.InetAddress.getLoopbackAddress())) {
            ds.setSoTimeout(5000);
            new SyslogSink(SyslogSink.Transport.UDP, "127.0.0.1", ds.getLocalPort(), null)
                    .send(List.of(rec("id-1"), rec("id-2")));
            for (String id : List.of("id-1", "id-2")) {
                DatagramPacket p = new DatagramPacket(new byte[8192], 8192);
                ds.receive(p);
                String msg = new String(p.getData(), 0, p.getLength(), StandardCharsets.UTF_8);
                assertTrue(msg.startsWith("<110>1 "), msg);
                assertTrue(msg.contains("id=\"" + id + "\""), msg);
            }
        }
    }
}
