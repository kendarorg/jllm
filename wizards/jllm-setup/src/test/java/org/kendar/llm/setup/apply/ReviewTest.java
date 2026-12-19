package org.kendar.llm.setup.apply;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.setup.draft.DraftService;
import org.kendar.llm.setup.draft.DraftStore;
import org.kendar.llm.setup.draft.SetupFile;
import org.kendar.llm.setup.draft.StartRequest;
import org.kendar.llm.setup.draft.WizardChoices;
import org.kendar.llm.web.commons.auth.PasswordHasher;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ReviewTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path dir;
    private DraftService drafts;

    @BeforeEach
    void startDraft() {
        drafts = new DraftService(new DraftStore(dir.resolve("draft")), new SetupFile(dir.resolve("setup.json")), dir.resolve("project"), dir.resolve("home"), Clock.systemUTC());
        drafts.start(new StartRequest("empty", null, null, null, null, null, false));
    }

    private List<String> warningIds() {
        return Review.warnings(drafts).stream().map(Review.Warning::id).toList();
    }

    @Test
    void quickStartWarnsAboutLevel() {
        drafts.saveChoices(new WizardChoices("cli", new WizardChoices.Store("directory", dir.resolve("t").toString(), null), "quick", null, null, null, null, null));
        assertEquals(List.of("level"), warningIds());
    }

    @Test
    void hardenedWarnsOnWeakRoleKindAndCleanupOverride() throws Exception {
        drafts.saveChoices(new WizardChoices("web", new WizardChoices.Store("directory", dir.resolve("t").toString(), null), "hardened", "password", null, null, null, null));
        drafts.save(Map.of("sandbox", MAPPER.readTree("{\"docker\":{\"profile\":\"hardened\"}}")));
        Files.createDirectories(drafts.permissionsDir());
        Files.writeString(drafts.permissionsDir().resolve("open.json"),
                "{\"tools\":[\"read\"],\"sandbox\":{\"kind\":\"docker-open\",\"cleanup\":{\"idleMinutes\":5}}}");
        Files.writeString(drafts.permissionsDir().resolve("safe.json"),
                "{\"tools\":[\"read\"],\"sandbox\":{\"kind\":\"docker-isolated\"}}");

        assertEquals(List.of("role-kind:open", "role-cleanup:open"), warningIds());
    }

    @Test
    void standardAddsTheWeakerDefaultsThatQuickDoesNotList() throws Exception {
        drafts.save(Map.of("sandbox", MAPPER.readTree("{\"docker\":{\"allowInsecure\":true}}")));

        drafts.saveChoices(new WizardChoices("cli", new WizardChoices.Store("directory", dir.resolve("t").toString(), null), "quick", null, null, null, null, null));
        assertEquals(List.of("level"), warningIds());

        drafts.saveChoices(new WizardChoices("cli", new WizardChoices.Store("directory", dir.resolve("t").toString(), null), "standard", null, null, null, null, null));
        assertEquals(List.of("level", "allow-insecure"), warningIds());
    }

    @Test
    void literalSecretsAreListedAtEveryLevel() throws Exception {
        drafts.saveChoices(new WizardChoices("cli", new WizardChoices.Store("directory", dir.resolve("t").toString(), null), "quick", null, null, null, null, null));
        drafts.save(Map.of("providers", MAPPER.readTree("[{\"name\":\"p\",\"type\":\"openai\",\"apiKey\":\"sk-literal\"}]")));

        assertEquals(List.of("level", "literal-secret:providers.p.apiKey"), warningIds());
    }

    @Test
    void diffAgainstExistingTargetReportsChangedSection() throws Exception {
        Path target = dir.resolve("t");
        Files.createDirectories(target);
        Files.writeString(target.resolve("settings.json"), "{\"sandbox\":{\"docker\":{\"profile\":\"standard\"}}}");
        drafts.saveChoices(new WizardChoices("cli", new WizardChoices.Store("directory", target.toString(), null), "hardened", null, null, null, null, null));
        drafts.save(Map.of("sandbox", MAPPER.readTree("{\"docker\":{\"profile\":\"hardened\"}}")));

        JsonNode review = Review.build(drafts, null);

        assertEquals("files", review.at("/target/kind").asText());
        assertEquals("sandbox", review.at("/sections/changed/0").asText());
        assertTrue(review.at("/warnings").isArray());
        assertEquals(0, review.at("/warnings").size());
    }

    @Test
    void hardenedWarnsOnDockerValuesSetWeakerThanTheGuide() throws Exception {
        drafts.saveChoices(new WizardChoices("web", new WizardChoices.Store("directory", dir.resolve("t").toString(), null), "hardened", "password", null, null, null, null));
        drafts.save(Map.of("sandbox", MAPPER.readTree("{\"docker\":{\"profile\":\"hardened\",\"scope\":\"user\","
                + "\"network\":\"default\",\"user\":\"root\",\"pidsLimit\":4096,\"memory\":\"4g\",\"cpus\":\"8\"}}")));

        assertEquals(List.of("docker-scope", "docker-network", "docker-user", "docker-pids", "docker-memory", "docker-cpus"),
                warningIds());

        drafts.save(Map.of("sandbox", MAPPER.readTree("{\"docker\":{\"profile\":\"hardened\",\"scope\":\"chat\","
                + "\"network\":\"none\",\"user\":\"1000:1000\",\"pidsLimit\":128,\"memory\":\"256m\",\"cpus\":\"0.5\"}}")));
        assertEquals(List.of(), warningIds());
    }

    @Test
    void hardenedWarnsOnARoleWithNetworkOrAUserScopeChoice() throws Exception {
        drafts.saveChoices(new WizardChoices("web", new WizardChoices.Store("directory", dir.resolve("t").toString(), null), "hardened", "password", null, null, null, null));
        drafts.save(Map.of("sandbox", MAPPER.readTree("{\"docker\":{\"profile\":\"hardened\"}}")));
        Files.createDirectories(drafts.permissionsDir());
        Files.writeString(drafts.permissionsDir().resolve("dev.json"),
                "{\"tools\":[\"read\"],\"sandbox\":{\"kind\":\"docker-isolated\",\"network\":\"default\",\"scopes\":[\"chat\",\"user\"]}}");

        assertEquals(List.of("role-scope:dev", "role-network:dev"), warningIds());
    }

    @Test
    void hardenedWarnsOnDemoAndDefaultPasswords() throws Exception {
        drafts.saveChoices(new WizardChoices("web", new WizardChoices.Store("directory", dir.resolve("t").toString(), null), "hardened", "password", null, null, null, null));
        drafts.save(Map.of("sandbox", MAPPER.readTree("{\"docker\":{\"profile\":\"hardened\"}}")));
        drafts.users().create("admin", "Admin", "admin", PasswordHasher.hash("admin123"), null);
        drafts.users().create("bob", "Bob", "admin", PasswordHasher.hash("bob"), null);
        drafts.users().create("carol", "Carol", "admin", PasswordHasher.hash("a-real-passphrase"), null);

        assertEquals(List.of("known-password:admin", "known-password:bob"), warningIds().stream().sorted().toList());
    }

    @Test
    void aLiteralSecretOutsideTheSourceListsIsListedToo() throws Exception {
        drafts.saveChoices(new WizardChoices("cli", new WizardChoices.Store("directory", dir.resolve("t").toString(), null), "quick", null, null, null, null, null));
        drafts.save(Map.of("sandbox", MAPPER.readTree("{\"docker\":{\"trustStorePassword\":\"changeit\"}}")));

        assertEquals(List.of("level", "literal-secret:sandbox.docker.trustStorePassword"), warningIds());

        drafts.save(Map.of("sandbox", MAPPER.readTree("{\"docker\":{\"trustStorePassword\":\"${TRUST_PASSWORD}\"}}")));
        assertEquals(List.of("level"), warningIds());
    }
}
