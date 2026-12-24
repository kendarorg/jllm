package org.kendar.llm.setup.apply;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.kendar.llm.harness.identity.Role;
import org.kendar.llm.setup.SetupException;
import org.kendar.llm.setup.draft.DraftService;
import org.kendar.llm.setup.draft.WizardChoices;
import org.kendar.llm.setup.group.Secrets;
import org.kendar.llm.snapshot.SnapshotSettings;
import org.kendar.llm.web.commons.admin.SnapshotStoreSettings;
import org.kendar.llm.web.sql.Database;
import org.kendar.llm.web.sql.Dialect;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Group 8, web only: a zip that builds and starts the configured jllm-web with Docker Compose. It holds the jllm-web
 * jar with its {@code lib-ext} (SQL store jars, GraalJS, drivers) and the plugin folder, a Dockerfile, the database
 * filled with the draft as apply writes it (PostgreSQL or MySQL: an init script of the database container; SQLite: a
 * seed file copied to the data volume at the first start), a Caddy TLS proxy, and a {@code .env} with generated
 * secrets. The zip is written into the draft folder (owner-only), never sent through the browser: it is large and
 * holds password hashes and secrets.
 */
public final class DockerBundle {

    /**
     * @param dialect      {@code sqlite}, {@code mysql} or {@code postgres}
     * @param dockerSocket mount the host Docker socket, for roles on a Docker sandbox
     * @param nodes        jllm-web nodes: 1, or 2 to {@value #MAX_NODES} with Redis (cluster) and MinIO (snapshot store)
     */
    public record Options(String dialect, boolean dockerSocket, int nodes) {
    }

    static final int MAX_NODES = 8;

    /** The written zip and what the administrator must know before starting it. */
    public record Result(Path zip, List<String> notes) {
    }

    /** Pinned like {@code docker/web/Dockerfile}; a test keeps them equal. */
    static final String BASE_IMAGE =
            "eclipse-temurin:21.0.9_10-jre-noble@sha256:d3eb69add1874bc785382d6282db53a67841f602a1139dee6c4a1221d8c56568";
    /** Pinned like {@code deploy/compose/compose.yaml}; a test keeps them equal. */
    static final String POSTGRES_IMAGE =
            "postgres:17.7-alpine@sha256:bb377b7239d2774ac8cc76f481596ce96c5a6b5e9d141f6d0a0ee371a6e7c0f2";
    static final String CADDY_IMAGE =
            "caddy:2.10.2-alpine@sha256:4c6e91c6ed0e2fa03efd5b44747b625fec79bc9cd06ac5235a779726618e530d";
    /** The multi-arch index digest of {@code mysql:8.4}; update tag and digest together. */
    static final String MYSQL_IMAGE =
            "mysql:8.4@sha256:2eefa37102820b382a2655dd5f0d3c237dc9e7101881cf8606f0552b134676ac";

    /** The multi-arch index digest of {@code redis:7.4-alpine}; update tag and digest together. */
    static final String REDIS_IMAGE =
            "redis:7.4-alpine@sha256:7f7d30b7fdd09467bac58198a1f166dd69789d348d4fe859cccb20e0cf287fbe";
    /** MinIO community build (MinIO no longer publishes minio/minio); it carries {@code mc} for the bucket init. */
    static final String MINIO_IMAGE = "pgsty/minio:RELEASE.2026-08-04T00-00-00Z"
            + "@sha256:b6bfe7239bfc83fb90d31612d9704d86039dd714f7904b3f1ad68f211e602372";
    static final String S3_USER = "jllm-snapshots";
    static final String S3_BUCKET = "jllm-snapshots";
    static final String S3_SECRET_ENV = "JLLM_S3_SECRET";

    static final String SOCKET_ENV = "DOCKER_SOCKET";
    static final String DOCKER_GID_ENV = "DOCKER_GID";
    static final String MYSQL_TERMS_ENV = "JLLM_ACCEPT_MYSQL_DRIVER_TERMS";
    private static final Set<String> DOCKER_KINDS = Set.of("docker-isolated", "docker-open");
    private static final Pattern ENV_REF = Pattern.compile("\\$\\{([A-Za-z_][A-Za-z0-9_]*)}");
    /** Variables the bundle sets itself: a draft reference to one of them is not listed again. */
    private static final Set<String> OWN_ENV = Set.of("JLLM_HOST", "JLLM_TLS", "JLLM_PUBLIC_URL", "JLLM_HTTP_PORT",
            "JLLM_HTTPS_PORT", "JLLM_TOKEN_KEY", "DB_PASSWORD", "MYSQL_ROOT_PASSWORD", "JLLM_OIDC_ISSUER",
            "JLLM_OIDC_CLIENT_ID", RunCommand.OIDC_SECRET_ENV, SOCKET_ENV, DOCKER_GID_ENV, MYSQL_TERMS_ENV,
            "REDIS_PASSWORD", "S3_SECRET", "JLLM_SNAPSHOT_KEY", S3_SECRET_ENV);
    private static final String LIB_EXT = RunCommand.LIB_EXT;
    /** The GraalJS isolate of another operating system: about 60 MB each, never loaded in the Linux image. */
    static final Pattern OTHER_OS_ISOLATE = Pattern.compile("js-isolate-(darwin|windows)-.*\\.jar");
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC);

    private DockerBundle() {
    }

    /** Writes the zip into {@code <draft>/exports/} and returns its path. */
    public static Result write(DraftService drafts, Options options, Clock clock) {
        WizardChoices choices = drafts.choices().orElse(null);
        Target target = Target.of(choices);
        if (!target.web()) {
            throw SetupException.badRequest("The Docker bundle starts jllm-web: choose the web interface in group 0");
        }
        Dialect dialect = Export.dialect(options.dialect());
        if (options.nodes() < 1 || options.nodes() > MAX_NODES) {
            throw SetupException.badRequest("The web nodes must be between 1 and " + MAX_NODES);
        }
        if (options.nodes() > 1 && dialect == Dialect.SQLITE) {
            throw SetupException.badRequest("Several web nodes share one database: choose PostgreSQL or MySQL, not SQLite");
        }
        Path setupDir = drafts.setupFile().getParent();
        String chosenJar = RunCommand.jar(choices.webJar(), drafts.workdir(), setupDir, "jllm-web");
        if (chosenJar == null || !Files.isRegularFile(Path.of(chosenJar))) {
            throw SetupException.badRequest("Choose the jllm-web jar above: the Docker bundle copies it into the image");
        }
        Path webJar = Path.of(chosenJar).toAbsolutePath().normalize();
        Sources sources = Sources.find(webJar, drafts.workdir(), options.nodes() > 1);
        Plan plan = plan(drafts, choices, dialect, options, sources);
        Map<String, JsonNode> sections = plan.cluster()
                ? Map.of(SnapshotStoreSettings.SECTION, snapshotStore()) : Map.of();

        Path dir = drafts.root().resolve("exports");
        String folder = "jllm-docker-" + dialect.dir();
        Path zip = dir.resolve(folder + "-" + STAMP.format(clock.instant()) + ".zip");
        try {
            Files.createDirectories(dir);
            Path partial = Files.createTempFile(dir, folder, ".part");
            ownerOnly(partial);
            try (OutputStream out = Files.newOutputStream(partial);
                 ZipOutputStream z = new ZipOutputStream(out, StandardCharsets.UTF_8)) {
                Zip w = new Zip(z, folder);
                w.text("README.md", readme(plan));
                w.text("docker-compose.yml", compose(plan));
                w.text(".env", env(plan, choices));
                // files go into the images, never bind-mounted: a remote Docker host cannot mount a local file
                w.text("proxy/Caddyfile", caddyfile(plan));
                w.text("proxy/Dockerfile", "FROM " + CADDY_IMAGE + "\nCOPY Caddyfile /etc/caddy/Caddyfile\n");
                w.text("web/Dockerfile", dockerfile(plan));
                w.file("web/jllm-web.jar", webJar);
                sources.copy(w, "web/" + LIB_EXT);
                if (plan.pluginDir() != null) {
                    w.tree("web/plugins", plan.pluginDir());
                }
                switch (dialect) {
                    case SQLITE -> w.bytes("web/seed/jllm.db", Export.sqliteDatabase(drafts, choices, sections));
                    case POSTGRES, MYSQL -> {
                        w.text("db/10-jllm.sql", Export.sql(drafts, choices, dialect, sections));
                        w.text("db/Dockerfile", "FROM " + (dialect == Dialect.MYSQL ? MYSQL_IMAGE : POSTGRES_IMAGE)
                                + "\nCOPY 10-jllm.sql /docker-entrypoint-initdb.d/10-jllm.sql\n");
                    }
                }
                if (plan.fetchDriver()) {
                    w.text("web/driver.manifest", driverManifest(dialect));
                }
            }
            Files.move(partial, zip);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot write the Docker bundle into " + dir, e);
        }
        return new Result(zip, plan.notes());
    }

    /** The answer of the endpoint. */
    public static ObjectNode json(Result result, boolean opened) {
        ObjectNode out = MAPPER.createObjectNode();
        out.put("path", result.zip().toString());
        out.put("opened", opened);
        out.set("notes", MAPPER.valueToTree(result.notes()));
        return out;
    }

    /** What the files of the bundle are built from. */
    record Plan(Dialect dialect, boolean graal, boolean fetchDriver, Path pluginDir, List<String> dockerRoles,
                boolean socket, boolean allowMissingBwrap, Set<String> envRefs, boolean oidc, String authMode,
                String host, String publicUrl, String dockerGid, int nodes, List<String> notes) {

        boolean cluster() {
            return nodes > 1;
        }

        /** The compose service names of the jllm-web nodes. */
        List<String> webServices() {
            if (nodes == 1) {
                return List.of("jllm-web");
            }
            List<String> out = new ArrayList<>();
            for (int i = 1; i <= nodes; i++) {
                out.add("jllm-web-" + i);
            }
            return out;
        }
    }

    /** The workspace snapshot store of a cluster: the MinIO of the bundle, shared by every node. */
    static JsonNode snapshotStore() {
        ObjectNode json = MAPPER.createObjectNode();
        json.put("backend", "s3");
        ObjectNode s3 = json.putObject("s3");
        s3.put("endpoint", "http://minio:9000");
        s3.put("region", "us-east-1");
        s3.put("bucket", S3_BUCKET);
        s3.put("prefix", "ws/");
        s3.put("accessKey", S3_USER);
        s3.put("secretKey", "env:" + S3_SECRET_ENV);
        s3.put("pathStyle", true);
        json.put("perStep", true);
        // jllm's own strict reader: what it refuses would stop every node at start
        return SnapshotSettings.parse(json).toJson();
    }

    static Plan plan(DraftService drafts, WizardChoices choices, Dialect dialect, Options options, Sources sources) {
        List<String> notes = new ArrayList<>();
        List<String> dockerRoles = new ArrayList<>();
        List<String> networked = new ArrayList<>();
        List<String> sharedLocal = new ArrayList<>();
        for (Role role : drafts.roles().all()) {
            JsonNode sandbox = role.settings().get(Role.SANDBOX);
            String kind = sandbox == null ? "none" : sandbox.path("kind").asText("none");
            if (DOCKER_KINDS.contains(kind)) {
                dockerRoles.add(role.name());
                if ("docker-open".equals(kind) || "default".equals(sandbox.path("network").asText())) {
                    networked.add(role.name());
                }
            }
            if ("shared-local".equals(kind)) {
                sharedLocal.add(role.name());
            }
        }
        boolean socket = options.dockerSocket() && !dockerRoles.isEmpty();
        if (!dockerRoles.isEmpty() && !socket) {
            notes.add("Roles " + dockerRoles + " use a Docker sandbox, and the Docker socket is not mounted: their tools "
                    + "that need the sandbox fail until you rebuild the bundle with the socket.");
        }
        String gid = socket ? dockerGid(System.getenv("DOCKER_HOST"), Path.of("/var/run/docker.sock")) : null;
        if (socket) {
            notes.add("The jllm-web container gets the host Docker socket: whoever controls it controls the host. Use "
                    + "rootless Docker and set " + SOCKET_ENV + " in .env to its socket.");
            if (gid.isEmpty()) {
                notes.add("DOCKER_HOST names another machine: set " + DOCKER_GID_ENV + " in .env to the group of the "
                        + "socket there (stat -c %g /var/run/docker.sock on the Docker host).");
            }
            if (!networked.isEmpty()) {
                notes.add("Roles " + networked + " give their containers a network: jllm-web reaches such a container "
                        + "on a port the host publishes on 127.0.0.1, which is not reachable from inside the jllm-web "
                        + "container. Give these roles network none (the exec tunnel works), or set up remote Docker "
                        + "(docs: Sandbox, Remote docker).");
            }
        }
        if (!sharedLocal.isEmpty()) {
            notes.add("Roles " + sharedLocal + " use the shared-local sandbox, which needs bwrap and user namespaces: an "
                    + "unprivileged container has neither, so these roles cannot run commands (jllm-web starts with "
                    + RunCommand.ALLOW_MISSING_BWRAP + " and their tools answer with an error). Give them a Docker "
                    + "sandbox for the container.");
        }
        String pluginDir = choices.pluginDir();
        Path plugins = null;
        if (pluginDir != null && !pluginDir.isBlank()) {
            plugins = Path.of(pluginDir).toAbsolutePath().normalize();
            if (!Files.isDirectory(plugins)) {
                notes.add("The plugin folder " + plugins + " does not exist: the image has no plugins.");
                plugins = null;
            }
        }
        if (!sources.graal()) {
            notes.add("No GraalJS in " + LIB_EXT + " next to the jar: run_js stays off in the container. In the release, "
                    + "run setup or fetch-graaljs first.");
        }
        boolean fetchDriver = dialect != Dialect.SQLITE && !sources.hasDriver(dialect);
        if (fetchDriver && dialect == Dialect.MYSQL) {
            notes.add("The MySQL driver (GPL-2.0 with the Universal FOSS Exception) is downloaded when the image is built: "
                    + "set " + MYSQL_TERMS_ENV + "=yes in .env to accept its terms.");
        }
        Set<String> refs = new TreeSet<>();
        Matcher m = ENV_REF.matcher(drafts.sections().toString());
        while (m.find()) {
            if (!OWN_ENV.contains(m.group(1))) {
                refs.add(m.group(1));
            }
        }
        Secrets.envNames(drafts.sections().get("plugins")).stream().filter(name -> !OWN_ENV.contains(name))
                .forEach(refs::add);
        if (!refs.isEmpty()) {
            notes.add("Fill in .env the variables the configuration references: " + String.join(", ", refs) + ".");
        }
        String mode = choices.authMode() == null ? "password" : choices.authMode();
        WizardChoices.Oidc oidc = "password".equals(mode) ? null : choices.oidc();
        String host = "localhost";
        String publicUrl = "https://localhost";
        if (drafts.publicUrl() != null) {
            publicUrl = drafts.publicUrl();
            String h = URI.create(publicUrl).getHost();
            host = h == null ? host : h;
        }
        if (oidc != null) {
            notes.add("Set " + RunCommand.OIDC_SECRET_ENV + " in .env to the OIDC client secret.");
        }
        if (options.nodes() > 1) {
            notes.add(options.nodes() + " jllm-web nodes behind the proxy, coordinated through Redis: any node serves any "
                    + "user, a run fails over to another node when its node stops. The workspace snapshots of the Docker "
                    + "sandboxes go to the MinIO of the bundle (bucket " + S3_BUCKET + "), encrypted with "
                    + "JLLM_SNAPSHOT_KEY: keep that key, losing it loses the snapshots.");
            if (!sharedLocal.isEmpty()) {
                notes.add("The shared-local sandbox keeps files on one node: it does not fail over.");
            }
        }
        notes.add("The zip holds password hashes and the generated secrets of .env: keep it private.");
        return new Plan(dialect, sources.graal(), fetchDriver, plugins, dockerRoles, socket, !sharedLocal.isEmpty(), refs,
                oidc != null, mode, host, publicUrl, gid, options.nodes(), notes);
    }

    /**
     * The group of the Docker socket, so the container user may use it: read from the local socket; {@code 0} for
     * Docker Desktop (Windows, macOS: the socket it passes to containers is root's); blank when {@code DOCKER_HOST}
     * names another machine, whose group the wizard cannot see.
     */
    static String dockerGid(String dockerHost, Path socket) {
        if (dockerHost != null && !dockerHost.isBlank() && !dockerHost.startsWith("unix://")
                && !dockerHost.startsWith("npipe://")) {
            return "";
        }
        try {
            return String.valueOf(Files.getAttribute(socket, "unix:gid"));
        } catch (IOException | UnsupportedOperationException | IllegalArgumentException e) {
            return "0";
        }
    }

    // ---------------------------------------------------------------- files

    static String dockerfile(Plan p) {
        StringBuilder out = new StringBuilder();
        out.append("# jllm-web as configured by the setup wizard: non-root, read-only root file system (writable: the /data volume\n")
                .append("# and the /tmp tmpfs), no secrets in the image. Built by docker-compose.yml; the base is pinned by digest.\n")
                .append("ARG BASE=").append(BASE_IMAGE).append("\n\n");
        if (p.fetchDriver()) {
            out.append("# The ").append(p.dialect().dir()).append(" JDBC driver is never bundled: downloaded here and checked ")
                    .append("against the SHA-256 of its manifest.\n")
                    .append("FROM ${BASE} AS drivers\n");
            if (p.dialect() == Dialect.MYSQL) {
                out.append("ARG ACCEPT_TERMS=\n");
            }
            out.append("COPY driver.manifest /tmp/driver.manifest\n")
                    .append("RUN set -eu; \\\n");
            if (p.dialect() == Dialect.MYSQL) {
                out.append("    if [ \"$ACCEPT_TERMS\" != yes ]; then grep -E '^(license|terms)=' /tmp/driver.manifest; \\\n")
                        .append("      echo 'Set ").append(MYSQL_TERMS_ENV).append("=yes in .env to accept these terms'; exit 1; fi; \\\n");
            }
            out.append("    line=$(tr -d '\\r' < /tmp/driver.manifest | grep -E '^[0-9a-f]{64}  ' | head -1); \\\n")
                    .append("    sum=${line%%  *}; path=${line#*  }; \\\n")
                    .append("    mkdir -p /out; \\\n")
                    .append("    curl -fsSL -o \"/out/$(basename \"$path\")\" \"https://repo1.maven.org/maven2/$path\"; \\\n")
                    .append("    echo \"$sum  /out/$(basename \"$path\")\" | sha256sum -c -\n\n");
        }
        out.append("FROM ${BASE}\n")
                .append("# pull Ubuntu security fixes newer than the pinned base\n")
                .append("RUN apt-get update && apt-get upgrade -y --no-install-recommends && rm -rf /var/lib/apt/lists/*\n");
        if (p.socket()) {
            out.append("# the Docker CLI of the Docker sandbox, from Docker's signed apt repository\n")
                    .append("RUN set -eu; install -m 0755 -d /etc/apt/keyrings; \\\n")
                    .append("    curl -fsSL https://download.docker.com/linux/ubuntu/gpg -o /etc/apt/keyrings/docker.asc; \\\n")
                    .append("    echo \"deb [arch=$(dpkg --print-architecture) signed-by=/etc/apt/keyrings/docker.asc] ")
                    .append("https://download.docker.com/linux/ubuntu $(. /etc/os-release && echo $VERSION_CODENAME) stable\" \\\n")
                    .append("      > /etc/apt/sources.list.d/docker.list; \\\n")
                    .append("    apt-get update && apt-get install -y --no-install-recommends docker-ce-cli && rm -rf /var/lib/apt/lists/*\n");
        }
        out.append("RUN groupadd --gid 10001 jllm && useradd --uid 10001 --gid 10001 --no-create-home --shell /usr/sbin/nologin jllm \\\n")
                .append("    && mkdir -p /opt/jllm /data && chown 10001:10001 /data\n")
                .append("COPY --chown=root:root jllm-web.jar /opt/jllm/jllm-web.jar\n")
                .append("COPY --chown=root:root lib-ext/ /opt/jllm/lib-ext/\n");
        if (p.pluginDir() != null) {
            out.append("COPY --chown=root:root plugins/ /opt/jllm/plugins/\n");
        }
        if (p.dialect() == Dialect.SQLITE) {
            out.append("COPY --chown=root:root seed/ /opt/jllm/seed/\n");
        }
        if (p.fetchDriver()) {
            out.append("COPY --from=drivers --chown=root:root /out/ /opt/jllm/lib-ext/\n");
        }
        out.append("RUN chmod -R a=rX /opt/jllm\n")
                .append("USER 10001:10001\n")
                .append("WORKDIR /data\n")
                .append("VOLUME [\"/data\"]\n")
                .append("EXPOSE 8080\n")
                .append("# the proxy reaches the container, so it listens on all interfaces: JLLM_TOKEN_KEY is then mandatory\n")
                .append("ENV SERVER_ADDRESS=0.0.0.0 \\\n");
        if (p.socket()) {
            out.append("    DOCKER_CONFIG=/tmp/.docker \\\n");
        }
        // GraalJS unpacks its isolate library into a resource cache under the home folder, which the jllm user has not
        out.append("    JAVA_TOOL_OPTIONS=\"-XX:MaxRAMPercentage=75 -Djava.io.tmpdir=/tmp")
                .append(p.graal() ? " -Dpolyglot.engine.userResourceCache=/tmp/graalvm" : "").append("\"\n")
                .append("HEALTHCHECK --interval=15s --timeout=5s --start-period=60s --retries=3 \\\n")
                .append("    CMD curl -fsS http://127.0.0.1:8080/api/health/ready >/dev/null || exit 1\n");
        List<String> java = new ArrayList<>(List.of("java", "-Dloader.path=/opt/jllm/lib-ext/sql,"
                + (p.cluster() ? "/opt/jllm/lib-ext/cluster," : "") + "/opt/jllm/lib-ext"));
        if (p.graal()) {
            java.add("-D" + RunCommand.GRAAL_DIR_PROPERTY + "=/opt/jllm/lib-ext");
        }
        java.addAll(List.of("-jar", "/opt/jllm/jllm-web.jar", "--jllm.webauth-dir=/data/webauth",
                "--jllm.chats-dir=/data/chats", "--jllm.sql.driver-dir=/opt/jllm/lib-ext", "--jllm.store=sql",
                "--jllm.sql.seed=false"));
        if (p.pluginDir() != null) {
            java.add("--jllm.plugin-dir=/opt/jllm/plugins");
        }
        if (p.allowMissingBwrap()) {
            java.add(RunCommand.ALLOW_MISSING_BWRAP);
        }
        if (p.dialect() == Dialect.SQLITE) {
            // the seed becomes the database at the first start of an empty volume, never again; the copy is made
            // writable (the image files are read-only)
            out.append("ENTRYPOINT [\"/bin/sh\", \"-c\", \"[ -f /data/jllm.db ] || { cp /opt/jllm/seed/jllm.db /data/jllm.db ")
                    .append("&& chmod 600 /data/jllm.db; } || exit 1; exec ")
                    .append(String.join(" ", java)).append(" \\\"$@\\\"\", \"jllm-web\"]\n");
        } else {
            out.append("ENTRYPOINT [").append(String.join(", ", java.stream().map(a -> "\"" + a + "\"").toList()))
                    .append("]\n");
        }
        return out.toString();
    }

    static String compose(Plan p) {
        StringBuilder out = new StringBuilder();
        out.append("# jllm-web as configured by the setup wizard, behind a TLS proxy (Caddy). Start: docker compose up -d --build\n")
                .append("# Settings and secrets come from .env. Only the proxy publishes ports. Every container drops all\n")
                .append("# capabilities and has a read-only root file system unless noted.\n")
                .append("name: jllm-docker-").append(p.dialect().dir()).append("\n\n")
                .append("x-hardening: &hardening\n")
                .append("  read_only: true\n")
                .append("  cap_drop: [ALL]\n")
                .append("  security_opt: [\"no-new-privileges:true\"]\n\n")
                .append("services:\n");
        List<String> nodes = p.webServices();
        for (int i = 0; i < nodes.size(); i++) {
            webService(out, p, nodes.get(i), i + 1);
        }
        if (p.cluster()) {
            clusterServices(out);
        }
        if (p.dialect() == Dialect.POSTGRES) {
            out.append("  db:\n")
                    .append("    <<: *hardening\n")
                    .append("    build: ./db   # ").append(POSTGRES_IMAGE.substring(0, POSTGRES_IMAGE.indexOf('@')))
                    .append(" with the wizard's tables and rows, run on the first start only\n")
                    .append("    restart: unless-stopped\n")
                    .append("    tmpfs: [\"/tmp\", \"/var/run/postgresql\"]\n")
                    .append("    cap_add: [CHOWN, SETUID, SETGID, FOWNER, DAC_OVERRIDE]   # the entrypoint chowns the data dir, then drops to postgres\n")
                    .append("    environment:\n")
                    .append("      POSTGRES_USER: jllm\n")
                    .append("      POSTGRES_PASSWORD: ${DB_PASSWORD:?set DB_PASSWORD}\n")
                    .append("      POSTGRES_DB: jllm\n")
                    .append("    volumes:\n")
                    .append("      - db-data:/var/lib/postgresql/data\n")
                    .append("    healthcheck:\n")
                    .append("      test: [\"CMD-SHELL\", \"pg_isready -U jllm -d jllm\"]\n")
                    .append("      interval: 5s\n")
                    .append("      timeout: 3s\n")
                    .append("      retries: 20\n")
                    .append("    networks: { internal: {} }\n\n");
        } else if (p.dialect() == Dialect.MYSQL) {
            out.append("  db:\n")
                    .append("    <<: *hardening\n")
                    .append("    build: ./db   # ").append(MYSQL_IMAGE.substring(0, MYSQL_IMAGE.indexOf('@')))
                    .append(" with the wizard's tables and rows, run on the first start only\n")
                    .append("    restart: unless-stopped\n")
                    .append("    tmpfs: [\"/tmp\", \"/var/run/mysqld\"]\n")
                    .append("    cap_add: [CHOWN, SETUID, SETGID, FOWNER, DAC_OVERRIDE]   # the entrypoint chowns the data dir, then drops to mysql\n")
                    .append("    environment:\n")
                    .append("      MYSQL_DATABASE: jllm\n")
                    .append("      MYSQL_USER: jllm\n")
                    .append("      MYSQL_PASSWORD: ${DB_PASSWORD:?set DB_PASSWORD}\n")
                    .append("      MYSQL_ROOT_PASSWORD: ${MYSQL_ROOT_PASSWORD:?set MYSQL_ROOT_PASSWORD}\n")
                    .append("    volumes:\n")
                    .append("      - db-data:/var/lib/mysql\n")
                    .append("    healthcheck:\n")
                    .append("      test: [\"CMD-SHELL\", \"mysqladmin ping -h 127.0.0.1 -ujllm -p\\\"$$MYSQL_PASSWORD\\\" --silent\"]\n")
                    .append("      interval: 5s\n")
                    .append("      timeout: 5s\n")
                    .append("      retries: 30\n")
                    .append("      start_period: 30s\n")
                    .append("    networks: { internal: {} }\n\n");
        }
        out.append("  proxy:\n")
                .append("    <<: *hardening\n")
                .append("    build: ./proxy   # ").append(CADDY_IMAGE.substring(0, CADDY_IMAGE.indexOf('@')))
                .append(" with the Caddyfile\n")
                .append("    restart: unless-stopped\n")
                .append("    depends_on:\n")
                .append("      # started, not healthy: readiness is 503 until a default provider exists, and the admin sets it through this proxy\n");
        for (String node : nodes) {
            out.append("      ").append(node).append(": { condition: service_started }\n");
        }
        out.append("    cap_add: [NET_BIND_SERVICE]\n")
                .append("    ports:\n")
                .append("      - \"${JLLM_HTTP_PORT:-80}:80\"\n")
                .append("      - \"${JLLM_HTTPS_PORT:-443}:443\"\n")
                .append("    environment:\n")
                .append("      JLLM_HOST: ${JLLM_HOST:-localhost}\n")
                .append("      JLLM_TLS: ${JLLM_TLS:-internal}   # \"internal\" (Caddy's own CA: tests) or the ACME contact e-mail\n")
                .append("    volumes:\n")
                .append("      - caddy-data:/data\n")
                .append("      - caddy-config:/config\n")
                .append("    networks:\n")
                .append("      edge: { ipv4_address: 172.29.0.10 }\n\n")
                .append("networks:\n")
                .append("  internal:\n")
                .append("    internal: true   # no route out: the database")
                .append(p.cluster() ? ", Redis and MinIO are" : " is").append(" reachable only from the stack\n")
                .append("  edge:\n")
                .append("    ipam:\n")
                .append("      config: [{ subnet: 172.29.0.0/24 }]\n\n")
                .append("volumes:\n");
        for (String node : nodes) {
            out.append("  ").append(dataVolume(node)).append(":\n");
        }
        if (p.dialect() != Dialect.SQLITE) {
            out.append("  db-data:\n");
        }
        if (p.cluster()) {
            out.append("  minio-data:\n");
        }
        out.append("  caddy-data:\n")
                .append("  caddy-config:\n");
        return out.toString();
    }

    static String env(Plan p, WizardChoices choices) {
        StringBuilder out = new StringBuilder();
        out.append("# Settings and secrets of the stack. Generated by the setup wizard: keep this file private.\n\n")
                .append("# public host name, and \"internal\" (Caddy's own CA, browsers warn) or the ACME contact e-mail\n")
                .append("JLLM_HOST=").append(value(p.host())).append('\n')
                .append("JLLM_TLS=internal\n")
                .append("# the address users open; with ports other than 443 add the port\n")
                .append("JLLM_PUBLIC_URL=").append(value(p.publicUrl())).append('\n')
                .append("JLLM_HTTP_PORT=80\n")
                .append("JLLM_HTTPS_PORT=443\n\n")
                .append("# encrypts OAuth tokens at rest; keep it when you rebuild, or stored tokens are lost\n")
                .append("JLLM_TOKEN_KEY=").append(tokenKey()).append('\n');
        if (p.dialect() != Dialect.SQLITE) {
            out.append("DB_PASSWORD=").append(password()).append('\n');
        }
        if (p.cluster()) {
            out.append("\n# cluster: Redis, the MinIO of the snapshot store, and the key that encrypts the snapshots (keep it:\n")
                    .append("# losing it loses the snapshots)\n")
                    .append("REDIS_PASSWORD=").append(password()).append('\n')
                    .append("S3_SECRET=").append(password()).append('\n')
                    .append("JLLM_SNAPSHOT_KEY=").append(tokenKey()).append('\n');
        }
        if (p.dialect() == Dialect.MYSQL) {
            out.append("MYSQL_ROOT_PASSWORD=").append(password()).append('\n');
            if (p.fetchDriver()) {
                out.append("# yes = you accept the terms of MySQL Connector/J (GPL-2.0 with the Universal FOSS Exception)\n")
                        .append(MYSQL_TERMS_ENV).append("=\n");
            }
        }
        if (p.oidc()) {
            WizardChoices.Oidc oidc = choices.oidc();
            out.append("\nJLLM_OIDC_ISSUER=").append(value(oidc.issuer())).append('\n')
                    .append("JLLM_OIDC_CLIENT_ID=").append(value(oidc.clientId())).append('\n')
                    .append(RunCommand.OIDC_SECRET_ENV).append("=\n");
        }
        if (p.socket()) {
            out.append("\n# the Docker socket of the sandbox (rootless Docker: $XDG_RUNTIME_DIR/docker.sock) and its group on the\n")
                    .append("# Docker host (stat -c %g /var/run/docker.sock; Docker Desktop: 0)\n")
                    .append(SOCKET_ENV).append("=/var/run/docker.sock\n")
                    .append(DOCKER_GID_ENV).append("=").append(p.dockerGid()).append('\n');
        }
        if (!p.envRefs().isEmpty()) {
            out.append("\n# referenced by the configuration (provider keys and the like)\n");
            for (String ref : p.envRefs()) {
                out.append(ref).append("=\n");
            }
        }
        return out.toString();
    }

    static String readme(Plan p) {
        StringBuilder out = new StringBuilder();
        out.append("# jllm-web with Docker Compose\n\n")
                .append("Written by the setup wizard: jllm-web with the configuration of the wizard (settings, roles, users, ")
                .append("global skills), a ").append(switch (p.dialect()) {
                    case SQLITE -> "SQLite database on the data volume";
                    case MYSQL -> "MySQL database";
                    case POSTGRES -> "PostgreSQL database";
                }).append(p.cluster() ? ", " + p.nodes() + " jllm-web nodes with Redis and a MinIO snapshot store" : "")
                .append(" and a Caddy TLS proxy.\n\n")
                .append("```sh\n")
                .append("# check .env first: provider keys, host name, TLS\n")
                .append("docker compose up -d --build\n")
                .append("docker compose logs -f ").append(String.join(" ", p.webServices())).append("\n")
                .append("```\n\n")
                .append("Then open the address of `JLLM_PUBLIC_URL` (default https://localhost; with `JLLM_TLS=internal` the ")
                .append("browser warns about Caddy's own certificate authority) and sign in with a user of the wizard.\n\n")
                .append("- The database is filled at the first start of an empty volume only. To start again from this bundle: ")
                .append("`docker compose down -v` (deletes every chat and the database).\n")
                .append("- `JLLM_TOKEN_KEY` encrypts stored OAuth tokens: keep it when you rebuild.\n")
                .append("- Only the proxy publishes ports (80 and 443). For a public host name set `JLLM_HOST`, `JLLM_PUBLIC_URL` ")
                .append("and `JLLM_TLS` to the ACME contact e-mail.\n")
                .append("- This folder holds password hashes and secrets, and so do the images built from it (the database ")
                .append("seed is copied into them): keep both private, never push them to a registry.\n")
                .append("- Nothing is bind-mounted from this folder, so a remote Docker host (`DOCKER_HOST`) works too.\n");
        if (!p.notes().isEmpty()) {
            out.append("\n## Notes\n\n");
            for (String note : p.notes()) {
                out.append("- ").append(note).append('\n');
            }
        }
        return out.toString();
    }

    private static String dataVolume(String node) {
        return node.replace("jllm-web", "jllm-data");
    }

    /** One jllm-web node; every node runs the same image, the first builds it. */
    private static void webService(StringBuilder out, Plan p, String name, int index) {
        out.append("  ").append(name).append(":\n")
                .append("    <<: *hardening\n");
        if (index == 1) {
            out.append("    build:\n")
                    .append("      context: ./web\n");
            if (p.fetchDriver() && p.dialect() == Dialect.MYSQL) {
                out.append("      args:\n")
                        .append("        ACCEPT_TERMS: ${").append(MYSQL_TERMS_ENV).append(":-}\n");
            }
        }
        if (p.cluster()) {
            out.append("    image: jllm-docker-").append(p.dialect().dir()).append("-web:local\n");
            if (index > 1) {
                out.append("    pull_policy: never   # built by jllm-web-1\n");
            }
        }
        out.append("    restart: unless-stopped\n");
        if (p.dialect() != Dialect.SQLITE || p.cluster()) {
            out.append("    depends_on:\n");
            if (p.dialect() != Dialect.SQLITE) {
                out.append("      db: { condition: service_healthy }\n");
            }
            if (p.cluster()) {
                out.append("      redis: { condition: service_healthy }\n")
                        .append("      minio-init: { condition: service_completed_successfully }\n");
            }
        }
        out.append("    # exec: native libraries (SQLite JDBC, GraalJS) are extracted to /tmp and loaded from there\n")
                .append("    tmpfs: [\"/tmp:size=512m,mode=1777,exec\"]\n")
                .append("    volumes:\n")
                .append("      - ").append(dataVolume(name)).append(":/data            # chats, their work dirs")
                .append(p.dialect() == Dialect.SQLITE ? " and the SQLite database\n" : "\n");
        if (p.socket()) {
            out.append("      # the host Docker socket of the Docker sandbox: whoever controls it controls the host (use rootless Docker)\n")
                    .append("      - ${").append(SOCKET_ENV).append(":-/var/run/docker.sock}:/var/run/docker.sock\n")
                    .append("    group_add: [\"${").append(DOCKER_GID_ENV).append(":?set ").append(DOCKER_GID_ENV)
                    .append(" to the group of the Docker socket}\"]\n");
        }
        out.append("    environment:\n")
                .append("      JLLM_WEB_PUBLIC_URL: ${JLLM_PUBLIC_URL:?set JLLM_PUBLIC_URL}\n")
                .append("      JLLM_TOKEN_KEY: ${JLLM_TOKEN_KEY:?set JLLM_TOKEN_KEY (openssl rand -base64 32)}\n")
                .append("      JLLM_WEB_USE_REAL_PASSWORD: \"true\"\n")
                .append("      JLLM_WEB_TRUSTED_PROXIES: 172.29.0.0/24\n");
        switch (p.dialect()) {
            case SQLITE -> out.append("      JLLM_SQL_URL: jdbc:sqlite:/data/jllm.db\n");
            case POSTGRES -> out.append("      JLLM_SQL_URL: jdbc:postgresql://db:5432/jllm\n")
                    .append("      JLLM_SQL_USER: jllm\n")
                    .append("      JLLM_SQL_PASSWORD: ${DB_PASSWORD:?set DB_PASSWORD}\n");
            case MYSQL -> out.append("      JLLM_SQL_URL: jdbc:mysql://db:3306/jllm\n")
                    .append("      JLLM_SQL_USER: jllm\n")
                    .append("      JLLM_SQL_PASSWORD: ${DB_PASSWORD:?set DB_PASSWORD}\n");
        }
        if (p.cluster()) {
            out.append("      JLLM_CLUSTER_REDIS_PASSWORD: ${REDIS_PASSWORD:?set REDIS_PASSWORD}\n")
                    .append("      JLLM_SNAPSHOT_KEY: ${JLLM_SNAPSHOT_KEY:?set JLLM_SNAPSHOT_KEY (openssl rand -base64 32)}\n")
                    .append("      ").append(S3_SECRET_ENV).append(": ${S3_SECRET:?set S3_SECRET}\n");
        }
        if (p.oidc()) {
            out.append("      ").append(RunCommand.OIDC_SECRET_ENV).append(": ${").append(RunCommand.OIDC_SECRET_ENV)
                    .append(":?set ").append(RunCommand.OIDC_SECRET_ENV).append("}\n");
        }
        for (String ref : p.envRefs()) {
            out.append("      ").append(ref).append(": ${").append(ref).append(":-}\n");
        }
        out.append("    command:\n")
                .append("      - --jllm.auth.mode=").append(p.authMode()).append("\n");
        if (p.oidc()) {
            out.append("      - --jllm.auth.oidc.issuer=${JLLM_OIDC_ISSUER:?set JLLM_OIDC_ISSUER}\n")
                    .append("      - --jllm.auth.oidc.client-id=${JLLM_OIDC_CLIENT_ID:?set JLLM_OIDC_CLIENT_ID}\n")
                    .append("      - --jllm.auth.oidc.client-secret=env:").append(RunCommand.OIDC_SECRET_ENV).append("\n");
        }
        if (p.cluster()) {
            out.append("      - --jllm.cluster=redis\n")
                    .append("      - --jllm.cluster.redis.url=redis://redis:6379/0\n")
                    .append("      - --jllm.cluster.node-id=").append(name).append("\n");
        }
        out.append("    networks: { internal: {}, edge: {} }   # edge: the route out to the model providers\n\n");
    }

    /** Redis (cluster coordination, not durable by design) and MinIO with a one-shot job that creates the bucket. */
    private static void clusterServices(StringBuilder out) {
        out.append("  redis:\n")
                .append("    <<: *hardening\n")
                .append("    image: ").append(REDIS_IMAGE).append("\n")
                .append("    restart: unless-stopped\n")
                .append("    user: redis\n")
                .append("    # runs, leases and event streams only: nothing to keep across restarts\n")
                .append("    command: [\"redis-server\", \"--save\", \"\", \"--appendonly\", \"no\", \"--requirepass\", \"${REDIS_PASSWORD:?set REDIS_PASSWORD}\"]\n")
                .append("    tmpfs: [\"/data\"]\n")
                .append("    environment:\n")
                .append("      REDISCLI_AUTH: ${REDIS_PASSWORD:?set REDIS_PASSWORD}\n")
                .append("    healthcheck:\n")
                .append("      test: [\"CMD\", \"redis-cli\", \"ping\"]\n")
                .append("      interval: 3s\n")
                .append("      timeout: 3s\n")
                .append("      retries: 20\n")
                .append("    networks: { internal: {} }\n\n")
                .append("  minio:\n")
                .append("    # the workspace snapshot store of the Docker sandboxes, shared by every node (writes its volume and /root)\n")
                .append("    image: ").append(MINIO_IMAGE).append("\n")
                .append("    restart: unless-stopped\n")
                .append("    cap_drop: [ALL]\n")
                .append("    security_opt: [\"no-new-privileges:true\"]\n")
                .append("    command: [\"server\", \"/data\"]\n")
                .append("    environment:\n")
                .append("      MINIO_ROOT_USER: ").append(S3_USER).append("\n")
                .append("      MINIO_ROOT_PASSWORD: ${S3_SECRET:?set S3_SECRET}\n")
                .append("    volumes:\n")
                .append("      - minio-data:/data\n")
                .append("    healthcheck:\n")
                .append("      test: [\"CMD\", \"mc\", \"ready\", \"local\"]\n")
                .append("      interval: 3s\n")
                .append("      timeout: 3s\n")
                .append("      retries: 30\n")
                .append("    networks: { internal: {} }\n\n")
                .append("  minio-init:\n")
                .append("    image: ").append(MINIO_IMAGE).append("\n")
                .append("    restart: \"no\"\n")
                .append("    cap_drop: [ALL]\n")
                .append("    security_opt: [\"no-new-privileges:true\"]\n")
                .append("    depends_on:\n")
                .append("      minio: { condition: service_healthy }\n")
                .append("    entrypoint: [\"/bin/sh\", \"-c\", \"mc alias set s http://minio:9000 ").append(S3_USER)
                .append(" \\\"$$S3_SECRET\\\" && mc mb --ignore-existing s/").append(S3_BUCKET).append("\"]\n")
                .append("    environment:\n")
                .append("      S3_SECRET: ${S3_SECRET:?set S3_SECRET}\n")
                .append("    networks: { internal: {} }\n\n");
    }

    /** TLS ends here; with several nodes the proxy spreads requests and skips a node that does not answer. */
    static String caddyfile(Plan p) {
        String upstreams = String.join(" ", p.webServices().stream().map(n -> n + ":8080").toList());
        StringBuilder out = new StringBuilder()
                .append("# TLS terminates here. {$JLLM_HOST}: the public host name; {$JLLM_TLS}: \"internal\" or the ACME contact e-mail.\n")
                .append("{$JLLM_HOST:localhost} {\n")
                .append("\ttls {$JLLM_TLS:internal}\n\n")
                .append("\theader Strict-Transport-Security \"max-age=31536000\"\n\n")
                .append("\t# the event streams (SSE) must not be buffered; Caddy has no response timeout by default\n")
                .append("\thandle {\n")
                .append("\t\treverse_proxy ").append(upstreams).append(" {\n")
                .append("\t\t\tflush_interval -1\n");
        if (p.cluster()) {
            // no sticky sessions: any node serves any request (runs and their events are shared through Redis)
            out.append("\t\t\tlb_policy round_robin\n")
                    .append("\t\t\tlb_try_duration 5s\n")
                    .append("\t\t\thealth_uri /api/health/live\n")
                    .append("\t\t\thealth_interval 10s\n");
        }
        out.append("\t\t}\n")
                .append("\t}\n")
                .append("}\n");
        return out.toString();
    }

    private static String driverManifest(Dialect dialect) {
        String path = "/db/drivers/" + dialect.dir() + ".manifest";
        try (InputStream in = Database.class.getResourceAsStream(path)) {
            if (in == null) {
                throw new IllegalStateException("Missing " + path);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read " + path, e);
        }
    }

    /** A value of .env: single-quoted, so compose reads it literally. */
    static String value(String text) {
        RunCommand.checkArg(text);
        if (text.indexOf('\'') >= 0) {
            throw SetupException.badRequest("This value cannot be written into .env safely (it holds a single quote): "
                    + text);
        }
        return "'" + text + "'";
    }

    /** 32 random bytes in standard base64, as jllm reads {@code JLLM_TOKEN_KEY}. */
    static String tokenKey() {
        return Base64.getEncoder().encodeToString(random());
    }

    /** 32 random bytes in hex: nothing a shell, compose or a database client could misread. */
    static String password() {
        return HexFormat.of().formatHex(random());
    }

    private static byte[] random() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return bytes;
    }

    private static void ownerOnly(Path file) throws IOException {
        PosixFileAttributeView view = Files.getFileAttributeView(file, PosixFileAttributeView.class);
        if (view != null) {
            view.setPermissions(PosixFilePermissions.fromString("rw-------"));
        }
    }

    // ---------------------------------------------------------------- sources

    /**
     * The jars that go to {@code lib-ext} in the image: the {@code lib-ext} folder next to the jar (the release layout:
     * GraalJS, fetched drivers, {@code sql/}; {@code cluster/} only for several nodes), else the SQL store jars (and
     * the Redis cluster jars) of a source build.
     *
     * @param sqlStarter     source build: the {@code target} folder of jllm-sql-spring-starter; null in the release
     * @param clusterStarter source build, several nodes: the {@code target} folder of jllm-cluster-redis-spring-starter
     * @param cluster        the image needs the Redis cluster jars
     */
    record Sources(Path libExt, Path sqlStarter, Path clusterStarter, boolean cluster) {

        static final String CLUSTER_JARS = "cluster";

        static Sources find(Path webJar, Path workdir, boolean cluster) {
            Path libExt = webJar.getParent().resolve(LIB_EXT);
            if (Files.isDirectory(libExt.resolve(RunCommand.SQL_JARS))) {
                if (cluster && !Files.isDirectory(libExt.resolve(CLUSTER_JARS))) {
                    throw SetupException.badRequest("Several nodes need the Redis cluster jars in " + LIB_EXT + "/"
                            + CLUSTER_JARS + " next to the jllm-web jar, as the release zip ships them");
                }
                return new Sources(libExt, null, null, cluster);
            }
            // a source checkout: <repo>/jllm-web/target/jllm-web-<version>.jar, or the wizard running in <repo>
            Path module = webJar.getParent().getParent();
            for (Path repo : new Path[]{module == null ? null : module.getParent(), workdir}) {
                if (repo == null) {
                    continue;
                }
                Path target = repo.resolve("libs/frameworks/jllm-sql-spring-starter/target");
                if (Files.isDirectory(target.resolve("lib-sql"))) {
                    Path clusterTarget = repo.resolve("libs/frameworks/jllm-cluster-redis-spring-starter/target");
                    if (cluster && !Files.isDirectory(clusterTarget.resolve("lib-cluster"))) {
                        throw SetupException.badRequest("Several nodes need the Redis cluster jars: build "
                                + "libs/frameworks/jllm-cluster-redis-spring-starter");
                    }
                    return new Sources(Files.isDirectory(libExt) ? libExt : null, target,
                            cluster ? clusterTarget : null, cluster);
                }
            }
            throw SetupException.badRequest("No SQL store jars: the Docker bundle needs " + LIB_EXT + "/"
                    + RunCommand.SQL_JARS + " next to the jllm-web jar, as the release zip ships it");
        }

        boolean graal() {
            return libExt != null && rootJars().anyMatch(name -> !isDriver(name));
        }

        boolean hasDriver(Dialect dialect) {
            String prefix = dialect == Dialect.MYSQL ? "mysql-connector-j-" : "postgresql-";
            return libExt != null && rootJars().anyMatch(name -> name.startsWith(prefix));
        }

        private Stream<String> rootJars() {
            try (Stream<Path> list = Files.list(libExt)) {
                return list.filter(Files::isRegularFile).map(f -> f.getFileName().toString())
                        .filter(name -> name.endsWith(".jar")).toList().stream();
            } catch (IOException e) {
                throw new UncheckedIOException("Cannot list " + libExt, e);
            }
        }

        private static boolean isDriver(String name) {
            return name.startsWith("mysql-connector-j-") || name.startsWith("postgresql-");
        }

        void copy(Zip zip, String prefix) throws IOException {
            if (libExt != null) {
                try (Stream<Path> list = Files.list(libExt)) {
                    for (Path child : list.sorted().toList()) {
                        String name = child.getFileName().toString();
                        if ((CLUSTER_JARS.equals(name) && !cluster) || Files.isSymbolicLink(child)
                                || OTHER_OS_ISOLATE.matcher(name).matches()) {
                            continue; // one instance needs no Redis cluster; the image is Linux
                        }
                        if (Files.isDirectory(child)) {
                            if (sqlStarter == null || !RunCommand.SQL_JARS.equals(name)) {
                                zip.tree(prefix + "/" + name, child);
                            }
                        } else {
                            zip.file(prefix + "/" + name, child);
                        }
                    }
                }
            }
            if (sqlStarter != null) {
                List<Path> jars = new ArrayList<>(jars(sqlStarter, "jllm-sql-spring-starter-"));
                jars.addAll(jars(sqlStarter.resolve("lib-sql"), ""));
                for (Path jar : jars) {
                    zip.file(prefix + "/" + RunCommand.SQL_JARS + "/" + jar.getFileName(), jar);
                }
            }
            if (clusterStarter != null) {
                List<Path> jars = new ArrayList<>(jars(clusterStarter, "jllm-cluster-redis-spring-starter-"));
                jars.addAll(jars(clusterStarter.resolve("lib-cluster"), ""));
                for (Path jar : jars) {
                    zip.file(prefix + "/" + CLUSTER_JARS + "/" + jar.getFileName(), jar);
                }
            }
        }

        private static List<Path> jars(Path dir, String prefix) throws IOException {
            try (Stream<Path> list = Files.list(dir)) {
                return list.filter(Files::isRegularFile).filter(f -> {
                    String name = f.getFileName().toString();
                    return name.startsWith(prefix) && name.endsWith(".jar") && !name.endsWith("-sources.jar")
                            && !name.endsWith("-javadoc.jar");
                }).sorted().toList();
            }
        }
    }

    /** Entries under one top folder; files are streamed. */
    record Zip(ZipOutputStream out, String folder) {

        void text(String name, String content) throws IOException {
            bytes(name, content.getBytes(StandardCharsets.UTF_8));
        }

        void bytes(String name, byte[] content) throws IOException {
            out.putNextEntry(new ZipEntry(folder + "/" + name));
            out.write(content);
            out.closeEntry();
        }

        void file(String name, Path file) throws IOException {
            out.putNextEntry(new ZipEntry(folder + "/" + name));
            Files.copy(file, out);
            out.closeEntry();
        }

        /** Every regular file under {@code dir}; links are not followed. */
        void tree(String name, Path dir) throws IOException {
            try (Stream<Path> walk = Files.walk(dir)) {
                for (Path file : walk.filter(f -> Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS))
                        .sorted(Comparator.naturalOrder()).toList()) {
                    String rel = dir.relativize(file).toString().replace('\\', '/');
                    file(name + "/" + rel, file);
                }
            }
        }
    }
}
