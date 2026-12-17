package org.kendar.llm.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.kendar.llm.harness.llm.Usage;

import static org.junit.jupiter.api.Assertions.*;

class RunReportTest {

    private static JsonNode usage(Usage used) {
        return new RunReport(new ObjectMapper(), 0, 0).toJson(used, 0).path("usage");
    }

    @Test
    void reportedThinkingIsPartOfTheOutput() {
        JsonNode u = usage(new Usage(100, 300, 0, 0, 120, 0, 0, 0));
        assertEquals(300, u.path("output").asLong());
        assertEquals(120, u.path("thinking").asLong());
        assertEquals("reported", u.path("thinkingSource").asText());
    }

    @Test
    void anyEstimatedCallMarksTheRunEstimated() {
        JsonNode u = usage(new Usage(1, 100, 0, 0, 40, 0, 0, 0).plus(new Usage(1, 100, 0, 0, 10, 10, 0, 0)));
        assertEquals(50, u.path("thinking").asLong());
        assertEquals("estimated", u.path("thinkingSource").asText());
    }

    @Test
    void noThinkingIsZeroAndReported() {
        JsonNode u = usage(Usage.ZERO);
        assertEquals(0, u.path("thinking").asLong());
        assertEquals("reported", u.path("thinkingSource").asText());
    }
}
