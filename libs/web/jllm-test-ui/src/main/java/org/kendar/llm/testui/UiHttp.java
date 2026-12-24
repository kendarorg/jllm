package org.kendar.llm.testui;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** The network of a browser for the UI: cookies, the {@code Origin} of the page, and event streams, to a running server. */
public final class UiHttp implements UiBackend {

    private final String origin;
    private final String base;
    private final HttpClient http = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();

    /** @param context the context path of the server: empty, or {@code /jllm} */
    public UiHttp(int port, String context) {
        origin = "http://localhost:" + port;
        base = context + "/";
    }

    @Override
    public String base() {
        return base;
    }

    @Override
    public byte[] file(String path) {
        try {
            HttpResponse<byte[]> r = http.send(HttpRequest.newBuilder(URI.create(origin + base + path.substring(1))).build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            return r.statusCode() == 200 ? r.body() : null;
        } catch (IOException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    @Override
    public String origin() {
        return origin;
    }

    @Override
    public void fetch(Request request, Answer answer) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(origin + request.path())).timeout(Duration.ofSeconds(60));
        request.headers().forEach(b::header);
        if (!request.method().equals("GET")) b.header("Origin", origin);
        b.method(request.method(), request.body() == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(request.body()));
        http.sendAsync(b.build(), HttpResponse.BodyHandlers.ofString()).whenComplete((r, e) -> answer.on(e != null
                ? new Response(0, "", "")
                : new Response(r.statusCode(), r.headers().firstValue("Content-Type").orElse(""), r.body())));
    }

    @Override
    public Runnable events(String path, Events events) {
        AtomicBoolean closed = new AtomicBoolean();
        AtomicReference<InputStream> body = new AtomicReference<>();
        Thread.ofVirtual().start(() -> {
            HttpRequest request = HttpRequest.newBuilder(URI.create(origin + path)).header("Accept", "text/event-stream").build();
            try (InputStream in = http.send(request, HttpResponse.BodyHandlers.ofInputStream()).body()) {
                body.set(in);
                if (closed.get()) return;
                events.open();
                read(new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8)), events);
            } catch (IOException e) {
                // closed by the page or by the server: told below
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (!closed.get()) events.lost();
        });
        return () -> {
            closed.set(true);
            try {
                if (body.get() != null) body.get().close();
            } catch (IOException e) {
                // already gone
            }
        };
    }

    private static void read(BufferedReader in, Events events) throws IOException {
        String type = "message";
        StringBuilder data = new StringBuilder();
        for (String line; (line = in.readLine()) != null; ) {
            if (line.isEmpty()) {
                if (!data.isEmpty()) events.event(type, data.substring(0, data.length() - 1));
                type = "message";
                data.setLength(0);
            } else if (line.startsWith("event:")) type = line.substring(6).strip();
            else if (line.startsWith("data:")) data.append(line.startsWith("data: ") ? line.substring(6) : line.substring(5)).append('\n');
        }
    }

    @Override
    public void close() {
        http.shutdownNow();
    }
}
