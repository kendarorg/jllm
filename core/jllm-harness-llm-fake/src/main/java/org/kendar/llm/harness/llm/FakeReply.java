package org.kendar.llm.harness.llm;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;

/**
 * What the fake provider answers to one call.
 *
 * @param errorStatus HTTP status to fail with, 0 for none
 */
record FakeReply(String text, List<ToolUse> toolUses, String stopReason, int errorStatus, String errorMessage) {

    record ToolUse(String name, JsonNode input) {
    }

    static FakeReply text(String text) {
        return new FakeReply(text, List.of(), "end_turn", 0, null);
    }

    static FakeReply tools(String text, List<ToolUse> uses, String stopReason) {
        return new FakeReply(text, uses, stopReason, 0, null);
    }

    static FakeReply error(int status, String message) {
        return new FakeReply("", List.of(), "end_turn", status, message);
    }
}
