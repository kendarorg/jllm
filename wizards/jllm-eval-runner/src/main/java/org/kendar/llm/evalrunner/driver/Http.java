package org.kendar.llm.evalrunner.driver;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

/** GET of a JSON document, for the endpoint checks of the drivers. */
final class Http {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient CLIENT = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NORMAL).build();

    record Answer(int status, JsonNode json) {
    }

    private Http() {
    }

    /** The answer; status 0 when nothing answered (the message says why). */
    static Answer get(String url, Map<String, String> headers, int timeoutSeconds) throws InterruptedException {
        try {
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(timeoutSeconds)).GET();
            headers.forEach(request::header);
            HttpResponse<String> response = CLIENT.send(request.build(), HttpResponse.BodyHandlers.ofString());
            JsonNode json;
            try {
                json = MAPPER.readTree(response.body());
            } catch (IOException e) {
                json = MAPPER.createObjectNode();
            }
            return new Answer(response.statusCode(), json == null ? MAPPER.createObjectNode() : json);
        } catch (IOException | IllegalArgumentException e) {
            return new Answer(0, MAPPER.createObjectNode().put("message", String.valueOf(e.getMessage() == null ? e : e.getMessage())));
        }
    }
}
