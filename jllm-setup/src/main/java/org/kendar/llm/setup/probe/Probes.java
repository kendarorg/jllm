package org.kendar.llm.setup.probe;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.parser.OpenAPIV3Parser;
import io.swagger.v3.parser.core.models.AuthorizationValue;
import io.swagger.v3.parser.core.models.ParseOptions;
import io.swagger.v3.parser.core.models.SwaggerParseResult;
import org.kendar.llm.harness.llm.ProviderSettings;
import org.kendar.llm.harness.integration.McpHttpClient;
import org.kendar.llm.harness.integration.McpStdioClient;
import org.kendar.llm.harness.settings.McpServerSettings;
import org.kendar.llm.harness.settings.RestApiSettings;
import org.kendar.llm.setup.group.ProviderGroup;
import org.kendar.llm.web.commons.admin.ImageSettings;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The reachability checks the wizard runs before it adds an entry: a model provider answers its model list, an MCP
 * server completes {@code initialize}, an OpenAPI document is fetched and parses. Each check uses the same
 * environment references as jllm will, and never shows a secret.
 */
public final class Probes {

    public record Probe(boolean ok, String message, Integer status) {
    }

    private static final Pattern ENV_REF = Pattern.compile("\\$\\{([A-Za-z_][A-Za-z0-9_]*)}");
    private static final Duration HTTP_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration STDIO_TIMEOUT = Duration.ofSeconds(20);
    private static final Duration DOCKER_TIMEOUT = Duration.ofSeconds(30);
    private static final String ANTHROPIC_VERSION = "2023-06-01";
    private static final ObjectMapper MAPPER = new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private final HttpClient http;
    private final Function<String, String> env;
    private final DockerCli docker;

    public Probes(HttpClient http, Function<String, String> env) {
        this(http, env, systemDocker());
    }

    Probes(HttpClient http, Function<String, String> env, DockerCli docker) {
        this.http = http;
        this.env = env;
        this.docker = docker;
    }

    public static Probes system() {
        return new Probes(HttpClient.newBuilder().connectTimeout(HTTP_TIMEOUT).build(), System::getenv, systemDocker());
    }

    /** Runs a docker command and returns its exit code; -1 when it did not finish in time. */
    interface DockerCli {
        int run(List<String> argv) throws IOException, InterruptedException;
    }

    static DockerCli systemDocker() {
        return argv -> {
            Process process = new ProcessBuilder(argv)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            if (!process.waitFor(DOCKER_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                return -1;
            }
            return process.exitValue();
        };
    }

    /**
     * Docker check for one catalog entry: the daemon answers, and the image reference can be read from its registry.
     * A failure is a warning for the wizard, which still adds the entry.
     */
    public Probe dockerImage(ImageSettings.Entry entry) {
        try {
            int info = docker.run(List.of("docker", "info", "--format", "{{.ServerVersion}}"));
            if (info == -1) {
                return fail("Docker did not answer in time: check that the daemon is running");
            }
            if (info != 0) {
                return fail("Docker is not reachable from this machine: start the daemon or check DOCKER_HOST");
            }
            int manifest = docker.run(List.of("docker", "manifest", "inspect", entry.reference()));
            if (manifest == 0) {
                return new Probe(true, "Docker can read " + entry.reference(), null);
            }
            return fail("Docker cannot read " + entry.reference() + ": check the name, the digest and the registry login");
        } catch (IOException e) {
            return fail("The docker command was not found on this machine");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return fail("The Docker check was interrupted");
        }
    }

    public Probe provider(JsonNode provider) {
        try {
            ProviderSettings settings = MAPPER.treeToValue(provider, ProviderSettings.class);
            String type = settings.effectiveType();
            if (!ProviderGroup.TYPES.contains(type)) {
                return fail("There is no connection test for the type '" + type + "' yet");
            }
            String key = settings.apiKey() == null ? null : expand(settings.apiKey());
            boolean keyNeeded = settings.requireApiKey() == null ? !"ollama".equals(type) : settings.requireApiKey();
            if (keyNeeded && (key == null || key.isBlank())) {
                return fail("No API key: the value of apiKey is not set");
            }
            String base = settings.toLlmSettings().baseUrl();
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(modelsUrl(type, base))).timeout(HTTP_TIMEOUT).GET();
            expandAll(settings.headers()).forEach(request::header);
            if ("anthropic".equals(type)) {
                request.header("x-api-key", key).header("anthropic-version", ANTHROPIC_VERSION);
            } else if ("gemini".equals(type)) {
                request.header("x-goog-api-key", key);
            } else if (key != null && !key.isBlank()) {
                request.header("Authorization", "Bearer " + key);
            }
            return send(request.build(), "Cannot reach " + base);
        } catch (MissingEnv e) {
            return missingEnv(e);
        } catch (IOException | IllegalArgumentException e) {
            return fail("The provider is not valid: " + e.getMessage());
        }
    }

    public Probe mcp(JsonNode server) {
        try {
            McpServerSettings settings = MAPPER.treeToValue(server, McpServerSettings.class);
            if (settings.url() != null && !settings.url().isBlank()) {
                return mcpHttp(settings);
            }
            return mcpStdio(settings);
        } catch (MissingEnv e) {
            return missingEnv(e);
        } catch (IOException | RuntimeException e) {
            return fail("The MCP server is not valid: " + e.getMessage());
        }
    }

    public Probe openApi(JsonNode api) {
        try {
            RestApiSettings settings = MAPPER.treeToValue(api, RestApiSettings.class);
            ParseOptions options = new ParseOptions();
            options.setResolve(true);
            options.setResolveFully(true);
            List<AuthorizationValue> auth = expandAll(settings.headers()).entrySet().stream()
                    .map(e -> new AuthorizationValue(e.getKey(), e.getValue(), "header"))
                    .toList();
            String location;
            if (settings.openApiUrl() != null) {
                location = expand(settings.openApiUrl());
                Probe fetched = fetchOk(location, auth);
                if (!fetched.ok()) {
                    return fetched;
                }
            } else {
                location = Path.of(settings.openApiFile()).toAbsolutePath().normalize().toString();
                if (!Files.isRegularFile(Path.of(location))) {
                    return fail("OpenAPI file not found: " + location);
                }
            }
            SwaggerParseResult result = new OpenAPIV3Parser().readLocation(location, auth, options);
            OpenAPI spec = result.getOpenAPI();
            if (spec == null) {
                return fail("Not a valid OpenAPI document: " + String.join("; ", result.getMessages()));
            }
            int paths = spec.getPaths() == null ? 0 : spec.getPaths().size();
            return new Probe(true, "Valid OpenAPI document: " + paths + " paths", null);
        } catch (MissingEnv e) {
            return missingEnv(e);
        } catch (IllegalArgumentException | IOException e) {
            return fail("Cannot read the OpenAPI document: " + describe(e));
        }
    }

    private Probe mcpHttp(McpServerSettings settings) {
        McpHttpClient client = new McpHttpClient(http, MAPPER, expand(settings.url()), expandAll(settings.headers()));
        try {
            client.initialize();
            return new Probe(true, "The MCP server answered initialize", null);
        } catch (IOException e) {
            String message = describe(e);
            if (Boolean.TRUE.equals(settings.oauth()) && message.contains("HTTP 401")) {
                return new Probe(true, "OAuth server: sign in at the first run", 401);
            }
            return fail("The MCP server did not answer initialize: " + message);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return fail("Interrupted");
        }
    }

    private Probe mcpStdio(McpServerSettings settings) {
        List<String> args = settings.args().stream().map(this::expand).toList();
        McpStdioClient client = new McpStdioClient(MAPPER, settings.name(), expand(settings.command()), args,
                expandAll(settings.env()), null);
        ExecutorService pool = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "setup-mcp-probe");
            thread.setDaemon(true);
            return thread;
        });
        try {
            Future<Void> initialized = pool.submit(() -> {
                client.initialize();
                return null;
            });
            initialized.get(STDIO_TIMEOUT.toSeconds(), java.util.concurrent.TimeUnit.SECONDS);
            return new Probe(true, "The MCP server answered initialize", null);
        } catch (TimeoutException e) {
            return fail("The MCP server did not answer within " + STDIO_TIMEOUT.toSeconds() + " seconds");
        } catch (ExecutionException e) {
            return fail("The MCP server did not answer initialize: " + describe(e.getCause() == null ? e : e.getCause()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return fail("Interrupted");
        } finally {
            client.close();
            pool.shutdownNow();
        }
    }

    private Probe fetchOk(String location, List<AuthorizationValue> auth) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(location)).timeout(HTTP_TIMEOUT).GET();
        auth.forEach(value -> request.header(value.getKeyName(), value.getValue()));
        try {
            int status = http.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
            if (status / 100 != 2) {
                return new Probe(false, "The OpenAPI address answered HTTP " + status, status);
            }
            return new Probe(true, "Fetched", status);
        } catch (IOException e) {
            return fail("Cannot reach the OpenAPI address: " + describe(e));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return fail("Interrupted");
        }
    }

    private Probe send(HttpRequest request, String unreachable) {
        try {
            int status = http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
            if (status / 100 == 2) {
                return new Probe(true, "The provider answered", status);
            }
            if (status == 401 || status == 403) {
                return new Probe(false, "The provider refused the key (HTTP " + status + ")", status);
            }
            return new Probe(false, "The provider answered HTTP " + status, status);
        } catch (IOException e) {
            return fail(unreachable + ": " + describe(e));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return fail("Interrupted");
        }
    }

    static String modelsUrl(String type, String base) {
        String trimmed = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
        if ("anthropic".equals(type)) {
            return trimmed.endsWith("/v1") ? trimmed + "/models" : trimmed + "/v1/models";
        }
        return trimmed + "/models";
    }

    private Map<String, String> expandAll(Map<String, String> values) {
        if (values == null) {
            return Map.of();
        }
        return values.entrySet().stream().collect(Collectors.toMap(Map.Entry::getKey,
                e -> expand(e.getValue()), (a, b) -> a, LinkedHashMap::new));
    }

    private String expand(String text) {
        Matcher m = ENV_REF.matcher(text);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            String name = m.group(1);
            String value = env.apply(name);
            if (value == null || value.isBlank()) {
                throw new MissingEnv(name);
            }
            m.appendReplacement(out, Matcher.quoteReplacement(value));
        }
        m.appendTail(out);
        return out.toString();
    }

    private static Probe missingEnv(MissingEnv e) {
        return fail("Environment variable " + e.name + " is not set. Export it in the shell that runs the setup, "
                + "for example: export " + e.name + "=<value>, then test again");
    }

    private static String describe(Throwable error) {
        return error.getMessage() != null ? error.getMessage() : error.getClass().getSimpleName();
    }

    private static Probe fail(String message) {
        return new Probe(false, message, null);
    }

    private static final class MissingEnv extends RuntimeException {
        private final String name;

        MissingEnv(String name) {
            super("missing " + name, null, false, false);
            this.name = name;
        }
    }
}
