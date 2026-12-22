package org.kendar.llm.harness.tools;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * A tool the agent loop can call. Deliberately not a Spring AI {@code ToolCallbackProvider}:
 * those beans are auto-exposed through MCP, /tools, /api/tools and OpenAPI.
 */
public interface HarnessTool {

    String name();

    String description();

    /** JSON Schema for the input object. */
    JsonNode inputSchema();

    /** Same convention as {@code @ToolGroup}, e.g. "Files", "Web", "Cgc/Search". */
    String group();

    ToolKind kind();

    /**
     * What the tool is running on, for the administrator's tool picker (for example the script engine and its
     * isolation); null for a tool with nothing to report. Never sent to the model.
     */
    default String status() {
        return null;
    }

    /** Which end of an over-long result the generic safety cut keeps. */
    default TruncationMode truncation() {
        return TruncationMode.HEAD;
    }

    /**
     * False for a tool that is registered and listed but switched off until a person turns it on (for the CLI user
     * with {@code /tools}, for a web chat in that chat's own tool set): tools with a cost, a privacy impact or a side
     * effect that no administrator or user asked for yet. Default true.
     */
    default boolean enabledByDefault() {
        return true;
    }

    String execute(ToolContext ctx, JsonNode input) throws Exception;

    /** Human-readable preview shown in the approval dialog (e.g. a diff). */
    default String preview(ToolContext ctx, JsonNode input) {
        return input.toString();
    }
}
