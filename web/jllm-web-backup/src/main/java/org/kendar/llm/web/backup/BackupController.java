package org.kendar.llm.web.backup;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import org.kendar.llm.harness.identity.Principal;
import org.kendar.llm.web.commons.ApiException;
import org.kendar.llm.web.commons.MaintenanceState;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The backup API. {@code GET /api/maintenance} is public (the sign-in page and the banner show the message); everything
 * under {@code /api/admin} is behind the admin gate:
 * <ul>
 *   <li>{@code POST /api/admin/backup}: {@code {sections, includeChats, includeFiles, includeSecrets, encryptArchive, passphrase}};
 *   streams the zip. {@code POST /api/admin/backups}: the same body, writes it to the backup directory (201).</li>
 *   <li>{@code GET /api/admin/backups}, {@code GET|DELETE /api/admin/backups/{id}}: the backups kept on the server.</li>
 *   <li>{@code POST /api/admin/restore/validate}: the dry run of a server backup ({@code ?source=<id>}) or of an
 *   uploaded zip (the request body); the passphrase travels in {@code X-Backup-Passphrase}.</li>
 *   <li>{@code POST /api/admin/restore}: {@code {source, mode, leaveMaintenance, passphrase, skip, confirm:"RESTORE"}}
 *   starts it (202, task id); {@code GET /api/admin/restore/{task}} its progress.</li>
 *   <li>{@code GET|PUT /api/admin/maintenance}: {@code {mode:"on"|"off", message}}.</li>
 * </ul>
 */
@RestController
@RequestMapping("/api")
public class BackupController {

    static final String CONFIRM = "RESTORE";

    private final BackupService service;
    private final long maxUpload;

    public BackupController(BackupService service, long maxUpload) {
        this.service = service;
        this.maxUpload = maxUpload;
    }

    private static String actor(HttpServletRequest request) {
        return request.getAttribute(Principal.ATTR) instanceof Principal p ? p.id() : "system";
    }

    // ---- maintenance

    @GetMapping("/maintenance")
    public Map<String, Object> publicState() {
        return service.maintenance().json();
    }

    @GetMapping("/admin/maintenance")
    public Map<String, Object> maintenance() {
        return service.maintenance().json();
    }

    @PutMapping("/admin/maintenance")
    public ResponseEntity<Map<String, Object>> setMaintenance(@RequestBody Map<String, Object> body, HttpServletRequest request) {
        String mode = String.valueOf(body.get("mode")).toLowerCase(java.util.Locale.ROOT);
        String message = body.get("message") == null ? null : String.valueOf(body.get("message"));
        if (message != null && message.length() > 500) throw new ApiException(400, "The message is longer than 500 characters");
        switch (mode) {
            case "on" -> {
                service.enterMaintenanceAsync(actor(request), message);
                return ResponseEntity.accepted().body(service.maintenance().json());
            }
            case "off" -> {
                service.leaveMaintenance(actor(request));
                return ResponseEntity.ok(service.maintenance().json());
            }
            default -> throw new ApiException(400, "mode must be \"on\" or \"off\"");
        }
    }

    // ---- backup

    private static BackupRequest backupRequest(JsonNode body) {
        JsonNode b = body == null ? com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode() : body;
        boolean secrets = b.path("includeSecrets").asBoolean(false);
        String pass = b.hasNonNull("passphrase") ? b.get("passphrase").asText() : null;
        boolean wholeArchive = b.path("encryptArchive").asBoolean(false);
        if ((secrets || wholeArchive) && (pass == null || pass.length() < 8)) {
            throw new ApiException(400, "includeSecrets and encryptArchive need a passphrase of at least 8 characters");
        }
        Set<String> sections = new LinkedHashSet<>();
        b.path("sections").forEach(s -> sections.add(s.asText()));
        for (String s : sections) if (!BackupRequest.CONFIG.contains(s)) throw new ApiException(400, "Unknown section " + s);
        return new BackupRequest(secrets, pass == null ? null : pass.toCharArray(), wholeArchive, b.path("includeChats").asBoolean(false),
                b.path("includeFiles").asBoolean(false), sections);
    }

    /** Streams the archive to the caller. */
    @PostMapping("/admin/backup")
    public ResponseEntity<StreamingResponseBody> backup(@RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        BackupRequest req = backupRequest(body);
        String actor = actor(request);
        StreamingResponseBody stream = out -> service.backup(out, req, actor);
        return ResponseEntity.ok().contentType(MediaType.parseMediaType("application/zip"))
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(req.encryptArchive() ? "jllm-backup.zip.enc" : "jllm-backup.zip", StandardCharsets.UTF_8).build().toString())
                .body(stream);
    }

    /** Writes the archive into the backup directory ({@code jllm.backup.dir}) and answers its entry. */
    @PostMapping("/admin/backups")
    public ResponseEntity<BackupService.Info> backupOnServer(@RequestBody(required = false) JsonNode body, HttpServletRequest request) throws IOException {
        return ResponseEntity.status(201).body(service.backupToServer(backupRequest(body), actor(request), BackupService.PREFIX));
    }

    @GetMapping("/admin/backups")
    public Map<String, Object> backups() throws IOException {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("dir", service.dir().toString());
        out.put("storeKind", service.storeKind());
        out.put("backups", service.list());
        return out;
    }

    @GetMapping("/admin/backups/{id}")
    public ResponseEntity<StreamingResponseBody> download(@PathVariable String id) throws IOException {
        Path p = service.path(id);
        StreamingResponseBody body = out -> {
            try (var in = Files.newInputStream(p)) {
                in.transferTo(out);
            }
        };
        return ResponseEntity.ok().contentType(MediaType.parseMediaType("application/zip")).contentLength(Files.size(p))
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(id + ".zip", StandardCharsets.UTF_8).build().toString())
                .body(body);
    }

    @DeleteMapping("/admin/backups/{id}")
    public ResponseEntity<Void> delete(@PathVariable String id, HttpServletRequest request) throws IOException {
        service.delete(id, actor(request));
        return ResponseEntity.noContent().build();
    }

    // ---- restore

    @PostMapping("/admin/restore/validate")
    public Map<String, Object> validate(@RequestParam(required = false) String source,
                                        @RequestParam(defaultValue = "replace") String mode,
                                        @RequestParam(required = false) List<String> skip,
                                        @RequestHeader(value = "X-Backup-Passphrase", required = false) String passphrase,
                                        HttpServletRequest request) throws IOException {
        String src = source;
        if (src == null || src.isBlank()) src = service.saveUpload(request.getInputStream(), maxUpload);
        RestoreRequest req = restoreRequest(mode, false, passphrase, skip);
        BackupService.Report report = service.validate(service.source(src), req, actor(request));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("source", src);
        out.put("report", report);
        return out;
    }

    @PostMapping("/admin/restore")
    public ResponseEntity<Map<String, Object>> restore(@RequestBody JsonNode body, HttpServletRequest request) {
        if (!CONFIRM.equals(body.path("confirm").asText())) throw new ApiException(400, "Type " + CONFIRM + " to confirm the restore");
        List<String> skip = new java.util.ArrayList<>();
        body.path("skip").forEach(s -> skip.add(s.asText()));
        RestoreRequest req = restoreRequest(body.path("mode").asText("replace"), body.path("leaveMaintenance").asBoolean(true),
                body.hasNonNull("passphrase") ? body.get("passphrase").asText() : null, skip);
        BackupService.Task t = service.startRestore(service.source(body.path("source").asText(null)), req, actor(request));
        return ResponseEntity.accepted().body(t.json());
    }

    @GetMapping("/admin/restore/{task}")
    public Map<String, Object> task(@PathVariable String task) {
        return service.task(task).json();
    }

    private static RestoreRequest restoreRequest(String mode, boolean leave, String passphrase, List<String> skip) {
        if (!mode.equals("replace") && !mode.equals("merge")) throw new ApiException(400, "mode must be replace or merge");
        return new RestoreRequest(mode, leave, passphrase == null || passphrase.isEmpty() ? null : passphrase.toCharArray(),
                skip == null ? Set.of() : new LinkedHashSet<>(skip));
    }
}
