package org.kendar.llm.harness.llm;

import org.kendar.llm.harness.error.HarnessException;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.Optional;

/**
 * The management API of a LiteLLM proxy, called with the master key: virtual keys ({@code /key/generate},
 * {@code /key/update}, {@code /key/delete}, {@code /key/list} to find an alias) and the spend of a user ({@code /user/info}). The master key and the
 * virtual keys never appear in a log line, a message or {@link #toString()}.
 */
public final class LiteLlmAdminClient {

    /** Default timeout of a call: the proxy answers fast or not at all, and the callers are mostly background. */
    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(5);

    private final String baseUrl;
    private final String masterKey;
    private final ObjectMapper mapper;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final Duration timeout;

    /**
     * @param baseUrl   the proxy root ({@code http://host:4000}), not its {@code /v1}
     * @param masterKey the proxy master key
     */
    public LiteLlmAdminClient(String baseUrl, String masterKey, ObjectMapper mapper) {
        this(baseUrl, masterKey, mapper, DEFAULT_TIMEOUT);
    }

    public LiteLlmAdminClient(String baseUrl, String masterKey, ObjectMapper mapper, Duration timeout) {
        if (baseUrl == null || baseUrl.isBlank()) throw new IllegalArgumentException("LiteLLM url is not configured");
        if (masterKey == null || masterKey.isBlank()) {
            throw new IllegalArgumentException("LiteLLM master key is not configured");
        }
        this.baseUrl = baseUrl.replaceAll("/+$", "");
        this.masterKey = masterKey;
        this.mapper = mapper;
        this.timeout = timeout;
    }

    @Override
    public String toString() {
        return "LiteLlmAdminClient[" + baseUrl + "]";
    }

    /** A failed management call; the message never holds a key. */
    public static final class AdminException extends HarnessException {
        private final int status;

        AdminException(String message, int status) {
            super(message);
            this.status = status;
        }

        AdminException(String message, Throwable cause) {
            super(message, cause);
            this.status = 0;
        }

        /** The HTTP status; 0 for a network failure. */
        public int status() {
            return status;
        }
    }

    /** Spend of a user, from {@code /user/info}. Null fields are unknown or unlimited. */
    public record SpendInfo(double spend, Double maxBudget, Instant resetsAt) {
    }

    /**
     * Creates the virtual key of a user and returns it. {@code key_alias} and {@code user_id} are the JLLM user id.
     * Idempotent: when the alias exists (or the key was lost) the old key is deleted by alias and a new one made.
     *
     * @param metadata stored with the key (no secrets)
     */
    public String generateKey(String userId, LiteLlmLimits limits, Map<String, String> metadata) {
        ObjectNode body = mapper.createObjectNode();
        body.put("key_alias", userId);
        body.put("user_id", userId);
        limits.writeTo(body, false);
        ObjectNode meta = body.putObject("metadata");
        metadata.forEach(meta::put);
        HttpResult r = post("/key/generate", body, null);
        if (r.status == 400 || r.status == 409) { // possibly an alias already taken: ask the proxy, do not read the error text
            if (!aliasExists(userId)) throw failure("key generate", r, null);
            deleteByAlias(userId);
            r = post("/key/generate", body, null);
        }
        if (r.status / 100 != 2) throw failure("key generate", r, null);
        String key = read(r.body).path("key").asText("");
        if (key.isBlank()) throw new AdminException("LiteLLM key generate returned no key", r.status);
        return key;
    }

    /** Sets the limits of an existing key; a limit that is not set is removed. */
    public void updateKey(String key, LiteLlmLimits limits) {
        ObjectNode body = mapper.createObjectNode();
        body.put("key", key);
        limits.writeTo(body, true);
        HttpResult r = post("/key/update", body, key);
        if (r.status / 100 != 2) throw failure("key update", r, key);
    }

    /** Deletes the keys of the alias; an alias with no key is fine. */
    public void deleteByAlias(String alias) {
        ObjectNode body = mapper.createObjectNode();
        body.putArray("key_aliases").add(alias);
        HttpResult r = post("/key/delete", body, null);
        if (r.status / 100 == 2 || r.status == 404 || (r.status == 400 && notFound(r.body))) return;
        throw failure("key delete", r, null);
    }

    /** The spend and budget of a user's key; empty when the proxy does not know the user. */
    public Optional<SpendInfo> userInfo(String userId) {
        HttpResult r = get("/user/info?user_id=" + URLEncoder.encode(userId, StandardCharsets.UTF_8));
        if (r.status == 404 || (r.status == 400 && notFound(r.body))) return Optional.empty();
        if (r.status / 100 != 2) throw failure("user info", r, null);
        JsonNode root = read(r.body);
        JsonNode info = root.path("user_info");
        JsonNode key = null;
        for (JsonNode k : root.path("keys")) {
            if (userId.equals(k.path("key_alias").asText(null))) key = k;
        }
        if (key == null && root.path("keys").size() == 1) key = root.path("keys").get(0);
        JsonNode budgetSource = key != null && key.hasNonNull("max_budget") ? key : info;
        double spend = key != null && key.has("spend") ? key.path("spend").asDouble(0) : info.path("spend").asDouble(0);
        Double max = budgetSource.hasNonNull("max_budget") ? budgetSource.path("max_budget").asDouble() : null;
        Instant resets = null;
        String at = budgetSource.path("budget_reset_at").asText(null);
        if (at == null && key != null) at = key.path("budget_reset_at").asText(null);
        if (at != null && !at.isBlank()) {
            try {
                resets = OffsetDateTime.parse(at).toInstant();
            } catch (java.time.format.DateTimeParseException e) {
                try {
                    resets = Instant.parse(at);
                } catch (java.time.format.DateTimeParseException ignored) {
                    resets = null;
                }
            }
        }
        return Optional.of(new SpendInfo(spend, max, resets));
    }

    // ---------------------------------------------------------------- transport

    private record HttpResult(int status, String body) {
    }

    private HttpResult post(String path, ObjectNode body, String extraSecret) {
        try {
            HttpRequest rq = base(path).header("content-type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body))).build();
            return send(rq, path, extraSecret);
        } catch (IOException e) {
            throw new AdminException("LiteLLM " + path + " failed: cannot serialize the request", e);
        }
    }

    private HttpResult get(String path) {
        return send(base(path).GET().build(), path, null);
    }

    private HttpRequest.Builder base(String path) {
        return HttpRequest.newBuilder(URI.create(baseUrl + path)).timeout(timeout)
                .header("authorization", "Bearer " + masterKey);
    }

    private HttpResult send(HttpRequest rq, String path, String extraSecret) {
        try {
            HttpResponse<String> resp = http.send(rq, HttpResponse.BodyHandlers.ofString());
            return new HttpResult(resp.statusCode(), resp.body() == null ? "" : resp.body());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AdminException("LiteLLM " + path + " interrupted", e);
        } catch (IOException e) {
            throw new AdminException("LiteLLM " + path + " failed: " + redact(e.getMessage(), extraSecret), e);
        }
    }

    private AdminException failure(String what, HttpResult r, String extraSecret) {
        String text = redact(r.body, extraSecret);
        if (text.length() > 500) text = text.substring(0, 500) + "...";
        return new AdminException("LiteLLM " + what + " failed: HTTP " + r.status + ": " + text, r.status);
    }

    /** Removes the master key and the given key from a text. */
    private String redact(String s, String extraSecret) {
        if (s == null) return "";
        String out = s.replace(masterKey, "<redacted>");
        if (extraSecret != null && !extraSecret.isBlank()) out = out.replace(extraSecret, "<redacted>");
        return out;
    }

    private JsonNode read(String body) {
        try {
            return mapper.readTree(body);
        } catch (IOException e) {
            throw new AdminException("LiteLLM returned a non-JSON response", 0);
        }
    }

    /**
     * Whether a key with exactly this alias exists, by lookup: {@code GET /key/list?key_alias=<alias>&return_full_object=true}.
     * Chosen because LiteLLM documents it with a {@code key_alias} filter (the pinned main-v1.80.0-stable line) and it answers
     * {@code {"keys":[...]}} whatever the key count; {@code return_full_object=true} gives key objects, so the alias is
     * compared for equality here (the filter alone is not trusted to be exact). The error text of a failed generate is
     * never parsed: it differs by version and language of the proxy. Not verified against a live proxy in this repository
     * (the tests use a fake).
     */
    private boolean aliasExists(String alias) {
        HttpResult r = get("/key/list?return_full_object=true&key_alias=" + URLEncoder.encode(alias, StandardCharsets.UTF_8));
        if (r.status / 100 != 2) throw failure("key list", r, null);
        for (JsonNode k : read(r.body).path("keys")) {
            if (alias.equals(k.path("key_alias").asText(null))) return true;
        }
        return false;
    }

    private static boolean notFound(String body) {
        String b = body == null ? "" : body.toLowerCase(java.util.Locale.ROOT);
        return b.contains("not found") || b.contains("no keys") || b.contains("does not exist");
    }
}
