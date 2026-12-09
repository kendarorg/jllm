package org.kendar.llm.fakeopenai;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * TEST ONLY: a deterministic, OpenAI-compatible fake model server (JDK only). It is NOT a real model: it echoes the last
 * user message, so it verifies HTTP integrations (LiteLLM, budgets, rate limits), never answer quality.
 * <p>Endpoints: {@code POST /v1/chat/completions} (also {@code stream=true} as SSE, with a usage chunk when
 * {@code stream_options.include_usage}), {@code GET /v1/models}, {@code GET /health}.
 * <p>Reply: {@code FAKE-REPLY: <last user text>}. Usage tokens are estimated as ceil(chars/4) so budgets and TPM can
 * be exercised. A {@code [pad:N]} marker in the last user message appends N extra words (N tokens-ish); the {@code
 * [fail:STATUS]} marker answers with that HTTP status and an OpenAI error body.
 */
public final class FakeOpenAiServer {
    private static final Pattern PAD = Pattern.compile("\\[pad:(\\d{1,6})]");
    private static final Pattern FAIL = Pattern.compile("\\[fail:(\\d{3})]");
    private static final Pattern STREAM = Pattern.compile("\"stream\"\\s*:\\s*true");
    private static final Pattern INCLUDE_USAGE = Pattern.compile("\"include_usage\"\\s*:\\s*true");

    private final HttpServer server;
    private final long chunkDelayMs;
    private final List<String> models;

    public FakeOpenAiServer(int port, long chunkDelayMs, List<String> models) throws IOException {
        this.chunkDelayMs = chunkDelayMs;
        this.models = models;
        server = HttpServer.create(new InetSocketAddress(port), 256);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/health", ex -> send(ex, 200, "application/json", "{\"status\":\"ok\"}"));
        server.createContext("/v1/models", this::models);
        server.createContext("/v1/chat/completions", this::chat);
    }

    public FakeOpenAiServer start() { server.start(); return this; }
    public void stop() { server.stop(0); }
    public int port() { return server.getAddress().getPort(); }

    public static void main(String[] args) throws Exception {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : Integer.parseInt(env("FAKE_PORT", "9000"));
        long delay = Long.parseLong(env("FAKE_CHUNK_DELAY_MS", "0"));
        List<String> models = List.of(env("FAKE_MODELS", "fake-gpt").split(","));
        FakeOpenAiServer s = new FakeOpenAiServer(port, delay, models).start();
        System.out.println("fake-openai listening on " + s.port() + " models=" + models);
    }

    private static String env(String k, String d) { String v = System.getenv(k); return v == null || v.isBlank() ? d : v; }

    private void models(HttpExchange ex) throws IOException {
        if (!"GET".equals(ex.getRequestMethod())) { send(ex, 405, "application/json", error("method not allowed", "invalid_request_error")); return; }
        StringBuilder sb = new StringBuilder("{\"object\":\"list\",\"data\":[");
        for (int i = 0; i < models.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append("{\"id\":\"").append(esc(models.get(i))).append("\",\"object\":\"model\",\"created\":0,\"owned_by\":\"fake\"}");
        }
        send(ex, 200, "application/json", sb.append("]}").toString());
    }

    private void chat(HttpExchange ex) throws IOException {
        if (!"POST".equals(ex.getRequestMethod())) { send(ex, 405, "application/json", error("method not allowed", "invalid_request_error")); return; }
        String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        List<int[]> mv = values(body, "model", 0, body.length());
        String model = mv.isEmpty() ? models.get(0) : unesc(body.substring(mv.get(0)[0], mv.get(0)[1]));
        String last = lastUserText(body);
        Matcher f = FAIL.matcher(last);
        if (f.find()) {
            int st = Integer.parseInt(f.group(1));
            send(ex, st, "application/json", error("fake failure " + st, "fake_error"));
            return;
        }
        String reply = reply(last);
        int prompt = tokens(promptChars(body));
        int completion = tokens(reply.length());
        String id = "chatcmpl-fake-" + Integer.toHexString(body.hashCode());
        if (!STREAM.matcher(body).find()) {
            String json = "{\"id\":\"" + id + "\",\"object\":\"chat.completion\",\"created\":0,\"model\":\"" + esc(model) + "\","
                    + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"" + esc(reply) + "\"},\"finish_reason\":\"stop\"}],"
                    + usage(prompt, completion) + "}";
            send(ex, 200, "application/json", json);
            return;
        }
        ex.getResponseHeaders().set("Content-Type", "text/event-stream");
        ex.getResponseHeaders().set("Cache-Control", "no-cache");
        ex.sendResponseHeaders(200, 0);
        try (OutputStream out = ex.getResponseBody()) {
            event(out, chunk(id, model, "{\"role\":\"assistant\",\"content\":\"\"}", "null", null));
            for (String w : words(reply)) {
                event(out, chunk(id, model, "{\"content\":\"" + esc(w) + "\"}", "null", null));
                if (chunkDelayMs > 0) sleep(chunkDelayMs);
            }
            event(out, chunk(id, model, "{}", "\"stop\"", null));
            if (INCLUDE_USAGE.matcher(body).find()) event(out, chunk(id, model, null, null, usage(prompt, completion)));
            out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
            out.flush();
        }
    }

    /** The deterministic reply for a user text. */
    static String reply(String lastUser) {
        String base = lastUser.replaceAll("\\[(pad|fail):\\d+]", "").strip();
        if (base.length() > 200) base = base.substring(0, 200);
        StringBuilder sb = new StringBuilder("FAKE-REPLY: ").append(base);
        Matcher p = PAD.matcher(lastUser);
        if (p.find()) {
            int n = Integer.parseInt(p.group(1));
            for (int i = 0; i < n; i++) sb.append(" word").append(i % 10);
        }
        return sb.toString();
    }

    static int tokens(int chars) { return Math.max(1, (chars + 3) / 4); }

    private static List<String> words(String s) {
        List<String> out = new ArrayList<>();
        int i = 0;
        while (i < s.length()) {
            int j = s.indexOf(' ', i);
            if (j < 0) { out.add(s.substring(i)); break; }
            out.add(s.substring(i, j + 1));
            i = j + 1;
        }
        return out;
    }

    private static String usage(int prompt, int completion) {
        return "\"usage\":{\"prompt_tokens\":" + prompt + ",\"completion_tokens\":" + completion + ",\"total_tokens\":" + (prompt + completion) + "}";
    }

    private static String chunk(String id, String model, String delta, String finish, String usage) {
        String choices = delta == null ? "[]" : "[{\"index\":0,\"delta\":" + delta + ",\"finish_reason\":" + finish + "}]";
        return "{\"id\":\"" + id + "\",\"object\":\"chat.completion.chunk\",\"created\":0,\"model\":\"" + esc(model) + "\",\"choices\":" + choices
                + (usage != null ? "," + usage : "") + "}";
    }

    private static void event(OutputStream out, String json) throws IOException {
        out.write(("data: " + json + "\n\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    /** Chars of every "content" string value of the request (a cheap prompt size estimate). */
    private static int promptChars(String body) {
        int n = 0;
        for (int[] v : values(body, "content", 0, body.length())) n += unesc(body.substring(v[0], v[1])).length();
        return n;
    }

    /**
     * Start/end offsets (raw, still escaped) of every JSON string value of {@code "key": "..."} in [from,to). A scanner,
     * not a regex: a regex over a long string overflows the stack.
     */
    static List<int[]> values(String body, String key, int from, int to) {
        List<int[]> out = new ArrayList<>();
        String needle = "\"" + key + "\"";
        int i = from;
        while ((i = body.indexOf(needle, i)) >= 0 && i < to) {
            int j = i + needle.length();
            while (j < to && Character.isWhitespace(body.charAt(j))) j++;
            if (j < to && body.charAt(j) == ':') {
                j++;
                while (j < to && Character.isWhitespace(body.charAt(j))) j++;
                if (j < to && body.charAt(j) == '"') {
                    int k = j + 1;
                    while (k < to && body.charAt(k) != '"') k += body.charAt(k) == '\\' ? 2 : 1;
                    out.add(new int[]{j + 1, Math.min(k, to)});
                    i = k;
                    continue;
                }
            }
            i = j;
        }
        return out;
    }

    /** The last user message text (a string content or the text parts of a content array); role is expected before content. */
    static String lastUserText(String body) {
        int idx = -1;
        for (int[] v : values(body, "role", 0, body.length())) if (body.startsWith("user", v[0]) && v[1] - v[0] == 4) idx = v[0];
        if (idx < 0) return "";
        int next = body.indexOf("\"role\"", idx);
        int end = next < 0 ? body.length() : next;
        StringBuilder sb = new StringBuilder();
        for (String key : new String[]{"content", "text"}) {
            for (int[] v : values(body, key, idx, end)) {
                if (sb.length() > 0) sb.append(' ');
                sb.append(unesc(body.substring(v[0], v[1])));
            }
            if (sb.length() > 0) break;   // "content" string wins; else the "text" parts of a content array
        }
        return sb.toString();
    }

    private static String error(String msg, String type) {
        return "{\"error\":{\"message\":\"" + esc(msg) + "\",\"type\":\"" + type + "\",\"param\":null,\"code\":null}}";
    }

    private static void send(HttpExchange ex, int status, String type, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", type);
        ex.sendResponseHeaders(status, b.length);
        try (OutputStream o = ex.getResponseBody()) { o.write(b); }
    }

    private static void sleep(long ms) { try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } }

    static String esc(String s) {
        StringBuilder sb = new StringBuilder();
        for (char c : s.toCharArray()) {
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> { if (c < 0x20) sb.append(String.format("\\u%04x", (int) c)); else sb.append(c); }
            }
        }
        return sb.toString();
    }

    static String unesc(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '\\' || i + 1 >= s.length()) { sb.append(c); continue; }
            char n = s.charAt(++i);
            switch (n) {
                case 'n' -> sb.append('\n');
                case 'r' -> sb.append('\r');
                case 't' -> sb.append('\t');
                case 'u' -> { if (i + 4 < s.length()) { sb.append((char) Integer.parseInt(s.substring(i + 1, i + 5), 16)); i += 4; } }
                default -> sb.append(n);
            }
        }
        return sb.toString();
    }
}
