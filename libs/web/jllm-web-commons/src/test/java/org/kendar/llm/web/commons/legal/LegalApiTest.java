package org.kendar.llm.web.commons.legal;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.hooks.HookResult;
import org.kendar.llm.harness.identity.Principal;
import org.kendar.llm.harness.identity.UserLifecycle;
import org.kendar.llm.harness.settings.FileSettingsSink;
import org.kendar.llm.web.commons.ApiException;
import org.kendar.llm.web.commons.Cookies;
import org.kendar.llm.web.commons.Gate;
import org.kendar.llm.web.commons.MaintenanceState;
import org.kendar.llm.web.commons.WebAuthentication;
import org.kendar.llm.web.commons.limits.RateLimits;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** E26: legal pages from markdown files, acceptance as an AUDIT event, blocking until the text is accepted again. */
class LegalApiTest {

    private record U(String id) implements Principal {
        @Override
        public boolean admin() {
            return false;
        }
    }

    @TempDir
    Path dir;

    private final List<String> events = new ArrayList<>();

    private LegalApi api(LegalPages pages) {
        return new LegalApi(pages, new FileSettingsSink(dir.resolve("s.json")),
                ctx -> {
                    events.add(ctx.input().path("action").asText() + "|" + ctx.input().path("actor").asText() + "|"
                            + ctx.input().path("detail").asText());
                    return HookResult.allow();
                },
                Clock.systemUTC(), "abuse@example.com");
    }

    @Test
    void enabledWithoutPagesFailsTheStartAndDisabledShowsNothing() {
        assertThrows(IllegalStateException.class, () -> new LegalPages(true, dir, null));
        assertThrows(IllegalStateException.class, () -> new LegalPages(true, null, null));
        assertThrows(IllegalArgumentException.class, () -> new LegalPages(false, dir, "bad version!"));
        LegalApi off = api(LegalPages.disabled());
        assertFalse((Boolean) off.view().get("enabled"));
        assertFalse(off.required(new U("rita")));
    }

    @Test
    void acceptanceIsRecordedAsAuditWithVersionAndHashAndAskedAgainWhenTheTextChanges() throws Exception {
        Files.writeString(dir.resolve("terms.md"), "# Terms\nplaceholder");
        Files.writeString(dir.resolve("privacy.md"), "# Privacy\nplaceholder");
        LegalApi api = api(new LegalPages(true, dir, null));
        U rita = new U("rita");
        var view = api.view();
        assertEquals(2, ((List<?>) view.get("pages")).size());
        assertEquals("abuse@example.com", view.get("abuseContact"));
        String hash = (String) view.get("hash");
        assertTrue(api.required(rita));

        assertEquals(409, assertThrows(ApiException.class, () -> api.accept(Map.of("hash", "stale"), rita)).status());
        assertTrue(api.required(rita), "a refused accept records nothing");
        api.accept(Map.of("hash", hash), rita);
        assertFalse(api.required(rita));
        assertEquals(1, events.size());
        assertTrue(events.get(0).startsWith("legal.accept|rita|version=" + view.get("version") + " hash=" + hash), events.get(0));

        // the text changes: asked again (the file is read again without a restart)
        Files.writeString(dir.resolve("terms.md"), "# Terms\nchanged placeholder");
        assertTrue(api.required(rita));
        assertNotEquals(hash, api.view().get("hash"));
        assertFalse(api.required(null));
    }

    @Test
    void aFixedVersionIsShownAndTheRecordGoesWithTheUser() throws Exception {
        Files.writeString(dir.resolve("cookies.md"), "# Cookies\nplaceholder");
        LegalApi api = api(new LegalPages(true, dir, "2026-12"));
        UserLifecycle lifecycle = new UserLifecycle();
        api.register(lifecycle);
        U rita = new U("rita");
        api.accept(Map.of("hash", api.view().get("hash")), rita);
        assertEquals("2026-12", api.status(rita).get("acceptedVersion"));
        assertTrue(lifecycle.drop("rita").complete());
        assertTrue(api.required(rita), "the record is gone");
        assertNull(api.status(rita).get("acceptedVersion"));
    }

    @Test
    void theGateBlocksEverythingButTheAcceptScreen() throws Exception {
        Files.writeString(dir.resolve("terms.md"), "# Terms\nplaceholder");
        LegalApi api = api(new LegalPages(true, dir, null));
        WebAuthentication auth = new WebAuthentication() {
            @Override
            public Optional<Principal> current(Cookies cookies) {
                return Optional.empty();
            }

            @Override
            public Set<String> openPaths() {
                return Set.of("/api/login");
            }
        };
        var harness = org.kendar.llm.web.commons.FixturesAccess.harness(dir.resolve("h"));
        Gate gate = new Gate(auth, (u, c) -> true, harness.sessions(), RateLimits.NONE, MaintenanceState.none()).legal(api);
        U rita = new U("rita");
        assertTrue(gate.isOpen("/api/legal"), "the pages are public");
        var blocked = gate.decide("/api/chat", rita);
        assertEquals(403, blocked.status());
        assertEquals(LegalApi.REQUIRED, blocked.message());
        for (String p : LegalApi.PATHS) assertTrue(gate.decide(p, rita).allowed(), p);
        api.accept(Map.of("hash", api.view().get("hash")), rita);
        assertTrue(gate.decide("/api/chat", rita).allowed());
    }
}
