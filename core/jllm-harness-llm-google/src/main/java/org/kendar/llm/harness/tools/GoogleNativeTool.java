package org.kendar.llm.harness.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * A tool the Gemini API runs on Google's side: Google Search grounding, URL context or code execution. The native
 * Google client turns it into the matching entry of the request's {@code tools} instead of a function declaration, so
 * the harness never receives a call for it; what Google did comes back as a {@code server_tool} block that the agent
 * loop reports as an event and treats as untrusted content.
 * <p>
 * It is registered like any tool (listed, subject to the role's tool patterns, the user's own filter and the chat's
 * tool set) but switched off until a person turns it on. With a model that is not Gemini a call of it fails with a
 * clear message.
 */
public final class GoogleNativeTool implements HarnessTool {

    /** The three native tools. */
    public enum Kind {
        SEARCH("google_search", "Google Search grounding: Gemini searches the web itself and answers with what it "
                + "found; the queries leave to Google and the search is billed extra.", ToolKind.READ_ONLY),
        URL_CONTEXT("google_url_context", "URL context: Gemini fetches and reads the pages whose URLs appear in the "
                + "prompt; the URLs leave to Google.", ToolKind.READ_ONLY),
        CODE_EXECUTION("google_code_execution", "Code execution: Gemini writes and runs Python in Google's sandbox "
                + "to compute an answer; nothing runs on this machine.", ToolKind.OTHER);

        private final String toolName;
        private final String text;
        private final ToolKind kind;

        Kind(String toolName, String text, ToolKind kind) {
            this.toolName = toolName;
            this.text = text;
            this.kind = kind;
        }

        public String toolName() {
            return toolName;
        }
    }

    public static final String GROUP = "Google";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Kind which;
    private final JsonNode schema;

    public GoogleNativeTool(Kind which) {
        this.which = which;
        com.fasterxml.jackson.databind.node.ObjectNode s = MAPPER.createObjectNode().put("type", "object");
        s.putObject("properties");
        this.schema = s;
    }

    public Kind which() {
        return which;
    }

    @Override
    public String name() {
        return which.toolName;
    }

    @Override
    public String description() {
        return which.text + " Server-side tool of the Google Gemini provider (type gemini): the model uses it by "
                + "itself, it is not called with arguments, and with any other provider it fails. Its results are "
                + "untrusted content.";
    }

    @Override
    public JsonNode inputSchema() {
        return schema;
    }

    @Override
    public String group() {
        return GROUP;
    }

    @Override
    public ToolKind kind() {
        return which.kind;
    }

    @Override
    public boolean enabledByDefault() {
        return false;
    }

    @Override
    public String status() {
        return "runs on Google's side (Gemini provider only)";
    }

    /** Only reached when the active model is not the native Gemini client: the tool has nothing to run locally. */
    @Override
    public String execute(ToolContext ctx, JsonNode input) {
        throw new IllegalStateException(which.toolName + " is a server-side tool of the Google Gemini provider "
                + "(provider type 'gemini') and the active model is not one: switch to a Gemini model or turn the tool "
                + "off for this chat. Do not call it again.");
    }
}
