package org.kendar.llm.setup.group;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.harness.AgentHarness;
import org.kendar.llm.harness.AgentHarnessBuilder;
import org.kendar.llm.harness.HarnessConfig;
import org.kendar.llm.harness.integration.ToolNames;
import org.kendar.llm.harness.llm.ModelClient;
import org.kendar.llm.harness.llm.ModelRequest;
import org.kendar.llm.harness.llm.ModelResponse;
import org.kendar.llm.harness.permission.PermissionRules;
import org.kendar.llm.harness.tools.HarnessTool;
import org.kendar.llm.setup.draft.DraftService;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * What a role can be granted and a rule can name: the standard tools of jllm, each with the input field a rule's
 * argument pattern is searched in, and the MCP servers, REST APIs and plugins of the draft, whose tools are only known
 * when jllm connects to them (a source is listed with the name pattern that covers all its tools).
 */
public final class ToolCatalog {

    /** One standard tool; {@code argument} is null when an argument pattern is searched in the whole JSON input. */
    public record Tool(String name, String group, String kind, String description, String argument) {
    }

    private static final int DESCRIPTION_MAX = 240;

    private volatile List<Tool> standard;

    /** The standard tools, read once from a harness without model, settings or plugins. */
    public List<Tool> standard() {
        List<Tool> tools = standard;
        if (tools == null) {
            synchronized (this) {
                if (standard == null) {
                    standard = load();
                }
                tools = standard;
            }
        }
        return tools;
    }

    public ObjectNode view(DraftService drafts) {
        ObjectNode out = Fields.MAPPER.createObjectNode();
        ArrayNode tools = out.putArray("tools");
        standard().forEach(tool -> tools.add(Fields.MAPPER.valueToTree(tool)));
        ArrayNode sources = out.putArray("sources");
        Map<String, JsonNode> sections = drafts.sections();
        JsonNode mcp = sections.get("mcpServers");
        // the web interface does not run command-line MCP servers
        named(IntegrationGroup.cliInterface(drafts) ? mcp : IntegrationGroup.withoutCommandServers(mcp)).forEach(name -> sources.addObject()
                .put("kind", "mcp").put("name", name).put("pattern", ToolNames.of("mcp__" + name + "__") + "*"));
        named(sections.get("restApis")).forEach(name -> sources.addObject()
                .put("kind", "api").put("name", name).put("pattern", ToolNames.of(name + "__") + "*"));
        JsonNode plugins = sections.get("plugins");
        if (plugins != null && plugins.isObject()) {
            plugins.fieldNames().forEachRemaining(id -> sources.addObject()
                    .put("kind", "plugin").put("name", id).putNull("pattern"));
        }
        return out;
    }

    private static Stream<String> named(JsonNode list) {
        if (list == null || !list.isArray()) {
            return Stream.empty();
        }
        return java.util.stream.StreamSupport.stream(list.spliterator(), false)
                .map(entry -> entry.path("name").asText(""))
                .filter(name -> !name.isBlank());
    }

    private static List<Tool> load() {
        Path base;
        try {
            base = Files.createTempDirectory("jllm-setup-tools");
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot create a folder to list the tools", e);
        }
        AgentHarness harness = null;
        try {
            harness = new AgentHarnessBuilder().modelClient(NO_MODEL)
                    .config(HarnessConfig.defaults().withSandboxBaseDir(base.toString()))
                    .build();
            return harness.tools().every().stream()
                    .sorted(Comparator.comparing(HarnessTool::group, Comparator.nullsLast(String::compareTo))
                            .thenComparing(HarnessTool::name))
                    .map(ToolCatalog::tool)
                    .toList();
        } finally {
            if (harness != null) {
                harness.close();
            }
            deleteQuietly(base);
        }
    }

    private static Tool tool(HarnessTool t) {
        String d = t.description() == null ? "" : t.description().strip();
        int nl = d.indexOf('\n');
        if (nl > 0) {
            d = d.substring(0, nl);
        }
        if (d.length() > DESCRIPTION_MAX) {
            d = d.substring(0, DESCRIPTION_MAX) + "…";
        }
        return new Tool(t.name(), t.group(), String.valueOf(t.kind()), d, PermissionRules.argumentField(t.name()));
    }

    private static void deleteQuietly(Path dir) {
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        } catch (IOException | UncheckedIOException e) {
            // a temporary folder left behind is harmless
        }
    }

    /** The catalog never calls a model. */
    private static final ModelClient NO_MODEL = new ModelClient() {
        @Override
        public ModelResponse complete(ModelRequest request) {
            throw new IllegalStateException("The setup does not call a model");
        }

        @Override
        public String simpleComplete(String chatId, String system, String user, int maxTokens) {
            throw new IllegalStateException("The setup does not call a model");
        }
    };
}
