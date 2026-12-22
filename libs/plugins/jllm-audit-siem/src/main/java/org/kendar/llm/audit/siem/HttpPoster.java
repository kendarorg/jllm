package org.kendar.llm.audit.siem;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

/** POSTs a body and fails on anything but 2xx. The response body is never put in the exception (it may echo secrets). */
final class HttpPoster {
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final URI uri;
    private final Map<String, String> headers;

    HttpPoster(URI uri, Map<String, String> headers) {
        String s = uri.getScheme();
        if (!"http".equalsIgnoreCase(s) && !"https".equalsIgnoreCase(s))
            throw new IllegalArgumentException("url must be http or https");
        this.uri = uri;
        this.headers = Map.copyOf(headers);
    }

    void post(String body) throws IOException {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(30))
                .POST(HttpRequest.BodyPublishers.ofString(body));
        headers.forEach(b::header);
        try {
            HttpResponse<Void> r = client.send(b.build(), HttpResponse.BodyHandlers.discarding());
            if (r.statusCode() / 100 != 2) throw new IOException("SIEM answered HTTP " + r.statusCode());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted", e);
        }
    }
}
