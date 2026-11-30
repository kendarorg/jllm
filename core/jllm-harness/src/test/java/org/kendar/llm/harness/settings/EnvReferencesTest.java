package org.kendar.llm.harness.settings;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class EnvReferencesTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void namesAreCollectedFromEveryStringOfTheTree() throws Exception {
        var tree = MAPPER.readTree("{\"a\":[{\"h\":\"x ${ONE} ${TWO}\"}],\"b\":\"${ONE}\",\"n\":3}");
        assertEquals(List.of("ONE", "TWO"), List.copyOf(EnvReferences.names(tree)));
    }

    @Test
    void anUnlistedNameIsRefusedAnywhereInTheDocument() throws Exception {
        var ok = MAPPER.readTree("{\"providers\":[{\"apiKey\":\"${JLLM_PROVIDER_X}\"}]}");
        assertDoesNotThrow(() -> EnvReferences.check(ok, EnvReferences.DEFAULT_ALLOW));
        for (String doc : List.of("{\"restApis\":[{\"headers\":{\"h\":\"${DB_PASSWORD}\"}}]}",
                "{\"mcpServers\":[{\"headers\":{\"h\":\"${DB_PASSWORD}\"}}]}",
                "{\"agents\":[{\"prompt\":\"${DB_PASSWORD}\"}]}")) {
            var tree = MAPPER.readTree(doc);
            var e = assertThrows(IllegalArgumentException.class, () -> EnvReferences.check(tree, EnvReferences.DEFAULT_ALLOW));
            assertEquals(true, e.getMessage().contains("DB_PASSWORD"));
        }
    }
}
