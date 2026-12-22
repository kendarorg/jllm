package org.kendar.llm.web.backup;

import com.fasterxml.jackson.databind.JsonNode;
import org.kendar.llm.harness.audit.AuditWriteException;
import org.kendar.llm.harness.identity.Role;
import org.kendar.llm.harness.identity.User;
import org.kendar.llm.harness.llm.ProviderCatalog;
import org.kendar.llm.harness.settings.FolderTrust;
import org.kendar.llm.harness.settings.HarnessSettings;
import org.kendar.llm.harness.settings.HarnessSettingsLoader;
import org.kendar.llm.web.commons.ApiException;
import org.kendar.llm.web.commons.admin.LiteLlmKeys;
import org.kendar.llm.web.commons.MaintenanceState;
import org.kendar.llm.web.commons.admin.AdminAudit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Backup and restore of a web installation: the archive ({@link Archive}), the dry run ({@link #validate}), the
 * restore procedure ({@link #startRestore}) with the maintenance mode around it, the backups kept in
 * {@code jllm.backup.dir} and their retention ({@code jllm.backup.keep}). Everything is read and written through the
 * repository interfaces ({@link Stores}), so the same code serves the file and the SQL store; an archive restores
 * only into the store kind it was taken from.
 *
 * <p>Restore: validate (nothing written), enter maintenance and drain running turns, back up to
 * {@code jllm.backup.dir} (the rollback point), apply the sections, check the invariants (an {@code admin} role, an
 * admin user, every user's role exists), reload the provider catalog, leave maintenance when asked. A failure applies
 * the rollback point and stays in maintenance. The stores are written section by section, not in one transaction.
 */
public final class BackupService {

    private static final Logger log = LoggerFactory.getLogger(BackupService.class);
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,120}");
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC);
    /** Prefix of the backups the schedule and the admin make, and of the rollback points of a restore. */
    public static final String PREFIX = "backup", PRE_RESTORE = "pre-restore";

    private final Stores stores;
    private final MaintenanceState maintenance;
    private final Path dir;
    private final int keep;
    private final int drainSeconds;
    private final String appVersion;
    private final LiteLlmKeys liteLlm;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "jllm-backup");
        t.setDaemon(true);
        return t;
    });
    private final Map<String, Task> tasks = new ConcurrentHashMap<>();
    private volatile String running;
    private final org.kendar.llm.cluster.Cluster cluster;
    /** Cluster keys: the status of a restore task (readable from every node), and the lease of the one restore. */
    static final String TASK = "backup:task:";
    static final String RESTORE_LEASE = "backup:restore";
    private static final java.time.Duration TASK_TTL = java.time.Duration.ofHours(24);
    private static final java.time.Duration LEASE_TTL = java.time.Duration.ofMinutes(1);
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();

    /**
     * @param dir          {@code jllm.backup.dir}: where server backups, uploads and rollback points live
     * @param keep         {@code jllm.backup.keep}: backups of each kind kept (0 = all)
     * @param drainSeconds {@code jllm.maintenance.drain-seconds}: running turns get this long before they are cancelled
     * @param liteLlm      the per-user LiteLLM keys, synced after a restore ({@link LiteLlmKeys#disabled()} when not configured)
     * @param cluster      one restore at a time over every node; the status of a restore readable from every node
     */
    public BackupService(Stores stores, MaintenanceState maintenance, Path dir, int keep, int drainSeconds, String appVersion,
                         LiteLlmKeys liteLlm, org.kendar.llm.cluster.Cluster cluster) {
        this.cluster = cluster;
        this.stores = stores;
        this.maintenance = maintenance;
        this.dir = dir.toAbsolutePath().normalize();
        this.keep = Math.max(0, keep);
        this.drainSeconds = Math.max(0, drainSeconds);
        this.appVersion = appVersion == null ? "dev" : appVersion;
        this.liteLlm = liteLlm == null ? LiteLlmKeys.disabled() : liteLlm;
    }

    public Path dir() {
        return dir;
    }

    public MaintenanceState maintenance() {
        return maintenance;
    }

    public String storeKind() {
        return stores.storeKind();
    }

    // ============================================================================================ sections

    private List<Section> sections(char[] writePassphrase) {
        return List.of(new ConfigSections.SettingsSection(stores), new ConfigSections.RolesSection(stores),
                new ConfigSections.UsersSection(stores), new ConfigSections.SkillsSection(stores),
                new ConfigSections.PluginStorageSection(stores), new DataSections.SecretsSection(stores, writePassphrase),
                new DataSections.ChatsSection(stores), new DataSections.ChatStateSection(stores),
                new DataSections.FilesSection(stores));
    }

    // ============================================================================================ backup

    /** What a finished backup holds. */
    public record Summary(List<String> sections, Map<String, Integer> counts, long filesBytes) {
    }

    /** Streams a backup to {@code out} (a download). The archive is complete only when the stream ends without error. */
    public Summary backup(OutputStream out, BackupRequest req, String actor) throws IOException {
        Summary s = write(out, req, actor);
        AdminAudit.emit(stores.harness(), actor, "backup.create", "download", describe(s));
        return s;
    }

    private Summary write(OutputStream out, BackupRequest req, String actor) throws IOException {
        if ((req.includeSecrets() || req.encryptArchive()) && (req.passphrase() == null || req.passphrase().length == 0)) {
            throw new ApiException(400, "includeSecrets and encryptArchive need a passphrase");
        }
        List<String> done = new ArrayList<>();
        Map<String, Integer> counts = new LinkedHashMap<>();
        Archive.Writer w = new Archive.Writer(req.encryptArchive() ? ArchiveCrypto.encrypt(out, req.passphrase()) : out);
        try {
            for (Section s : sections(req.passphrase())) {
                boolean wanted = switch (s.name()) {
                    case "secrets" -> req.includeSecrets();
                    case "chats", "chat-state" -> req.includeChats();
                    case "files" -> req.includeFiles();
                    default -> req.wants(s.name());
                };
                if (!wanted) continue;
                counts.put(s.name(), s.write(w));
                done.add(s.name());
            }
            w.finish(Instant.now().toString(), actor, appVersion, stores.storeKind(), done, counts);
        } finally {
            w.close();
        }
        return new Summary(done, counts, 0);
    }

    /** One backup kept in the backup directory. */
    public record Info(String id, long bytes, String createdAt, String createdBy, String storeKind, List<String> sections,
                       long filesBytes, String error, boolean encrypted) {
    }

    /** Writes a backup into {@code jllm.backup.dir} (the schedule, the admin button, the rollback point of a restore). */
    public Info backupToServer(BackupRequest req, String actor, String prefix) throws IOException {
        Files.createDirectories(dir);
        Path tmp = Files.createTempFile(dir, ".writing-", ".tmp");
        String id = prefix + "-" + STAMP.format(Instant.now()) + "-" + UUID.randomUUID().toString().substring(0, 6);
        Path target = dir.resolve(id + ".zip");
        try {
            Summary s;
            try (OutputStream out = Files.newOutputStream(tmp)) {
                s = write(out, req, actor);
            }
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE);
            AdminAudit.emit(stores.harness(), actor, "backup.create", id, describe(s) + ", sha256 " + sha256(target));
        } catch (IOException | RuntimeException e) {
            Files.deleteIfExists(tmp);
            AdminAudit.emit(stores.harness(), actor, "backup.failed", id, String.valueOf(e.getMessage()));
            throw e;
        }
        prune(prefix);
        return info(target);
    }

    private static String describe(Summary s) {
        return "sections " + String.join(",", s.sections()) + " " + s.counts();
    }

    private void prune(String prefix) throws IOException {
        if (keep <= 0) return;
        List<Path> mine;
        try (Stream<Path> s = Files.list(dir)) {
            mine = s.filter(p -> p.getFileName().toString().startsWith(prefix + "-") && p.getFileName().toString().endsWith(".zip"))
                    .sorted(java.util.Comparator.comparing((Path p) -> p.getFileName().toString()).reversed()).toList();
        }
        for (int i = keep; i < mine.size(); i++) {
            Files.deleteIfExists(mine.get(i));
            log.info("Backup {} removed (jllm.backup.keep={})", mine.get(i).getFileName(), keep);
        }
    }

    // ============================================================================================ the backups kept

    public List<Info> list() throws IOException {
        if (!Files.isDirectory(dir)) return List.of();
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(p -> p.getFileName().toString().endsWith(".zip") && !p.getFileName().toString().startsWith("."))
                    .sorted(java.util.Comparator.comparing((Path p) -> p.getFileName().toString()).reversed())
                    .map(this::info).toList();
        }
    }

    private Info info(Path p) {
        String id = p.getFileName().toString().replaceFirst("\\.zip$", "");
        long bytes = 0;
        try {
            bytes = Files.size(p);
            if (ArchiveCrypto.isEncrypted(p)) { // the manifest is inside the encryption: nothing to show without the passphrase
                    return new Info(id, bytes, null, null, null, List.of(), 0, null, true);
                }
                try (Archive.Reader r = Archive.Reader.open(p)) {
                    BackupManifest m = r.manifest();
                return new Info(id, bytes, m.createdAt(), m.createdBy(), m.storeKind(), m.sections(), m.filesBytes(), null, false);
            }
        } catch (IOException e) {
            return new Info(id, bytes, null, null, null, List.of(), 0, e.getMessage(), false);
        }
    }

    /** The archive of a backup kept in the directory. @throws ApiException 404 when there is none, 400 for a bad id */
    public Path path(String id) {
        if (id == null || !ID.matcher(id).matches() || id.contains("..")) throw new ApiException(400, "Invalid backup id");
        Path p = dir.resolve(id + ".zip").normalize();
        if (!p.startsWith(dir) || !Files.isRegularFile(p)) throw new ApiException(404, "Unknown backup " + id);
        return p;
    }

    public void delete(String id, String actor) throws IOException {
        Path p = path(id);
        Files.delete(p);
        AdminAudit.emit(stores.harness(), actor, "backup.delete", id, "deleted");
    }

    /** Saves an uploaded archive under an id for the validate and restore calls; the caller bounds {@code in}. */
    public String saveUpload(InputStream in, long maxBytes) throws IOException {
        Path up = dir.resolve("uploads");
        Files.createDirectories(up);
        String id = "upload-" + UUID.randomUUID();
        Path target = up.resolve(id + ".zip");
        try (OutputStream out = Files.newOutputStream(target)) {
            byte[] buf = new byte[64 * 1024];
            long n = 0;
            for (int r = in.read(buf); r >= 0; r = in.read(buf)) {
                n += r;
                if (n > maxBytes) throw new ApiException(413, "The upload is larger than " + maxBytes + " bytes");
                out.write(buf, 0, r);
            }
        } catch (IOException | RuntimeException e) {
            Files.deleteIfExists(target);
            throw e;
        }
        return id;
    }

    /** An archive by source: {@code upload-<uuid>} (uploaded) or the id of a server backup. */
    public Path source(String source) {
        if (source == null || source.isBlank()) throw new ApiException(400, "Name the archive: a server backup id or an upload id");
        if (source.startsWith("upload-")) {
            if (!ID.matcher(source).matches()) throw new ApiException(400, "Invalid upload id");
            Path p = dir.resolve("uploads").resolve(source + ".zip").normalize();
            if (!p.startsWith(dir) || !Files.isRegularFile(p)) throw new ApiException(404, "Unknown upload " + source);
            return p;
        }
        return path(source);
    }

    static String sha256(Path file) throws IOException {
        MessageDigest d = Archive.sha();
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buf = new byte[64 * 1024];
            for (int r = in.read(buf); r >= 0; r = in.read(buf)) d.update(buf, 0, r);
        }
        return HexFormat.of().formatHex(d.digest());
    }

    // ============================================================================================ dry run

    /** The dry run: what a restore would do and why it would be refused. Nothing is written. */
    public record Report(boolean ok, List<String> errors, List<String> warnings, String storeKind, String archiveStoreKind,
                         String createdAt, String createdBy, String appVersion, String sha256, long archiveBytes,
                         long filesBytes, List<Section.Diff> sections, boolean encrypted) {
    }

    public Report validate(Path file, RestoreRequest req, String actor) {
        Path plain = null;
        boolean encrypted = false;
        try {
            encrypted = ArchiveCrypto.isEncrypted(file);
            if (!encrypted) return validate(file, file, false, req, actor);
            plain = unlock(file, req.passphrase());
            return validate(file, plain, true, req, actor);
        } catch (IOException | RuntimeException e) { // no passphrase, wrong passphrase, damaged: nothing was read
            return new Report(false, List.of(String.valueOf(e.getMessage())), List.of(), stores.storeKind(), null, null, null, null,
                    sha256Quiet(file), 0, 0, List.of(), encrypted);
        } finally {
            deleteQuiet(plain, file);
        }
    }

    /** A readable plain zip for {@code file}: itself, or its decrypted copy (to delete after use, see {@link #deleteQuiet}). */
    private Path unlock(Path file, char[] passphrase) throws IOException {
        if (!ArchiveCrypto.isEncrypted(file)) return file;
        Files.createDirectories(dir);
        Path plain = Files.createTempFile(dir, ".unlocked-", ".tmp");
        ArchiveCrypto.decrypt(file, plain, passphrase);
        return plain;
    }

    /** Deletes the decrypted copy; never the archive itself (when unlock returned it, {@code plain == file}). */
    private static void deleteQuiet(Path plain, Path file) {
        try {
            if (plain != null && !plain.equals(file)) Files.deleteIfExists(plain);
        } catch (IOException e) {
            log.warn("Cannot delete {}: {}", plain, e.toString());
        }
    }

    private static String sha256Quiet(Path file) {
        try {
            return sha256(file);
        } catch (IOException e) {
            return null;
        }
    }

    /** The dry run on {@code readable} (the zip: {@code file} itself, or its decrypted copy). */
    private Report validate(Path file, Path readable, boolean encrypted, RestoreRequest req, String actor) {
        List<String> errors = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        List<Section.Diff> diffs = new ArrayList<>();
        BackupManifest m = null;
        String sha = null;
        long bytes = 0;
        try (Archive.Reader r = Archive.Reader.open(readable)) {
            bytes = Files.size(file);
            sha = sha256(file);
            m = r.manifest();
            try {
                r.verify();
            } catch (IOException e) {
                errors.add(e.getMessage());
                return report(errors, warnings, m, sha, bytes, diffs, encrypted);
            }
            if (!stores.storeKind().equals(m.storeKind())) {
                errors.add("The archive was taken from a " + m.storeKind() + " store and this instance uses a " + stores.storeKind()
                        + " store: an archive restores only into the store kind it was taken from");
            }
            Set<String> known = new LinkedHashSet<>();
            sections(null).forEach(s -> known.add(s.name()));
            for (String s : m.sections()) if (!known.contains(s)) errors.add("Unknown section in the archive: " + s);
            Section.Ctx ctx = new Section.Ctx(req.sectionMode(), req.passphrase());
            for (Section s : sections(null)) {
                if (!s.in(r) || req.skips(s.name())) continue;
                try {
                    diffs.add(s.diff(r, ctx));
                } catch (SecretsCrypto.WrongPassphraseException e) {
                    errors.add("secrets: the passphrase does not open the secrets of this archive (skip the section or give the right one)");
                } catch (IOException | RuntimeException e) {
                    errors.add(s.name() + ": " + e.getMessage());
                }
            }
            if (errors.isEmpty()) invariants(r, req, actor, errors, warnings);
            if (m.filesBytes() > 0 && !req.skips("files")) {
                warnings.add("The files section is " + m.filesBytes() + " bytes: the restore writes that much to the workspaces");
            }
            if (m.sections().contains("chats") && !m.sections().contains("files")) {
                warnings.add("The archive has chats but no files: workspaces and uploads are not restored");
            }
        } catch (IOException | RuntimeException e) {
            errors.add(String.valueOf(e.getMessage()));
        }
        return report(errors, warnings, m, sha, bytes, diffs, encrypted);
    }

    private Report report(List<String> errors, List<String> warnings, BackupManifest m, String sha, long bytes, List<Section.Diff> diffs,
                          boolean encrypted) {
        return new Report(errors.isEmpty(), List.copyOf(errors), List.copyOf(warnings), stores.storeKind(),
                m == null ? null : m.storeKind(), m == null ? null : m.createdAt(), m == null ? null : m.createdBy(),
                m == null ? null : m.appVersion(), sha, bytes, m == null ? 0 : m.filesBytes(), List.copyOf(diffs), encrypted);
    }

    /** The state the restore would leave must be usable: an admin role and user, known roles, valid providers. */
    private void invariants(Archive.Reader r, RestoreRequest req, String actor, List<String> errors, List<String> warnings) throws IOException {
        boolean replace = req.sectionMode() == Section.Mode.REPLACE;
        Set<String> roles = new LinkedHashSet<>();
        roles.add(User.ADMIN_ROLE);
        if (!(replace && r.manifest().sections().contains("roles") && !req.skips("roles"))) {
            stores.permissions().roles().forEach(x -> roles.add(x.name()));
        }
        if (r.manifest().sections().contains("roles") && !req.skips("roles")) {
            for (JsonNode n : r.json("roles.json")) roles.add(n.get("name").asText());
        }
        Map<String, String> userRoles = new LinkedHashMap<>();
        boolean usersIn = r.manifest().sections().contains("users") && !req.skips("users");
        if (!(replace && usersIn)) stores.users().all().forEach(u -> userRoles.put(u.id(), u.role()));
        if (usersIn) for (JsonNode n : r.json("users.json")) userRoles.put(n.get("id").asText(), n.get("role").asText());
        for (var e : userRoles.entrySet()) {
            if (!roles.contains(e.getValue())) errors.add("User " + e.getKey() + " has the role " + e.getValue() + ", which would not exist");
        }
        if (userRoles.values().stream().noneMatch(User.ADMIN_ROLE::equals)) errors.add("No user would have the admin role");
        if (actor != null && !"system".equals(actor) && !userRoles.containsKey(actor)) {
            warnings.add("Your own user (" + actor + ") is not in the restored state: you will lose access");
        }
        if (r.manifest().sections().contains("settings") && !req.skips("settings")) {
            JsonNode s = r.json("settings.json");
            JsonNode doc = s.get("document");
            JsonNode stored = s.path("stored");
            JsonNode providers = stored.has("providers") ? stored.get("providers") : doc.path("providers");
            String def = stored.has("defaultProvider") ? stored.path("defaultProvider").asText(null) : doc.path("defaultProvider").asText(null);
            Set<String> names = new LinkedHashSet<>();
            if (providers.isArray()) {
                for (JsonNode p : providers) {
                    if (!names.add(p.path("name").asText())) errors.add("Provider names must be unique: " + p.path("name").asText());
                }
            }
            if (def != null && !def.isBlank() && !names.contains(def) && !ProviderCatalog.isBuiltIn(def)) {
                errors.add("The default provider " + def + " is not defined");
            }
        }
    }

    // ============================================================================================ maintenance

    /** Enters maintenance: new work is refused, running turns get {@code drainSeconds}, the rest is cancelled. */
    public void enterMaintenance(String actor, String message) {
        if (maintenance.mode() == MaintenanceState.Mode.ON) return;
        maintenance.enter(message);
        AdminAudit.emit(stores.harness(), actor, "maintenance.enter", "web", message == null ? "" : message);
        long deadline = System.nanoTime() + drainSeconds * 1_000_000_000L;
        while (anyRunning() && System.nanoTime() < deadline) sleep(250);
        if (anyRunning()) {
            // on every node of a shared cluster: the cancel goes to the node that runs the chat
            for (String chatId : stores.harness().runningChats()) stores.harness().cancel(chatId, true);
            long grace = System.nanoTime() + 10_000_000_000L;
            while (anyRunning() && System.nanoTime() < grace) sleep(250);
        }
        maintenance.on();
        AdminAudit.emit(stores.harness(), actor, "maintenance.on", "web", "drained");
    }

    public void leaveMaintenance(String actor) {
        if (!maintenance.active()) return;
        maintenance.leave();
        AdminAudit.emit(stores.harness(), actor, "maintenance.off", "web", "left");
    }

    /** A run in progress on any node. */
    private boolean anyRunning() {
        return !stores.harness().runningChats().isEmpty();
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Runs {@link #enterMaintenance} in the background (the call that asked returns at once). */
    public void enterMaintenanceAsync(String actor, String message) {
        maintenance.enter(message); // refuses new work right away
        worker.submit(() -> {
            try {
                enterMaintenance(actor, message);
            } catch (RuntimeException e) { // boundary: the state stays entering, the log says why
                log.warn("Entering maintenance failed: {}", e.toString());
            }
        });
    }

    // ============================================================================================ restore

    /** Progress and outcome of a restore. */
    public static final class Task {
        public final String id;
        private volatile String state = "RUNNING";
        private volatile String step = "queued";
        private volatile String message;
        private volatile Report report;
        private volatile String rollbackPoint;
        private volatile Map<String, Object> litellm;

        Task(String id) {
            this.id = id;
        }

        public Map<String, Object> json() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("state", state);
            m.put("step", step);
            if (message != null) m.put("message", message);
            if (rollbackPoint != null) m.put("rollbackPoint", rollbackPoint);
            if (litellm != null) m.put("litellm", litellm);
            if (report != null) m.put("report", report);
            return m;
        }

        public String state() {
            return state;
        }

        public String message() {
            return message;
        }
    }

    public Task task(String id) {
        Task t = tasks.get(id);
        if (t == null) throw new ApiException(404, "Unknown restore task " + id);
        return t;
    }

    /** The status of a restore task, run on this node or on another one ({@link Task#json}). */
    @SuppressWarnings("unchecked")
    public Map<String, Object> taskJson(String id) {
        Task t = tasks.get(id);
        if (t != null) return t.json();
        String stored;
        try {
            stored = cluster.expiring().get(TASK + id).orElse(null);
        } catch (org.kendar.llm.cluster.ClusterUnavailableException e) {
            throw new ApiException(503, "The restore status cannot be read now: the cluster backend is unavailable");
        }
        if (stored == null) throw new ApiException(404, "Unknown restore task " + id);
        try {
            return JSON.readValue(stored, Map.class);
        } catch (IOException e) {
            throw new ApiException(404, "Unknown restore task " + id);
        }
    }

    /** Every second while the restore runs: mirrors the task to the cluster and renews the restore lease. */
    private void publishWhileRunning(Task t) {
        while (!Thread.currentThread().isInterrupted()) {
            publish(t);
            try {
                cluster.locks().renew(RESTORE_LEASE, cluster.nodeId(), LEASE_TTL);
            } catch (RuntimeException e) { // boundary: the lease expires in a minute, the restore goes on
                log.debug("Restore lease not renewed: {}", e.toString());
            }
            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private void publish(Task t) {
        try {
            cluster.expiring().put(TASK + t.id, JSON.writeValueAsString(t.json()), TASK_TTL);
        } catch (IOException | RuntimeException e) { // boundary: the status is best effort, the restore goes on
            log.debug("Restore status not published: {}", e.toString());
        }
    }

    /**
     * Validates, then restores in the background. Refused (409) while another restore runs, (422) when the dry run has
     * errors. Returns the task to poll.
     */
    public synchronized Task startRestore(Path file, RestoreRequest req, String actor) {
        if (running != null) throw new ApiException(409, "A restore is already running (" + running + ")");
        try {
            if (!cluster.locks().acquire(RESTORE_LEASE, cluster.nodeId(), LEASE_TTL)) {
                throw new ApiException(409, "A restore is already running on node "
                        + cluster.locks().owner(RESTORE_LEASE).orElse("?"));
            }
        } catch (org.kendar.llm.cluster.ClusterUnavailableException e) {
            throw new ApiException(503, "A restore cannot start now: the cluster backend is unavailable");
        }
        Report report;
        try {
            report = validate(file, req, actor);
        } catch (RuntimeException e) {
            releaseRestore();
            throw e;
        }
        AdminAudit.emit(stores.harness(), actor, "restore.validate", file.getFileName().toString(),
                (report.ok() ? "ok" : "refused " + report.errors()) + ", sha256 " + report.sha256());
        if (!report.ok()) {
            releaseRestore();
            throw new ApiException(422, "The archive cannot be restored: " + String.join("; ", report.errors()));
        }
        Task t = new Task(UUID.randomUUID().toString());
        t.report = report;
        tasks.put(t.id, t);
        running = t.id;
        Thread publisher = Thread.ofVirtual().name("jllm-restore-status").start(() -> publishWhileRunning(t));
        worker.submit(() -> {
            try {
                run(t, file, req, actor);
            } catch (RuntimeException e) { // boundary: the task reports it
                fail(t, "FAILED", String.valueOf(e), actor, report);
            } finally {
                running = null;
                publisher.interrupt();
                publish(t);
                releaseRestore();
            }
        });
        return t;
    }

    private void releaseRestore() {
        try {
            cluster.locks().release(RESTORE_LEASE, cluster.nodeId());
        } catch (org.kendar.llm.cluster.ClusterUnavailableException e) {
            log.warn("Restore lease not released (it expires in {}): {}", LEASE_TTL, e.getMessage());
        }
    }

    private void run(Task t, Path file, RestoreRequest req, String actor) {
        Report report = t.report;
        AdminAudit.emit(stores.harness(), actor, "restore.start", file.getFileName().toString(),
                "mode " + req.mode() + ", sha256 " + report.sha256());
        Path plain = null;
        try {
            plain = unlock(file, req.passphrase());
            run(t, file, plain, !plain.equals(file), req, actor);
        } catch (IOException | RuntimeException e) {
            fail(t, "FAILED", String.valueOf(e.getMessage()), actor, report);
        } finally {
            deleteQuiet(plain, file);
        }
    }

    /** The restore proper; {@code readable} is the zip (the archive, or its decrypted copy). */
    private void run(Task t, Path file, Path readable, boolean encrypted, RestoreRequest req, String actor) {
        Report report = t.report;
        Info pre = null;
        try (Archive.Reader r = Archive.Reader.open(readable)) {
            t.step = "entering maintenance";
            enterMaintenance(actor, "Restore in progress");
            t.step = "pre-restore backup";
            Set<String> have = new LinkedHashSet<>(r.manifest().sections());
            have.removeAll(req.skip() == null ? Set.of() : req.skip());
            pre = backupToServer(new BackupRequest(have.contains("secrets"), req.passphrase(), encrypted, have.contains("chats"),
                    have.contains("files"), have.isEmpty() ? null : new LinkedHashSet<>(have)), actor, PRE_RESTORE);
            t.rollbackPoint = pre.id();
            Section.Ctx ctx = new Section.Ctx(req.sectionMode(), req.passphrase());
            List<Section> todo = sections(null).stream().filter(s -> s.in(r) && !req.skips(s.name())).toList();
            try {
                for (Section s : todo) {
                    t.step = "applying " + s.name();
                    s.apply(r, ctx);
                }
                for (Section s : todo) s.finish(r, ctx);
                t.step = "checking";
                liveInvariants();
                t.step = "reloading";
                reload();
            } catch (IOException | RuntimeException e) {
                rollback(t, pre, req, actor, e);
                return;
            }
            t.step = "syncing LiteLLM keys";
            t.litellm = syncLiteLlm(actor);
            String message = "Restored from " + file.getFileName();
            try {
                AdminAudit.emit(stores.harness(), actor, "restore.done", file.getFileName().toString(),
                        "sha256 " + report.sha256() + ", rollback point " + pre.id());
            } catch (AuditWriteException e) { // the restore is done: it stays done, the task says what is missing
                log.error("Restore done, not recorded in the audit trail: {}", e.getMessage());
                message += "; not recorded in the audit trail";
            }
            if (req.leaveMaintenance()) {
                try {
                    leaveMaintenance(actor);
                } catch (AuditWriteException e) { // maintenance is off: only its record is missing
                    log.error("Maintenance left, not recorded in the audit trail: {}", e.getMessage());
                    message += "; leaving maintenance not recorded in the audit trail";
                }
            }
            t.message = message;
            t.step = "done";
            t.state = "DONE";
        } catch (IOException | RuntimeException e) {
            fail(t, "FAILED", String.valueOf(e.getMessage()), actor, report);
        }
    }

    /**
     * After a restore: brings the per-user LiteLLM keys to the restored users and roles, best effort. Null when LiteLLM
     * is not configured; else the result of the sync (users, created, updated, failed per user), or why it was skipped.
     * Never throws: a failing proxy does not fail the restore.
     */
    private Map<String, Object> syncLiteLlm(String actor) {
        if (!liteLlm.enabled()) return null;
        try {
            AdminAudit.actor(actor);
            return liteLlm.syncNow(null);
        } catch (ApiException e) { // no provisioned provider: nothing to sync
            return Map.of("skipped", String.valueOf(e.getMessage()));
        } catch (RuntimeException e) { // boundary: the data is restored; the keys follow the next sign-in or the admin sync
            log.warn("The LiteLLM keys were not synced after the restore: {}", e.toString());
            return Map.of("error", String.valueOf(e.getMessage()));
        } finally {
            AdminAudit.actor(null);
        }
    }

    private void rollback(Task t, Info pre, RestoreRequest req, String actor, Exception cause) {
        t.step = "rolling back";
        log.error("Restore failed, applying the rollback point {}", pre.id(), cause);
        Path plain = null;
        try {
            plain = unlock(path(pre.id()), req.passphrase());
        } catch (IOException | RuntimeException e) {
            log.error("Rollback failed", e);
            fail(t, "ROLLBACK_FAILED", "Restore failed (" + cause.getMessage() + ") and the rollback point cannot be opened ("
                    + e.getMessage() + "): restore " + pre.id() + ".zip by hand", actor, t.report);
            return;
        }
        try (Archive.Reader r = Archive.Reader.open(plain)) {
            Section.Ctx ctx = new Section.Ctx(Section.Mode.REPLACE, req.passphrase());
            List<Section> todo = sections(null).stream().filter(s -> s.in(r)).toList();
            for (Section s : todo) s.apply(r, ctx);
            for (Section s : todo) s.finish(r, ctx);
            reload();
            fail(t, "ROLLED_BACK", "Restore failed and was rolled back: " + cause.getMessage(), actor, t.report);
        } catch (IOException | RuntimeException e) {
            log.error("Rollback failed", e);
            fail(t, "ROLLBACK_FAILED", "Restore failed (" + cause.getMessage() + ") and the rollback failed too ("
                    + e.getMessage() + "): restore " + pre.id() + ".zip by hand", actor, t.report);
        } finally {
            deleteQuiet(plain, path(pre.id()));
        }
    }

    private void fail(Task t, String state, String message, String actor, Report report) {
        t.state = state;
        t.step = "stopped";
        t.message = message;
        try {
            AdminAudit.emit(stores.harness(), actor, "restore.failed", t.id, state + ": " + message
                    + (report == null ? "" : ", sha256 " + report.sha256()));
        } catch (AuditWriteException e) { // the task already reports the failure
            log.error("Restore failure not recorded in the audit trail: {}", e.getMessage());
            t.message += "; not recorded in the audit trail";
        }
        // maintenance is never left after a failure: an administrator decides
    }

    /** What must hold in the instance after a restore (not only in the archive). */
    private void liveInvariants() {
        Set<String> roles = new LinkedHashSet<>();
        for (Role r : stores.permissions().roles()) roles.add(r.name());
        boolean admin = false;
        for (User u : stores.users().all()) {
            if (!roles.contains(u.role())) throw new IllegalStateException("User " + u.id() + " has the unknown role " + u.role());
            admin |= User.ADMIN_ROLE.equals(u.role());
        }
        if (!admin) throw new IllegalStateException("No user has the admin role");
    }

    /** The running server follows the restored settings: provider catalog and default provider. */
    private void reload() {
        stores.sink().reload();
        try {
            HarnessSettings settings = HarnessSettingsLoader.loadLayered(stores.sink().over(stores.config().settings()), null,
                    System::getenv, FolderTrust.Prompt.NONE, null, w -> {
                    }, new org.kendar.llm.harness.safety.ContentWarnings());
            stores.harness().reloadProviders(settings.providers(), settings.defaultProvider());
        } catch (RuntimeException e) { // boundary: the data is restored; the provider catalog follows at the next start
            log.warn("The restored providers were not applied to the running server: {}", e.toString());
        }
    }

    public void close() {
        worker.shutdownNow();
    }
}
