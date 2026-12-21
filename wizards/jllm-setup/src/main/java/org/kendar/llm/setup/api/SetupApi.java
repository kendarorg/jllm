package org.kendar.llm.setup.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.setup.SetupException;
import org.kendar.llm.setup.BrowserLauncher;
import org.kendar.llm.setup.apply.Applier;
import org.kendar.llm.setup.apply.DockerBundle;
import org.kendar.llm.setup.apply.Export;
import org.kendar.llm.setup.apply.Review;
import org.kendar.llm.setup.apply.RunCommand;
import org.kendar.llm.setup.draft.DraftService;
import org.kendar.llm.setup.draft.DraftSummary;
import org.kendar.llm.setup.draft.Presets;
import org.kendar.llm.setup.draft.StartSources;
import org.kendar.llm.setup.draft.StartRequest;
import org.kendar.llm.setup.group.CatalogGroup;
import org.kendar.llm.setup.group.IntegrationGroup;
import org.kendar.llm.setup.group.PluginGroup;
import org.kendar.llm.setup.group.RoleGroup;
import org.kendar.llm.setup.group.ToolCatalog;
import org.kendar.llm.setup.group.UserGroup;
import org.kendar.llm.setup.group.ProviderGroup;
import org.kendar.llm.setup.group.StartGroup;
import org.kendar.llm.setup.probe.Probes;

import java.util.List;

import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.function.Predicate;
import java.util.Optional;

public final class SetupApi {

    public record Response(int status, String body) {
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<LinkedHashMap<String, JsonNode>> SECTIONS = new TypeReference<>() {
    };
    private static final String HEALTH_BODY = "{\"status\":\"ok\"}";

    private final DraftService drafts;
    private final Probes probes;
    private final FolderBrowser browser;
    private final Predicate<Path> reveal;
    private final StartGroup start = new StartGroup();
    private final ProviderGroup providers = new ProviderGroup();
    private final PluginGroup plugins = new PluginGroup();
    private final IntegrationGroup integrations = new IntegrationGroup();
    private final CatalogGroup catalog = new CatalogGroup();
    private final RoleGroup roles = new RoleGroup(new ToolCatalog());
    private final UserGroup users = new UserGroup();

    public SetupApi(DraftService drafts) {
        this(drafts, Probes.system(), BrowserLauncher::reveal);
    }

    /** @param reveal shows a written file in the file manager; false when it could not */
    public SetupApi(DraftService drafts, Probes probes, Predicate<Path> reveal) {
        this.drafts = drafts;
        this.probes = probes;
        this.reveal = reveal;
        this.browser = new FolderBrowser(drafts.workdir());
    }

    public Response handle(String method, String path, String body) {
        try {
            return route(method + " " + path, body);
        } catch (SetupException e) {
            return error(e.status(), e.code(), e.getMessage());
        } catch (UncheckedIOException e) {
            return error(500, "io_error", e.getMessage());
        } catch (IllegalArgumentException e) {
            // an invalid path or value that a check below the group code refused (Path.of, a jllm parser)
            return error(400, "bad_request", e.getMessage());
        } catch (RuntimeException e) {
            // every request gets an answer: without one the page waits on a closed connection
            return error(500, "internal_error", e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    private Response route(String endpoint, String body) {
        return switch (endpoint) {
            case "GET /api/health" -> new Response(200, HEALTH_BODY);
            case "GET /api/start" -> ok(startOptions());
            case "POST /api/start" -> {
                drafts.start(parse(body, StartRequest.class));
                yield ok(summary(drafts.summary()));
            }
            case "GET /api/draft" -> ok(summary(drafts.summary()));
            case "PUT /api/draft" -> {
                saveDraft(body);
                yield ok(summary(drafts.summary()));
            }
            case "GET /api/groups/start" -> ok(start.get(drafts));
            case "PUT /api/groups/start" -> {
                start.put(drafts, parse(body, JsonNode.class));
                yield ok(start.get(drafts));
            }
            case "GET /api/groups/providers" -> ok(providers.get(drafts));
            case "PUT /api/groups/providers" -> {
                providers.put(drafts, parse(body, JsonNode.class));
                yield ok(providers.get(drafts));
            }
            case "GET /api/groups/plugins" -> ok(plugins.get(drafts));
            case "PUT /api/groups/plugins" -> {
                plugins.put(drafts, parse(body, JsonNode.class));
                yield ok(plugins.get(drafts));
            }
            case "GET /api/groups/integrations" -> ok(integrations.get(drafts));
            case "PUT /api/groups/integrations" -> {
                integrations.put(drafts, parse(body, JsonNode.class));
                yield ok(integrations.get(drafts));
            }
            case "GET /api/groups/catalog" -> ok(catalog.get(drafts));
            case "PUT /api/groups/catalog" -> {
                catalog.put(drafts, parse(body, JsonNode.class));
                yield ok(catalog.get(drafts));
            }
            case "GET /api/groups/roles" -> ok(roles.get(drafts));
            case "PUT /api/groups/roles" -> {
                roles.put(drafts, parse(body, JsonNode.class));
                drafts.touch();
                yield ok(roles.get(drafts));
            }
            case "GET /api/groups/users" -> ok(users.get(drafts));
            case "PUT /api/groups/users" -> {
                users.put(drafts, parse(body, JsonNode.class));
                drafts.touch();
                yield ok(users.get(drafts));
            }
            case "GET /api/review" -> ok(Review.build(drafts, null));
            case "POST /api/review" -> ok(Review.build(drafts, parse(body, Applier.Request.class)));
            case "POST /api/fs/list" -> {
                JsonNode request = parse(body, JsonNode.class);
                yield ok(browser.list(request.path("path").asText(null), request.path("files").asBoolean(false),
                        request.path("suffix").asText(null)));
            }
            case "POST /api/review/apply" -> ok(new Applier(drafts).apply(parse(body, Applier.Request.class)));
            case "GET /api/run" -> ok(RunCommand.compose(drafts));
            case "POST /api/run" -> ok(RunCommand.compose(drafts, parse(body, RunCommand.Options.class)));
            case "POST /api/run/bundle" -> ok(Export.json(Export.bundle(drafts,
                    parse(body, JsonNode.class).path("dialect").asText(null))));
            case "POST /api/run/docker" -> {
                JsonNode request = parse(body, JsonNode.class);
                DockerBundle.Result written = DockerBundle.write(drafts, new DockerBundle.Options(
                        request.path("dialect").asText(null), request.path("dockerSocket").asBoolean(false), request.path("nodes").asInt(1)),
                        Clock.systemUTC());
                yield ok(DockerBundle.json(written, reveal.test(written.zip())));
            }
            case "POST /api/probe/provider" -> {
                JsonNode request = parse(body, JsonNode.class);
                JsonNode testKey = request.get("testKey");
                yield probe(probes.provider(ProviderGroup.check(drafts, request.get("provider")),
                        testKey == null || testKey.isNull() ? null : testKey.asText()));
            }
            case "POST /api/probe/mcp" -> probe(probes.mcp(IntegrationGroup.checkMcp(drafts, parse(body, JsonNode.class))));
            case "POST /api/probe/openapi" -> probe(probes.openApi(IntegrationGroup.checkRest(drafts, parse(body, JsonNode.class))));
            case "POST /api/probe/docker" -> probe(probes.dockerImage(CatalogGroup.check(parse(body, JsonNode.class))));
            case "POST /api/plugins/scan" -> ok(scan(parse(body, JsonNode.class)));
            case "POST /api/roles/tools" -> ok(MAPPER.valueToTree(sourceTools(parse(body, JsonNode.class))));
            default -> error(404, "not_found", "No such endpoint");
        };
    }

    /** The tools of one MCP server or REST API of the draft ({@code kind} mcp or api, {@code name}), read now. */
    private Probes.ToolListing sourceTools(JsonNode body) {
        String kind = body.path("kind").asText("");
        String name = body.path("name").asText("");
        String section = switch (kind) {
            case "mcp" -> "mcpServers";
            case "api" -> "restApis";
            default -> throw SetupException.badRequest("kind is mcp or api");
        };
        JsonNode list = drafts.sections().get(section);
        if (list != null && list.isArray()) {
            for (JsonNode entry : list) {
                if (name.equals(entry.path("name").asText(null))) {
                    return "mcp".equals(kind) ? probes.mcpTools(entry) : probes.apiTools(entry);
                }
            }
        }
        throw SetupException.badRequest("There is no " + ("mcp".equals(kind) ? "MCP server" : "REST API")
                + " named '" + name + "' in group 3");
    }

    private ObjectNode scan(JsonNode body) {
        PluginGroup.Scan found = plugins.scan(body.path("directory").asText(null));
        ObjectNode out = MAPPER.createObjectNode();
        out.set("plugins", MAPPER.valueToTree(found.plugins()));
        out.set("warnings", MAPPER.valueToTree(found.warnings()));
        return out;
    }

    private static Response probe(Probes.Probe result) {
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", result.ok());
        out.put("message", result.message());
        if (result.status() != null) {
            out.put("status", result.status());
        }
        return ok(out);
    }

    private ObjectNode startOptions() {
        ObjectNode out = MAPPER.createObjectNode();
        out.set("draft", summary(drafts.summary()));
        ArrayNode directories = out.putArray("directories");
        drafts.jllmDirectories().forEach(dir -> directories.addObject()
                .put("path", dir.toString())
                .put("hasSettings", StartSources.hasSettings(dir)));
        out.set("presets", MAPPER.valueToTree(Presets.ALL));
        return out;
    }

    private void saveDraft(String body) {
        JsonNode tree = parse(body, JsonNode.class);
        if (!tree.isObject()) {
            throw SetupException.badRequest("The draft must be a JSON object of settings sections");
        }
        drafts.save(MAPPER.convertValue(tree, SECTIONS));
    }

    private static ObjectNode summary(Optional<DraftSummary> summary) {
        ObjectNode out = MAPPER.createObjectNode();
        out.put("exists", summary.isPresent());
        summary.ifPresent(found -> {
            out.put("source", found.meta().source());
            out.put("origin", found.meta().origin());
            out.put("savedAt", found.meta().savedAt());
            out.put("applied", found.meta().applied());
            out.set("sections", MAPPER.valueToTree(found.sections()));
        });
        return out;
    }

    private static <T> T parse(String body, Class<T> type) {
        try {
            return MAPPER.readValue(body, type);
        } catch (JsonProcessingException e) {
            throw SetupException.badRequest("Invalid request body: " + e.getOriginalMessage());
        }
    }

    private static Response ok(JsonNode body) {
        return new Response(200, body.toString());
    }

    private static Response error(int status, String code, String message) {
        ObjectNode out = MAPPER.createObjectNode();
        out.put("error", code);
        out.put("message", message == null ? "" : message);
        return new Response(status, out.toString());
    }
}
