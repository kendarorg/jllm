package org.kendar.llm.setup.group;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.harness.settings.McpServerSettings;
import org.kendar.llm.harness.settings.RestApiSettings;
import org.kendar.llm.setup.SetupException;
import org.kendar.llm.setup.draft.DraftService;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Group 3: the MCP servers ({@code mcpServers}) and the REST APIs from OpenAPI ({@code restApis}). */
public final class IntegrationGroup {

    public ObjectNode get(DraftService drafts) {
        Map<String, JsonNode> sections = drafts.sections();
        ObjectNode out = Fields.MAPPER.createObjectNode();
        boolean cli = cliInterface(drafts);
        JsonNode mcp = sections.get("mcpServers");
        out.set("mcpServers", masked(cli ? mcp : withoutCommandServers(mcp)));
        out.set("restApis", masked(sections.get("restApis")));
        out.put("commandLineMcp", cli);
        out.set("removedOnSave", Fields.MAPPER.valueToTree(cli ? List.of() : commandServerNames(mcp)));
        return out;
    }

    /** Saves the groups; returns the command-line MCP servers that were removed because the interface is web. */
    public List<String> put(DraftService drafts, JsonNode body) {
        ObjectNode in = Fields.object(body, "The API and MCP settings");
        ArrayNode mcp = Fields.MAPPER.createArrayNode();
        Set<String> mcpNames = new HashSet<>();
        boolean cli = cliInterface(drafts);
        for (JsonNode raw : Fields.array(in.get("mcpServers"), "mcpServers")) {
            ObjectNode checked = checkMcp(raw, cli);
            unique(mcpNames, checked, "MCP server");
            mcp.add(checked);
        }
        ArrayNode rest = Fields.MAPPER.createArrayNode();
        Set<String> restNames = new HashSet<>();
        for (JsonNode raw : Fields.array(in.get("restApis"), "restApis")) {
            ObjectNode checked = checkRest(raw);
            unique(restNames, checked, "REST API");
            rest.add(checked);
        }
        Map<String, JsonNode> sections = new LinkedHashMap<>(drafts.sections());
        List<String> removed = cli ? List.of() : commandServerNames(sections.get("mcpServers"));
        replaceOrRemove(sections, "mcpServers", mcp);
        replaceOrRemove(sections, "restApis", rest);
        drafts.save(sections);
        return removed;
    }

    /** A command-line MCP server: one that has a command and no URL. */
    static boolean commandServer(JsonNode entry) {
        return entry.hasNonNull("command") && entry.path("url").asText("").isBlank();
    }

    static List<String> commandServerNames(JsonNode list) {
        return Fields.elements(list).stream()
                .filter(IntegrationGroup::commandServer)
                .map(entry -> entry.path("name").asText())
                .toList();
    }

    static JsonNode withoutCommandServers(JsonNode list) {
        ArrayNode kept = Fields.MAPPER.createArrayNode();
        kept.addAll(Fields.elements(list).stream().filter(entry -> !commandServer(entry)).toList());
        return kept;
    }

    /** Whether the wizard was started for the command-line interface: only then may an MCP server be a command. */
    public static boolean cliInterface(DraftService drafts) {
        return drafts.choices().map(choices -> "cli".equals(choices.ui())).orElse(false);
    }

    public static ObjectNode checkMcp(JsonNode raw, boolean cli) {
        ObjectNode server = Fields.object(raw, "An MCP server").deepCopy();
        String name = Fields.name("An MCP server", Fields.text(server, "name"));
        String url = Fields.text(server, "url");
        if (url != null) {
            Fields.httpUrl("MCP server '" + name + "' url", url);
        } else if (!cli) {
            throw SetupException.badRequest("MCP server '" + name + "' needs a URL: a server started as a command "
                    + "is only available for the command-line interface");
        }
        Secrets.checkEntries("MCP server '" + name + "' headers", server.get("headers"));
        Secrets.checkEntries("MCP server '" + name + "' env", server.get("env"));
        Fields.convert(server, McpServerSettings.class, "MCP server '" + name + "'");
        return server;
    }

    public static ObjectNode checkRest(JsonNode raw) {
        ObjectNode api = Fields.object(raw, "A REST API").deepCopy();
        String name = Fields.name("A REST API", Fields.text(api, "name"));
        String baseUrl = Fields.text(api, "baseUrl");
        if (baseUrl != null) {
            Fields.httpUrl("REST API '" + name + "' baseUrl", baseUrl);
        }
        String openApiUrl = Fields.text(api, "openApiUrl");
        String openApiFile = Fields.text(api, "openApiFile");
        if ((openApiUrl == null) == (openApiFile == null)) {
            throw SetupException.badRequest("REST API '" + name + "' needs exactly one of an OpenAPI address or an OpenAPI file");
        }
        if (openApiUrl != null) {
            Fields.httpUrl("REST API '" + name + "' OpenAPI address", openApiUrl);
        }
        Secrets.checkEntries("REST API '" + name + "' headers", api.get("headers"));
        Secrets.checkEntries("REST API '" + name + "' oauth", api.get("oauth"));
        Fields.convert(api, RestApiSettings.class, "REST API '" + name + "'");
        return api;
    }

    private static void unique(Set<String> names, ObjectNode entry, String kind) {
        String name = entry.get("name").asText();
        if (!names.add(name)) {
            throw SetupException.badRequest("Two " + kind + "s are named '" + name + "'");
        }
    }

    private static JsonNode masked(JsonNode list) {
        ArrayNode out = Fields.MAPPER.createArrayNode();
        out.addAll(Fields.elements(list).stream().map(Secrets::masked).toList());
        return out;
    }

    private static void replaceOrRemove(Map<String, JsonNode> sections, String key, ArrayNode value) {
        if (value.isEmpty()) {
            sections.remove(key);
        } else {
            sections.put(key, value);
        }
    }
}
