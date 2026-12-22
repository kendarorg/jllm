package org.kendar.llm.setup.probe;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.parser.OpenAPIV3Parser;
import io.swagger.v3.parser.core.models.AuthorizationValue;
import io.swagger.v3.parser.core.models.ParseOptions;
import io.swagger.v3.parser.core.models.SwaggerParseResult;
import org.kendar.llm.harness.llm.ProviderNames;
import org.kendar.llm.harness.llm.ProviderSettings;
import org.kendar.llm.harness.integration.McpHttpClient;
import org.kendar.llm.harness.integration.McpStdioClient;
import org.kendar.llm.harness.integration.RestApiToolProvider;
import org.kendar.llm.harness.integration.ToolNames;
import org.kendar.llm.harness.util.ToolFilter;
import org.kendar.llm.harness.settings.McpServerSettings;
import org.kendar.llm.harness.settings.RestApiSettings;
import org.kendar.llm.setup.group.ProviderGroup;
import org.kendar.llm.web.commons.admin.ImageSettings;

import java.io.IOException;
import java.net.URI;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Predicate;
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

    /**
     * @param testKey a key typed in the wizard just for this test, used instead of the environment reference and
     *                never stored; null or blank to use the configured reference
     */
    public Probe provider(JsonNode provider, String testKey) {
        try {
            ProviderSettings settings = MAPPER.treeToValue(provider, ProviderSettings.class);
            String type = settings.effectiveType();
            if (!ProviderGroup.TYPES.contains(type)) {
                return fail("There is no connection test for the type '" + type + "' yet");
            }
            if (ProviderNames.FAKE.equals(type)) {
                return new Probe(true, "offline fake provider, no connection needed", null);
            }
            boolean typedKey = testKey != null && !testKey.isBlank();
            String key = typedKey ? testKey.trim() : settings.apiKey() == null ? null : expand(settings.apiKey());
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
            // the headers go only to the host of the document (or, for a file, of the API): a $ref elsewhere never gets them
            String origin = settings.openApiUrl() != null ? settings.openApiUrl() : settings.baseUrl();
            Predicate<URL> sameOrigin = sameOrigin(origin == null ? null : expand(origin));
            List<AuthorizationValue> auth = expandAll(settings.headers()).entrySet().stream()
                    .map(e -> new AuthorizationValue(e.getKey(), e.getValue(), "header", sameOrigin))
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

    /**
     * One tool of a source. {@code path} places it in a tree ('/'-separated: the remote tool name for an MCP server,
     * the path template and the method for a REST API); {@code tool} is the name jllm gives it.
     */
    public record ToolEntry(String path, String tool, String description) {
    }

    /** The tools of a source, read now; {@code ok} false with the reason when it cannot be read. */
    public record ToolListing(boolean ok, String message, List<ToolEntry> tools) {
    }

    /** Connects to the MCP server and lists the tools its allowList/denyList let through. */
    public ToolListing mcpTools(JsonNode server) {
        McpServerSettings settings;
        try {
            settings = MAPPER.treeToValue(server, McpServerSettings.class);
        } catch (IOException | IllegalArgumentException e) {
            return unlisted("The MCP server is not valid: " + describe(e));
        }
        try {
            List<JsonNode> listed = settings.url() != null && !settings.url().isBlank()
                    ? new McpHttpClient(http, MAPPER, expand(settings.url()), expandAll(settings.headers())).listTools()
                    : listStdio(settings);
            List<ToolEntry> out = new ArrayList<>();
            for (JsonNode t : listed) {
                String remote = t.path("name").asText("");
                if (remote.isBlank() || !ToolFilter.visible(settings.allowList(), settings.denyList(), remote)) {
                    continue;
                }
                out.add(new ToolEntry(remote, ToolNames.of("mcp__" + settings.name() + "__" + remote),
                        firstLine(t.path("description").asText(""))));
            }
            return new ToolListing(true, out.size() + " tools", out);
        } catch (MissingEnv e) {
            return unlisted(missingEnv(e).message());
        } catch (TimeoutException e) {
            return unlisted("The MCP server did not answer within " + STDIO_TIMEOUT.toSeconds() + " seconds");
        } catch (ExecutionException e) {
            return unlisted("The MCP server did not list its tools: " + describe(e.getCause() == null ? e : e.getCause()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return unlisted("Interrupted");
        } catch (IOException | RuntimeException e) {
            String message = describe(e);
            if (Boolean.TRUE.equals(settings.oauth()) && message.contains("HTTP 401")) {
                return unlisted("OAuth server: its tools are known after the sign-in at the first run");
            }
            return unlisted("The MCP server did not list its tools: " + message);
        }
    }

    /** Reads the OpenAPI document and lists the operations its allowedPaths/denyPaths let through. */
    public ToolListing apiTools(JsonNode api) {
        try {
            RestApiSettings s = MAPPER.treeToValue(api, RestApiSettings.class);
            RestApiSettings expanded = new RestApiSettings(s.name(), s.baseUrl(),
                    s.openApiUrl() == null ? null : expand(s.openApiUrl()), s.openApiFile(), expandAll(s.headers()),
                    s.group(), s.allowedPaths(), s.enabled(), s.denyPaths(), s.oauth());
            List<ToolEntry> out = new ArrayList<>();
            for (RestApiToolProvider.ApiOperation op : RestApiToolProvider.operations(expanded, Map.of())) {
                String path = op.path().replaceAll("(^/+)|(/+$)", "");
                out.add(new ToolEntry((path.isEmpty() ? "" : path + "/") + op.method(), op.tool(),
                        op.summary() == null ? "" : firstLine(op.summary())));
            }
            return new ToolListing(true, out.size() + " operations", out);
        } catch (MissingEnv e) {
            return unlisted(missingEnv(e).message());
        } catch (IOException | RuntimeException e) {
            return unlisted("Cannot read the OpenAPI document: " + describe(e));
        }
    }

    private List<JsonNode> listStdio(McpServerSettings settings)
            throws InterruptedException, ExecutionException, TimeoutException {
        List<String> args = settings.args().stream().map(this::expand).toList();
        McpStdioClient client = new McpStdioClient(MAPPER, settings.name(), expand(settings.command()), args,
                expandAll(settings.env()), null);
        ExecutorService pool = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "setup-mcp-tools");
            thread.setDaemon(true);
            return thread;
        });
        try {
            return pool.submit(client::listTools).get(STDIO_TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        } finally {
            client.close();
            pool.shutdownNow();
        }
    }

    private static String firstLine(String text) {
        String d = text.strip();
        int nl = d.indexOf('\n');
        return nl > 0 ? d.substring(0, nl) : d;
    }

    private static ToolListing unlisted(String message) {
        return new ToolListing(false, message, List.of());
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

    /** Whether a URL has the scheme, host and port of {@code address}; nothing matches when it is null or not a URL. */
    static Predicate<URL> sameOrigin(String address) {
        URI origin;
        try {
            origin = address == null ? null : URI.create(address);
        } catch (IllegalArgumentException e) {
            origin = null;
        }
        if (origin == null || origin.getScheme() == null || origin.getHost() == null) {
            return url -> false;
        }
        String scheme = origin.getScheme().toLowerCase(Locale.ROOT);
        String host = origin.getHost().toLowerCase(Locale.ROOT);
        int port = port(scheme, origin.getPort());
        return url -> url != null && scheme.equalsIgnoreCase(url.getProtocol()) && url.getHost() != null
                && host.equals(url.getHost().toLowerCase(Locale.ROOT))
                && port == port(url.getProtocol().toLowerCase(Locale.ROOT), url.getPort());
    }

    private static int port(String scheme, int port) {
        if (port != -1) {
            return port;
        }
        return "https".equals(scheme) ? 443 : "http".equals(scheme) ? 80 : -1;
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
