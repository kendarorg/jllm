package org.kendar.llm.setup.apply;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.setup.draft.DraftService;
import org.kendar.llm.setup.draft.DraftStore;
import org.kendar.llm.setup.draft.StartRequest;
import org.kendar.llm.setup.draft.WizardChoices;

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
        drafts = new DraftService(new DraftStore(dir.resolve("draft")), dir.resolve("project"), dir.resolve("home"), Clock.systemUTC());
        drafts.start(new StartRequest("empty", null, null, null, null, false));
    }

    private List<String> warningIds() {
        return Review.warnings(drafts).stream().map(Review.Warning::id).toList();
    }

    @Test
    void quickStartWarnsAboutLevel() {
        drafts.saveChoices(new WizardChoices("cli", new WizardChoices.Store("directory", dir.resolve("t").toString()), "quick", null, null, null));
        assertEquals(List.of("level"), warningIds());
    }

    @Test
    void hardenedWarnsOnWeakRoleKindAndCleanupOverride() throws Exception {
        drafts.saveChoices(new WizardChoices("web", new WizardChoices.Store("directory", dir.resolve("t").toString()), "hardened", "password", null, null));
        drafts.save(Map.of("sandbox", MAPPER.readTree("{\"docker\":{\"profile\":\"hardened\"}}")));
        Files.createDirectories(drafts.permissionsDir());
        Files.writeString(drafts.permissionsDir().resolve("open.json"),
                "{\"tools\":[\"read\"],\"sandbox\":{\"kind\":\"docker-open\",\"cleanup\":{\"idleMinutes\":5}}}");
        Files.writeString(drafts.permissionsDir().resolve("safe.json"),
                "{\"tools\":[\"read\"],\"sandbox\":{\"kind\":\"docker-isolated\"}}");

        assertEquals(List.of("role-kind:open", "role-cleanup:open"), warningIds());
    }

    @Test
    void diffAgainstExistingTargetReportsChangedSection() throws Exception {
        Path target = dir.resolve("t");
        Files.createDirectories(target);
        Files.writeString(target.resolve("settings.json"), "{\"sandbox\":{\"docker\":{\"profile\":\"standard\"}}}");
        drafts.saveChoices(new WizardChoices("cli", new WizardChoices.Store("directory", target.toString()), "hardened", null, null, null));
        drafts.save(Map.of("sandbox", MAPPER.readTree("{\"docker\":{\"profile\":\"hardened\"}}")));

        JsonNode review = Review.build(drafts);

        assertEquals("files", review.at("/target/kind").asText());
        assertEquals("sandbox", review.at("/sections/changed/0").asText());
        assertTrue(review.at("/warnings").isArray());
        assertEquals(0, review.at("/warnings").size());
    }
}
