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

    /**
     * The web interface does not run command-line MCP servers: they are not shown nor applied, but they stay in the
     * draft ({@code keptForCli}), so switching back to the command line finds them again.
     */
    public ObjectNode get(DraftService drafts) {
        Map<String, JsonNode> sections = drafts.sections();
        ObjectNode out = Fields.MAPPER.createObjectNode();
        boolean cli = cliInterface(drafts);
        JsonNode mcp = sections.get("mcpServers");
        out.set("mcpServers", masked(cli ? mcp : withoutCommandServers(mcp)));
        out.set("restApis", masked(sections.get("restApis")));
        out.put("commandLineMcp", cli);
        out.set("keptForCli", Fields.MAPPER.valueToTree(cli ? List.of() : commandServerNames(mcp)));
        return out;
    }

    public void put(DraftService drafts, JsonNode body) {
        ObjectNode in = Fields.object(body, "The API and MCP settings");
        Map<String, JsonNode> sections = new LinkedHashMap<>(drafts.sections());
        JsonNode storedMcp = sections.get("mcpServers");
        JsonNode storedRest = sections.get("restApis");
        ArrayNode mcp = Fields.MAPPER.createArrayNode();
        Set<String> mcpNames = new HashSet<>();
        boolean cli = cliInterface(drafts);
        for (JsonNode raw : Fields.array(in.get("mcpServers"), "mcpServers")) {
            ObjectNode checked = checkMcp(raw, cli, storedMcp);
            unique(mcpNames, checked, "MCP server");
            mcp.add(checked);
        }
        if (!cli) {
            // the command-line servers the web form does not show are kept for the command line
            for (JsonNode kept : Fields.elements(storedMcp)) {
                if (commandServer(kept)) {
                    unique(mcpNames, (ObjectNode) kept, "MCP server");
                    mcp.add(kept);
                }
            }
        }
        ArrayNode rest = Fields.MAPPER.createArrayNode();
        Set<String> restNames = new HashSet<>();
        for (JsonNode raw : Fields.array(in.get("restApis"), "restApis")) {
            ObjectNode checked = checkRest(raw, storedRest);
            unique(restNames, checked, "REST API");
            rest.add(checked);
        }
        replaceOrRemove(sections, "mcpServers", mcp);
        replaceOrRemove(sections, "restApis", rest);
        drafts.save(sections);
    }

    /** A command-line MCP server: one that has a command and no URL. */
    static boolean commandServer(JsonNode entry) {
        return entry.hasNonNull("command") && entry.path("url").asText("").isBlank();
    }

    public static List<String> commandServerNames(JsonNode list) {
        return Fields.elements(list).stream()
                .filter(IntegrationGroup::commandServer)
                .map(entry -> entry.path("name").asText())
                .toList();
    }

    public static JsonNode withoutCommandServers(JsonNode list) {
        ArrayNode kept = Fields.MAPPER.createArrayNode();
        kept.addAll(Fields.elements(list).stream().filter(entry -> !commandServer(entry)).toList());
        return kept;
    }

    /** Whether the wizard was started for the command-line interface: only then may an MCP server be a command. */
    public static boolean cliInterface(DraftService drafts) {
        return drafts.choices().map(choices -> "cli".equals(choices.ui())).orElse(false);
    }

    /** An MCP server as the form sends it, for the reachability test: values shown masked come back from the draft. */
    public static ObjectNode checkMcp(DraftService drafts, JsonNode raw) {
        return checkMcp(raw, cliInterface(drafts), drafts.sections().get("mcpServers"));
    }

    /** A REST API as the form sends it, for the reachability test: values shown masked come back from the draft. */
    public static ObjectNode checkRest(DraftService drafts, JsonNode raw) {
        return checkRest(raw, drafts.sections().get("restApis"));
    }

    private static ObjectNode checkMcp(JsonNode raw, boolean cli, JsonNode storedList) {
        ObjectNode given = Fields.object(raw, "An MCP server");
        JsonNode stored = Secrets.named(storedList, Fields.text(given, "name"));
        ObjectNode server = Secrets.restoreMasked(given, stored);
        String name = Fields.name("An MCP server", Fields.text(server, "name"));
        String url = Fields.text(server, "url");
        if (url != null) {
            Fields.httpUrl("MCP server '" + name + "' url", url);
        } else if (!cli) {
            throw SetupException.badRequest("MCP server '" + name + "' needs a URL: a server started as a command "
                    + "is only available for the command-line interface");
        }
        Secrets.checkEntries("MCP server '" + name + "' headers", server.get("headers"),
                stored == null ? null : stored.get("headers"));
        Secrets.checkEntries("MCP server '" + name + "' env", server.get("env"),
                stored == null ? null : stored.get("env"));
        Fields.convert(server, McpServerSettings.class, "MCP server '" + name + "'");
        return server;
    }

    private static ObjectNode checkRest(JsonNode raw, JsonNode storedList) {
        ObjectNode given = Fields.object(raw, "A REST API");
        JsonNode stored = Secrets.named(storedList, Fields.text(given, "name"));
        ObjectNode api = Secrets.restoreMasked(given, stored);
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
        Secrets.checkEntries("REST API '" + name + "' headers", api.get("headers"),
                stored == null ? null : stored.get("headers"));
        Secrets.checkEntries("REST API '" + name + "' oauth", api.get("oauth"),
                stored == null ? null : stored.get("oauth"));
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
