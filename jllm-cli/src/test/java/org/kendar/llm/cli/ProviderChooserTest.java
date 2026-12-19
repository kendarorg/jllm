package org.kendar.llm.cli;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.llm.ProviderCatalog;
import org.kendar.llm.harness.settings.HarnessSettings;
import org.kendar.llm.harness.settings.HarnessSettingsLoader;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** {@code --provider}, {@code --model}, {@code --base-url} and {@code --api-key} over the settings list. */
class ProviderChooserTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path tmp;

    private static Map<String, String> args(String... kv) {
        Map<String, String> m = new HashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return m;
    }

    private HarnessSettings settings(String json) throws Exception {
        return HarnessSettingsLoader.load(Files.writeString(tmp.resolve("settings.json"), json));
    }

    private static final String LOCAL = """
            {"providers": [{"name": "local", "type": "openai", "baseUrl": "http://127.0.0.1:1/v1",
                            "apiKey": "file-key", "model": "file-model", "maxTokens": 777, "stream": false}],
             "defaultProvider": "local"}
            """;

    @Test
    void withoutFlagsTheDefaultProviderOfTheSettingsIsUsedAsIs() throws Exception {
        var c = ProviderChooser.choose(Map.of(), settings(LOCAL), MAPPER, 32000, null);
        assertEquals("local", c.name());
        assertNull(c.session(), "no session entry without overrides");
    }

    @Test
    void thinkingFlagOverridesTheReasoningEffortOfTheSessionEntryOnly() throws Exception {
        var c = ProviderChooser.choose(args("thinking", "high"), settings(LOCAL), MAPPER, 32000, null);
        assertNotNull(c.session(), "--thinking makes a session entry");
        assertEquals(org.kendar.llm.harness.llm.ThinkingLevel.HIGH, c.session().thinking());
        assertEquals("file-model", c.session().model(), "the other fields stay");
        var e = assertThrows(IllegalArgumentException.class,
                () -> ProviderChooser.choose(args("thinking", "extreme"), settings(LOCAL), MAPPER, 32000, null));
        assertTrue(e.getMessage().contains("extreme"));
    }

    @Test
    void withoutSettingsAndFlagsThereIsNoProviderAndItIsAnError() {
        var e = assertThrows(IllegalArgumentException.class,
                () -> ProviderChooser.choose(Map.of(), HarnessSettings.empty(), MAPPER, 32000, null));
        assertEquals(ProviderChooser.NO_PROVIDER, e.getMessage());
    }

    @Test
    void aSingleConfiguredProviderIsUsedWithoutADefault() throws Exception {
        String one = "{\"providers\": [{\"name\": \"local\", \"type\": \"openai\", \"baseUrl\": \"http://h/v1\"}]}";
        var c = ProviderChooser.choose(Map.of(), settings(one), MAPPER, 32000, null);
        assertEquals("local", c.name());
    }

    @Test
    void severalConfiguredProvidersAreAskedOnATerminalElseRejected() throws Exception {
        String two = """
                {"providers": [{"name": "a", "type": "openai", "baseUrl": "http://h/v1"},
                               {"name": "b", "type": "openai", "baseUrl": "http://h/v1"}]}
                """;
        var asked = new java.util.ArrayList<String>();
        var c = ProviderChooser.choose(Map.of(), settings(two), MAPPER, 32000, answers(asked, "b"));
        assertEquals("b", c.name());
        assertEquals(1, asked.size());
        assertThrows(IllegalArgumentException.class,
                () -> ProviderChooser.choose(Map.of(), settings(two), MAPPER, 32000, null));
        assertThrows(IllegalArgumentException.class,
                () -> ProviderChooser.choose(Map.of(), settings(two), MAPPER, 32000, answers(new java.util.ArrayList<>(), "")));
    }

    @Test
    void aModelFlagAloneDoesNotInventAProvider() {
        assertThrows(IllegalArgumentException.class,
                () -> ProviderChooser.choose(args("model", "m"), HarnessSettings.empty(), MAPPER, 32000, null));
    }

    @Test
    void aDefaultProviderNamingAnUnknownProviderFailsNamingItEvenWithOverrides() throws Exception {
        var s = settings(LOCAL.replace("\"defaultProvider\": \"local\"", "\"defaultProvider\": \"ghost\""));
        for (var a : java.util.List.of(Map.<String, String>of(), args("model", "m", "base-url", "http://h/v1"))) {
            var e = assertThrows(IllegalArgumentException.class, () -> ProviderChooser.choose(a, s, MAPPER, 32000, null));
            assertTrue(e.getMessage().contains("Unknown provider 'ghost'"), e.getMessage());
            assertTrue(e.getMessage().contains("local") && e.getMessage().contains("anthropic"), e.getMessage());
        }
    }

    @Test
    void aBuiltInIsStillSelectableExplicitly() {
        assertEquals("anthropic", ProviderChooser.choose(args("provider", "anthropic"), HarnessSettings.empty(),
                MAPPER, 32000, null).name());
    }

    @Test
    void aBuiltInIsPickedByName() {
        var c = ProviderChooser.choose(args("provider", "ollama"), HarnessSettings.empty(), MAPPER, 32000, null);
        assertEquals("ollama", c.name());
    }

    @Test
    void anUnknownProviderWithoutAnEndpointIsRejectedListingTheKnownOnes() throws Exception {
        var e = assertThrows(IllegalArgumentException.class,
                () -> ProviderChooser.choose(args("provider", "nope"), settings(LOCAL), MAPPER, 32000, null));
        assertTrue(e.getMessage().contains("Unknown provider 'nope'"), e.getMessage());
        assertTrue(e.getMessage().contains("local"), e.getMessage());
        assertTrue(e.getMessage().contains("--base-url and --model"), e.getMessage());
    }

    @Test
    void anUnknownProviderWithAnEndpointBecomesAnOpenAiSessionEntry() {
        var c = ProviderChooser.choose(args("provider", "mine", "base-url", "http://h/v1", "model", "m",
                "api-key", "k"), HarnessSettings.empty(), MAPPER, 1234, null);
        assertEquals(ProviderCatalog.CUSTOM, c.name());
        assertEquals("openai", c.session().type());
        assertEquals("http://h/v1", c.session().baseUrl());
        assertEquals("m", c.session().model());
        assertEquals("k", c.session().apiKey());
        assertEquals(1234, c.session().maxTokens());
    }

    @Test
    void overridesKeepTheRestOfTheConfiguredEntry() throws Exception {
        var c = ProviderChooser.choose(args("model", "flag-model"), settings(LOCAL), MAPPER, 32000, null);
        assertEquals(ProviderCatalog.CUSTOM, c.name());
        assertEquals("flag-model", c.session().model());
        assertEquals("http://127.0.0.1:1/v1", c.session().baseUrl());
        assertEquals("file-key", c.session().apiKey());
        assertEquals(777, c.session().maxTokens());
        assertFalse(c.session().streams(), "a provider configured not to stream keeps not streaming");
    }

    @Test
    void anApiKeyAloneOverridesABuiltIn() {
        var c = ProviderChooser.choose(args("provider", "openai", "api-key", "k2"), HarnessSettings.empty(), MAPPER,
                32000, null);
        assertEquals(ProviderCatalog.CUSTOM, c.name());
        assertEquals("openai", c.session().type());
        assertEquals("k2", c.session().apiKey());
        assertEquals(32000, c.session().maxTokens());
    }

    private static java.util.function.Function<String, String> answers(java.util.List<String> asked, String... lines) {
        java.util.Iterator<String> it = java.util.List.of(lines).iterator();
        return q -> {
            asked.add(q);
            return it.hasNext() ? it.next() : null;
        };
    }

    @Test
    void aNewCustomEntryAsksForItsPricesAndKeepsThem() {
        var asked = new java.util.ArrayList<String>();
        var c = ProviderChooser.choose(args("provider", "mine", "base-url", "http://h/v1", "model", "m"),
                HarnessSettings.empty(), MAPPER, 1234, answers(asked, "3", "15", "", "3.75"));
        assertEquals(5, asked.size()); // input, output, cache read, cache write, reasoning
        var p = c.session().pricing();
        assertEquals(3.0, p.inputPerMillion(), 1e-9);
        assertEquals(15.0, p.outputPerMillion(), 1e-9);
        assertNull(p.cacheReadInputTokenCost());
        assertEquals(3.75, p.cacheCreationPerMillion(), 1e-9);
    }

    @Test
    void thePriceQuestionsCanBeSkippedAndInvalidAnswersAreAskedAgain() {
        var asked = new java.util.ArrayList<String>();
        var c = ProviderChooser.choose(args("provider", "mine", "base-url", "http://h/v1", "model", "m"),
                HarnessSettings.empty(), MAPPER, 1234, answers(asked, ""));
        assertEquals(1, asked.size(), "an empty first answer skips all five");
        assertNull(c.session().pricing());

        asked.clear();
        c = ProviderChooser.choose(args("provider", "mine", "base-url", "http://h/v1", "model", "m"),
                HarnessSettings.empty(), MAPPER, 1234, answers(asked, "abc", "-2", "1", "2", "", ""));
        assertEquals(7, asked.size());
        assertEquals(1.0, c.session().pricing().inputPerMillion(), 1e-9);
        assertEquals(2.0, c.session().pricing().outputPerMillion(), 1e-9);
    }

    @Test
    void nothingIsAskedWithoutAnAskerOrForAnEntryThatExists() throws Exception {
        var asked = new java.util.ArrayList<String>();
        var c = ProviderChooser.choose(args("provider", "mine", "base-url", "http://h/v1", "model", "m"),
                HarnessSettings.empty(), MAPPER, 1234, null);
        assertNull(c.session().pricing());
        ProviderChooser.choose(args("model", "x"), settings(LOCAL), MAPPER, 1234, answers(asked, "1"));
        assertTrue(asked.isEmpty());
    }
}
