package org.kendar.llm.setup.draft;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.kendar.llm.harness.identity.RoleRepository;
import org.kendar.llm.setup.SetupException;
import org.kendar.llm.web.users.FileRoleRepository;
import org.kendar.llm.web.users.FileUserRepository;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public final class DraftService {

    public static final String OVERWRITE_CODE = "overwrite_confirmation_required";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final DraftStore store;
    private final Path workdir;
    private final Path home;
    private final Clock clock;

    public DraftService(DraftStore store, Path workdir, Path home, Clock clock) {
        this.store = store;
        this.workdir = workdir;
        this.home = home;
        this.clock = clock;
    }

    public synchronized Optional<DraftSummary> summary() {
        return store.meta().map(meta -> new DraftSummary(meta, List.copyOf(store.sections().keySet())));
    }

    public List<Path> jllmDirectories() {
        return StartSources.jllmDirectories(workdir, home);
    }

    public synchronized DraftMeta start(StartRequest request) {
        StartSource source = StartSource.parse(request.source());
        Optional<DraftMeta> existing = store.meta();
        if (source == StartSource.LAST_DRAFT) {
            return existing.orElseThrow(() -> SetupException.badRequest("There is no saved draft to load"));
        }
        if (existing.isPresent() && !request.confirmOverwrite()) {
            throw SetupException.conflict(OVERWRITE_CODE, overwriteWarning(existing.get()));
        }
        StartSources.Loaded loaded = load(source, request);
        Instant now = clock.instant();
        if (existing.isPresent()) {
            store.backup(now);
        }
        DraftMeta meta = new DraftMeta(source.key(), loaded.origin(), now.toString());
        store.write(meta, loaded.sections());
        store.clearChoices();
        store.clearPeople();
        PeopleImport.roles(roles(), loaded.roles());
        PeopleImport.users(users(), loaded.users());
        return meta;
    }

    public synchronized Map<String, JsonNode> sections() {
        return store.sections();
    }

    public Path root() {
        return store.root();
    }

    public Path permissionsDir() {
        return store.permissionsDir();
    }

    public Path usersDir() {
        return store.usersDir();
    }

    /** Roles of the draft, in the file-store layout jllm reads. */
    public RoleRepository roles() {
        return new FileRoleRepository(store.permissionsDir(), MAPPER);
    }

    /** Users of the draft, in the file-store layout jllm reads. */
    public FileUserRepository users() {
        return new FileUserRepository(store.usersDir(), MAPPER, roles());
    }

    public synchronized Optional<WizardChoices> choices() {
        return store.choices();
    }

    public synchronized void saveChoices(WizardChoices choices) {
        requireDraft();
        store.writeChoices(choices);
    }

    public synchronized DraftMeta save(Map<String, JsonNode> sections) {
        DraftMeta current = requireDraft();
        sections.keySet().forEach(StartSources::checkSection);
        if (sections.values().stream().anyMatch(value -> value == null || value.isNull())) {
            throw SetupException.badRequest("Every settings section needs a value");
        }
        DraftMeta updated = new DraftMeta(current.source(), current.origin(), clock.instant().toString());
        store.write(updated, new LinkedHashMap<>(sections));
        return updated;
    }

    private DraftMeta requireDraft() {
        return store.meta().orElseThrow(() -> SetupException.conflict("no_draft", "Start a draft before saving it"));
    }

    private StartSources.Loaded load(StartSource source, StartRequest request) {
        return switch (source) {
            case DIRECTORY -> StartSources.fromDirectory(directory(request));
            case SQL -> StartSources.fromSql(request.jdbcUrl(), request.user(), request.password());
            case EMPTY -> new StartSources.Loaded("empty", new LinkedHashMap<>());
            case LAST_DRAFT -> throw new IllegalStateException("LAST_DRAFT is not loaded from a source");
        };
    }

    private Path directory(StartRequest request) {
        if (request.directory() != null && !request.directory().isBlank()) {
            return Path.of(request.directory().strip());
        }
        return jllmDirectories().stream()
                .filter(StartSources::hasSettings)
                .findFirst()
                .orElseThrow(() -> SetupException.badRequest("No jllm settings found in the project or in the home folder"));
    }

    private static String overwriteWarning(DraftMeta existing) {
        return "Starting from another source replaces the saved draft (" + existing.origin()
                + ", saved " + existing.savedAt() + "). The current draft is copied to backups/ first. Confirm to continue.";
    }
}
