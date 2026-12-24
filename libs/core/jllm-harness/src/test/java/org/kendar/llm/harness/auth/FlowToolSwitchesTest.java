package org.kendar.llm.harness.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class FlowToolSwitchesTest {
    @Test
    void normalizesAndRoundTripsThroughJson() throws Exception {
        var s = new FlowToolSwitches(Map.of("personal/a", List.of(" bash ", "bash", "", "google_*"), "global/b", List.of()));
        assertEquals(List.of("bash", "google_*"), s.of("personal/a"));
        assertFalse(s.disabled().containsKey("global/b"), "an empty list is no entry");
        assertEquals(s, FlowToolSwitches.fromJson(new ObjectMapper().readTree(s.toJson().toString())));
        assertTrue(FlowToolSwitches.fromJson(null).isEmpty());
        assertEquals(s.of("personal/a"), s.with("global/c", List.of("x")).of("personal/a"));
        assertTrue(s.with("personal/a", List.of()).isEmpty());
        assertTrue(s.without("personal/a").isEmpty());
    }

    @Test
    void refusesBadKeysPatternsAndSizes() throws Exception {
        for (String key : new String[]{"mine", "other/mine", "personal/", "personal/a b", "personal/../x", "personal/" + "x".repeat(131)}) {
            assertThrows(IllegalArgumentException.class, () -> new FlowToolSwitches(Map.of(key, List.of("a"))), key);
        }
        assertDoesNotThrow(() -> new FlowToolSwitches(Map.of("global/task:greet", List.of("a"))));
        assertThrows(IllegalArgumentException.class, () -> FlowToolSwitches.check(List.of("x".repeat(201))));
        assertThrows(IllegalArgumentException.class, () -> FlowToolSwitches.check(List.of("a\nb")));
        List<String> many = new ArrayList<>();
        for (int i = 0; i <= FlowToolSwitches.MAX_TOOLS; i++) many.add("t" + i);
        assertThrows(IllegalArgumentException.class, () -> FlowToolSwitches.check(many));
        Map<String, List<String>> flows = new LinkedHashMap<>();
        for (int i = 0; i <= FlowToolSwitches.MAX_FLOWS; i++) flows.put("personal/f" + i, List.of("a"));
        assertThrows(IllegalArgumentException.class, () -> new FlowToolSwitches(flows));
        var m = new ObjectMapper();
        assertThrows(IllegalArgumentException.class, () -> FlowToolSwitches.fromJson(m.readTree("{\"personal/a\":\"bash\"}")));
        assertThrows(IllegalArgumentException.class, () -> FlowToolSwitches.fromJson(m.readTree("{\"personal/a\":[1]}")));
        assertThrows(IllegalArgumentException.class, () -> FlowToolSwitches.fromJson(m.readTree("[]")));
    }
}
