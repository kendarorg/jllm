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
    private final SetupFile setup;
    private final Path workdir;
    private final Path home;
    private final Clock clock;

    public DraftService(DraftStore store, SetupFile setup, Path workdir, Path home, Clock clock) {
        this.store = store;
        this.setup = setup;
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
        // roles and users are imported into a staging folder first: a source that fails to import leaves the draft as it was
        Path stage = store.newStage();
        try {
            RoleRepository stagedRoles = new FileRoleRepository(stage.resolve("permissions"), MAPPER);
            try {
                PeopleImport.roles(stagedRoles, loaded.roles());
                PeopleImport.users(new FileUserRepository(stage.resolve("users"), MAPPER, stagedRoles), loaded.users());
            } catch (IllegalArgumentException | java.util.NoSuchElementException e) {
                throw SetupException.badRequest("Cannot import the roles and users of the source: " + e.getMessage());
            }
            Instant now = clock.instant();
            if (existing.isPresent()) {
                store.backup(now);
            }
            DraftMeta meta = new DraftMeta(source.key(), loaded.origin(), now.toString(), null);
            // setup.json keeps the last choices: a new source starts from them, group 0 changes them
            store.write(meta, loaded.sections());
            store.replacePeople(stage);
            if (source == StartSource.PRESET) {
                setup.writeChoices(presetChoices(Presets.find(request.preset())));
            }
            return meta;
        } finally {
            DraftStore.deleteQuietly(stage);
        }
    }

    /** Records that the draft changed outside its settings sections (roles, users, choices). */
    public synchronized void touch() {
        DraftMeta current = requireDraft();
        store.writeMeta(new DraftMeta(current.source(), current.origin(), clock.instant().toString(),
                current.appliedVersion()));
    }

    /**
     * Records that apply wrote the draft as it is now.
     *
     * @param jdbcUrl the JDBC URL apply wrote to, already without password parameters; null for a file target
     */
    public synchronized void markApplied(String jdbcUrl) {
        DraftMeta current = requireDraft();
        if (jdbcUrl != null) {
            WizardChoices choices = setup.choices().orElse(WizardChoices.NONE);
            WizardChoices.Store target = choices.store();
            setup.writeChoices(choices.withStore(new WizardChoices.Store(
                    target == null ? "sql" : target.kind(), target == null ? null : target.directory(), jdbcUrl)));
        }
        store.writeMeta(new DraftMeta(current.source(), current.origin(), current.savedAt(), current.savedAt()));
    }

    public synchronized Optional<DraftMeta> meta() {
        return store.meta();
    }

    public synchronized Map<String, JsonNode> sections() {
        return store.sections();
    }

    public Path root() {
        return store.root();
    }

    /** The folder the setup was started in. */
    public Path workdir() {
        return workdir;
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
        return setup.choices();
    }

    /** The file the choices and run options are kept in ({@code setup.json}). */
    public Path setupFile() {
        return setup.file();
    }

    public SetupFile.Run run() {
        return setup.run();
    }

    /** Saves the run options of group 8: they do not change what apply writes, so the draft stays applied. */
    public synchronized void saveRun(SetupFile.Run run) {
        setup.writeRun(run);
    }

    /** The public URL of jllm-web: the one of the OIDC sign-in, else the one given in group 2; null when not given. */
    public synchronized String publicUrl() {
        String signIn = signInPublicUrl();
        return signIn != null ? signIn : setup.publicUrl().orElse(null);
    }

    /** The public URL group 0 asks for the OIDC sign-in; null without it. */
    public synchronized String signInPublicUrl() {
        WizardChoices c = setup.choices().orElse(WizardChoices.NONE);
        boolean oidc = c.oidc() != null && c.authMode() != null && !"password".equals(c.authMode());
        return oidc ? c.oidc().publicUrl() : null;
    }

    /** Saves the public URL of group 2: it goes into the start command, so the draft stays applied. */
    public synchronized void savePublicUrl(String publicUrl) {
        requireDraft();
        setup.writePublicUrl(publicUrl);
    }

    public synchronized void saveChoices(WizardChoices choices) {
        requireDraft();
        setup.writeChoices(choices);
        touch();
    }

    /** Saves the jars of the run command: they do not change what apply writes, so the draft stays applied. */
    public synchronized void saveJars(String webJar, String cliJar) {
        requireDraft();
        setup.writeChoices(setup.choices().orElse(WizardChoices.NONE).withJars(webJar, cliJar));
    }

    public synchronized DraftMeta save(Map<String, JsonNode> sections) {
        DraftMeta current = requireDraft();
        sections.keySet().forEach(StartSources::checkSection);
        if (sections.values().stream().anyMatch(value -> value == null || value.isNull())) {
            throw SetupException.badRequest("Every settings section needs a value");
        }
        DraftMeta updated = new DraftMeta(current.source(), current.origin(), clock.instant().toString(),
                current.appliedVersion());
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
            case PRESET -> Presets.load(Presets.find(request.preset()));
            case EMPTY -> new StartSources.Loaded("empty", new LinkedHashMap<>());
            case LAST_DRAFT -> throw new IllegalStateException("LAST_DRAFT is not loaded from a source");
        };
    }

    /**
     * The interface, level and auth mode of the preset. The store is the last folder chosen, else the project
     * {@code .jllm} folder: a preset never writes to SQL.
     */
    private WizardChoices presetChoices(Presets.Preset preset) {
        WizardChoices previous = setup.choices().orElse(WizardChoices.NONE);
        WizardChoices.Store last = previous.store();
        String directory = last != null && last.directory() != null ? last.directory()
                : jllmDirectories().get(0).toAbsolutePath().normalize().toString();
        WizardChoices.Store target = new WizardChoices.Store("directory", directory, last == null ? null : last.jdbcUrl());
        boolean web = "web".equals(preset.ui());
        return previous.withStart(preset.ui(), target, preset.level(), web ? "password" : null, null);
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
