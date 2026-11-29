package org.kendar.llm.harness.settings;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.kendar.llm.harness.HarnessTestSupport.json;

/** The fingerprint of the settings that drive the stop check. */
class VerificationDigestTest {

    private static SettingsSource of(String... global) {
        return () -> {
            List<SettingsLayer> out = new ArrayList<>();
            for (String g : global) {
                JsonNode t = json(g);
                out.add(new SettingsLayer(out.isEmpty() ? SettingsLayer.Kind.GLOBAL : SettingsLayer.Kind.PROJECT, "x", t));
            }
            return out;
        };
    }

    private static String digest(String... layers) {
        return HarnessSettingsLoader.verificationDigest(of(layers));
    }

    @Test
    void theSameSettingsGiveTheSameDigestWhateverTheKeyOrder() {
        String a = digest("{\"hooks\":{\"stop\":[{\"command\":\"mvn test\",\"timeoutSeconds\":60}]},\"loop\":{\"verify\":{\"maxReentries\":3}}}");
        String b = digest("{\"loop\":{\"verify\":{\"maxReentries\":3}},\"hooks\":{\"stop\":[{\"timeoutSeconds\":60,\"command\":\"mvn test\"}]}}");
        assertEquals(a, b);
    }

    @Test
    void unrelatedSettingsDoNotChangeIt() {
        assertEquals(digest("{\"hooks\":{\"stop\":[{\"command\":\"x\"}]}}"),
                digest("{\"hooks\":{\"stop\":[{\"command\":\"x\"}]},\"maxTurns\":5}"));
    }

    @Test
    void aChangedRemovedOrAddedStopHookChangesIt() {
        String base = digest("{\"hooks\":{\"stop\":[{\"command\":\"mvn test\"}]}}");
        assertNotEquals(base, digest("{\"hooks\":{\"stop\":[{\"command\":\"true\"}]}}"));
        assertNotEquals(base, digest("{}"));
        assertNotEquals(digest("{}"), digest("{}", "{\"hooks\":{\"stop\":[{\"command\":\"true\"}]}}"));
        assertNotEquals(base, digest("{\"hooks\":{\"stop\":[{\"command\":\"mvn test\"}]},\"loop\":{\"verify\":{\"maxReentries\":0}}}"));
    }

    @Test
    void anUnreadableSourceGivesAMarker() {
        SettingsSource broken = () -> {
            throw new UncheckedIOException(new IOException("gone"));
        };
        assertEquals("unreadable", HarnessSettingsLoader.verificationDigest(broken));
    }
}
