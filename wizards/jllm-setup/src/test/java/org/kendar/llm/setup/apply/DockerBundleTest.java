package org.kendar.llm.setup.apply;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.identity.User;
import org.kendar.llm.setup.SetupException;
import org.kendar.llm.setup.api.SetupApi;
import org.kendar.llm.setup.draft.DraftService;
import org.kendar.llm.setup.draft.DraftStore;
import org.kendar.llm.setup.draft.SetupFile;
import org.kendar.llm.setup.draft.StartRequest;
import org.kendar.llm.setup.probe.Probes;
import org.kendar.llm.web.commons.auth.PasswordHasher;
import org.kendar.llm.web.sql.Database;
import org.kendar.llm.web.sql.SqlConfig;
import org.kendar.llm.web.sql.SqlUserRepository;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DockerBundleTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-21T10:00:00Z"), ZoneOffset.UTC);

    @TempDir
    Path dir;

    private DraftService preset(String id) {
        DraftService drafts = new DraftService(new DraftStore(dir.resolve("draft")), new SetupFile(dir.resolve("setup.json")),
                dir.resolve("project"), dir.resolve("home"), Clock.systemUTC());
        drafts.start(new StartRequest("preset", id, null, null, null, null, false));
        return drafts;
    }

    /** The release layout: jllm-web.jar beside lib-ext with GraalJS, the SQL store jars and the Redis cluster jars. */
    private Path release(String... rootJars) throws IOException {
        Path rel = Files.createDirectories(dir.resolve("release"));
        Files.writeString(rel.resolve("jllm-web.jar"), "web jar");
        Path libExt = Files.createDirectories(rel.resolve("lib-ext"));
        Files.writeString(Files.createDirectories(libExt.resolve("sql")).resolve("jllm-sql-1.jar"), "sql");
        Files.writeString(Files.createDirectories(libExt.resolve("cluster")).resolve("lettuce.jar"), "cluster");
        for (String jar : rootJars) {
            Files.writeString(libExt.resolve(jar), jar);
        }
        return rel.resolve("jllm-web.jar");
    }

    private static Map<String, byte[]> unzip(Path zip) throws IOException {
        Map<String, byte[]> out = new LinkedHashMap<>();
        try (InputStream raw = Files.newInputStream(zip);
             ZipInputStream in = new ZipInputStream(raw, StandardCharsets.UTF_8)) {
            for (ZipEntry entry = in.getNextEntry(); entry != null; entry = in.getNextEntry()) {
                out.put(entry.getName(), in.readAllBytes());
            }
        }
        return out;
    }

    private static String text(Map<String, byte[]> files, String name) {
        byte[] bytes = files.get(name);
        assertNotNull(bytes, name + " is in the zip");
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static JsonNode entrypoint(String dockerfile) throws IOException {
        String line = dockerfile.lines().filter(l -> l.startsWith("ENTRYPOINT ")).findFirst().orElseThrow();
        return MAPPER.readTree(line.substring("ENTRYPOINT ".length()));
    }

    @Test
    void postgresBundleHoldsTheImageTheDatabaseScriptAndGeneratedSecrets() throws IOException {
        DraftService drafts = preset("web-hardened");
        drafts.saveJars(release("polyglot-24.jar").toString(), null);

        DockerBundle.Result result = DockerBundle.write(drafts, new DockerBundle.Options("postgres", false, 1), CLOCK);

        assertEquals(drafts.root().resolve("exports").resolve("jllm-docker-postgres-20261221-100000.zip"), result.zip());
        Map<String, byte[]> files = unzip(result.zip());
        String p = "jllm-docker-postgres/";
        assertEquals("web jar", text(files, p + "web/jllm-web.jar"));
        assertTrue(files.containsKey(p + "web/lib-ext/sql/jllm-sql-1.jar"));
        assertTrue(files.containsKey(p + "web/lib-ext/polyglot-24.jar"));
        assertFalse(files.keySet().stream().anyMatch(name -> name.contains("/cluster/")), "no Redis cluster jars");
        assertTrue(text(files, p + "db/10-jllm.sql").contains("INSERT INTO users (id, "));
        assertTrue(files.containsKey(p + "web/driver.manifest"), "no driver in lib-ext: fetched at build time");

        String dockerfile = text(files, p + "web/Dockerfile");
        assertTrue(dockerfile.contains("ARG BASE=" + DockerBundle.BASE_IMAGE));
        assertTrue(dockerfile.contains("FROM ${BASE} AS drivers"));
        assertFalse(dockerfile.contains("docker-ce-cli"), "no socket asked: no Docker CLI");
        List<String> java = new ArrayList<>();
        entrypoint(dockerfile).forEach(arg -> java.add(arg.asText()));
        assertEquals("java", java.get(0));
        assertTrue(java.contains("-Djllm.graal.dir=/opt/jllm/lib-ext"));
        assertTrue(java.contains("--jllm.store=sql"));
        assertTrue(java.contains("--jllm.sql.seed=false"));

        String compose = text(files, p + "docker-compose.yml");
        assertTrue(text(files, p + "db/Dockerfile").startsWith("FROM " + DockerBundle.POSTGRES_IMAGE + "\n"));
        assertTrue(text(files, p + "db/Dockerfile").contains("COPY 10-jllm.sql /docker-entrypoint-initdb.d/"));
        assertTrue(text(files, p + "proxy/Dockerfile").startsWith("FROM " + DockerBundle.CADDY_IMAGE + "\n"));
        assertTrue(text(files, p + "proxy/Caddyfile").contains("reverse_proxy jllm-web:8080"));
        assertTrue(compose.contains("JLLM_SQL_URL: jdbc:postgresql://db:5432/jllm"));
        assertFalse(compose.contains("- ./"), "nothing bind-mounted from the bundle folder");
        assertTrue(compose.contains("build: ./db"));
        assertFalse(compose.contains("docker.sock"));

        String env = text(files, p + ".env");
        String token = env.lines().filter(l -> l.startsWith("JLLM_TOKEN_KEY=")).findFirst().orElseThrow();
        assertTrue(token.length() > "JLLM_TOKEN_KEY=".length() + 40);
        assertTrue(env.lines().anyMatch(l -> l.startsWith("DB_PASSWORD=") && l.length() > 40));
        // the hardened roles use docker-isolated: without the socket the administrator is told
        assertTrue(result.notes().stream().anyMatch(n -> n.contains("Docker socket is not mounted")));
        assertTrue(text(files, p + "README.md").contains("docker compose up -d --build"));
    }

    @Test
    void theSocketAddsTheDockerCliAndTheMount() throws IOException {
        DraftService drafts = preset("web-hardened");
        drafts.saveJars(release().toString(), null);

        DockerBundle.Result result = DockerBundle.write(drafts, new DockerBundle.Options("postgres", true, 1), CLOCK);

        Map<String, byte[]> files = unzip(result.zip());
        String p = "jllm-docker-postgres/";
        assertTrue(text(files, p + "web/Dockerfile").contains("docker-ce-cli"));
        assertTrue(text(files, p + "web/Dockerfile").contains("DOCKER_CONFIG=/tmp/.docker"));
        String compose = text(files, p + "docker-compose.yml");
        assertTrue(compose.contains("${DOCKER_SOCKET:-/var/run/docker.sock}:/var/run/docker.sock"));
        assertTrue(compose.contains("group_add: [\"${DOCKER_GID:?set DOCKER_GID"));
        assertTrue(text(files, p + ".env").contains("DOCKER_SOCKET=/var/run/docker.sock"));
        assertFalse(entrypoint(text(files, p + "web/Dockerfile")).toString().contains("graal"), "no GraalJS in lib-ext");
        assertTrue(result.notes().stream().anyMatch(n -> n.contains("run_js stays off")));
    }

    @Test
    void sqliteBundleSeedsTheDataVolumeWithTheWizardsDatabase() throws Exception {
        DraftService drafts = preset("web-open");
        drafts.saveJars(release().toString(), null);

        DockerBundle.Result result = DockerBundle.write(drafts, new DockerBundle.Options("sqlite", true, 1), CLOCK);

        Map<String, byte[]> files = unzip(result.zip());
        String p = "jllm-docker-sqlite/";
        String compose = text(files, p + "docker-compose.yml");
        assertFalse(compose.contains("  db:"), "no database service");
        assertTrue(compose.contains("JLLM_SQL_URL: jdbc:sqlite:/data/jllm.db"));
        assertTrue(compose.contains("/tmp:size=512m,mode=1777,exec"), "sqlite-jdbc loads its native library from /tmp");
        assertFalse(compose.contains("docker.sock"), "no role on a Docker sandbox: the socket is not mounted");
        assertFalse(files.containsKey(p + "web/driver.manifest"));
        JsonNode entry = entrypoint(text(files, p + "web/Dockerfile"));
        assertEquals("/bin/sh", entry.get(0).asText());
        assertTrue(entry.get(2).asText().startsWith("[ -f /data/jllm.db ] || { cp /opt/jllm/seed/jllm.db /data/jllm.db && chmod 600 /data/jllm.db; } || exit 1; exec java "));
        // web-open has a shared-local role: no bwrap in the image
        assertTrue(entry.get(2).asText().contains(RunCommand.ALLOW_MISSING_BWRAP));
        assertTrue(result.notes().stream().anyMatch(n -> n.contains("[developer] use the shared-local sandbox")));
        assertFalse(text(files, p + ".env").contains("DB_PASSWORD"));

        Path db = dir.resolve("seed.db");
        Files.write(db, files.get(p + "web/seed/jllm.db"));
        try (Database database = Database.open(new SqlConfig("jdbc:sqlite:" + db.toString().replace('\\', '/'), null, null, 1, null))) {
            List<User> users = new SqlUserRepository(database).all();
            assertEquals(3, users.size());
            User admin = users.stream().filter(u -> u.id().equals("admin")).findFirst().orElseThrow();
            assertTrue(PasswordHasher.verify("admin", "admin123", admin.password()));
        }
    }

    @Test
    void mysqlAsksForTheDriverTermsUnlessTheDriverIsThere() throws IOException {
        DraftService drafts = preset("web-hardened");
        drafts.saveJars(release().toString(), null);

        Map<String, byte[]> files = unzip(DockerBundle.write(drafts, new DockerBundle.Options("mysql", false, 1), CLOCK).zip());
        String p = "jllm-docker-mysql/";
        assertTrue(text(files, p + "web/Dockerfile").contains("ARG ACCEPT_TERMS="));
        assertTrue(text(files, p + "docker-compose.yml").contains("ACCEPT_TERMS: ${JLLM_ACCEPT_MYSQL_DRIVER_TERMS:-}"));
        assertTrue(text(files, p + "db/Dockerfile").startsWith("FROM " + DockerBundle.MYSQL_IMAGE + "\n"));
        assertTrue(text(files, p + ".env").contains("JLLM_ACCEPT_MYSQL_DRIVER_TERMS=\n"));
        assertTrue(text(files, p + "db/10-jllm.sql").contains("-- jllm-sql schema, MySQL"));

        Files.writeString(dir.resolve("release/lib-ext/mysql-connector-j-9.2.0.jar"), "driver");
        DockerBundle.Result again = DockerBundle.write(drafts, new DockerBundle.Options("mysql", false, 1),
                Clock.offset(CLOCK, java.time.Duration.ofSeconds(1)));
        Map<String, byte[]> withDriver = unzip(again.zip());
        assertFalse(text(withDriver, p + "web/Dockerfile").contains("AS drivers"));
        assertTrue(withDriver.containsKey(p + "web/lib-ext/mysql-connector-j-9.2.0.jar"));
        assertFalse(entrypoint(text(withDriver, p + "web/Dockerfile")).toString().contains("graal"),
                "a driver is not GraalJS");
    }

    @Test
    void theCommandLineIsRefused() {
        SetupException cli = assertThrows(SetupException.class,
                () -> DockerBundle.write(preset("cli-runjs"), new DockerBundle.Options("postgres", false, 1), CLOCK));
        assertEquals(400, cli.status());
    }

    @Test
    void aMissingJarIsRefused() {
        DraftService web = preset("web-open");
        web.saveJars(dir.resolve("missing.jar").toString(), null);
        SetupException jar = assertThrows(SetupException.class,
                () -> DockerBundle.write(web, new DockerBundle.Options("postgres", false, 1), CLOCK));
        assertTrue(jar.getMessage().contains("jllm-web jar"));
    }

    @Test
    void theEndpointWritesTheZipAndShowsIt() throws IOException {
        DraftService drafts = preset("web-open");
        drafts.saveJars(release().toString(), null);
        List<Path> shown = new ArrayList<>();
        SetupApi api = new SetupApi(drafts, Probes.system(), path -> shown.add(path));

        SetupApi.Response response = api.handle("POST", "/api/run/docker", "{\"dialect\":\"postgres\"}");

        assertEquals(200, response.status(), response.body());
        JsonNode body = MAPPER.readTree(response.body());
        assertEquals(List.of(Path.of(body.get("path").asText())), shown);
        assertTrue(body.get("opened").asBoolean());
        assertTrue(Files.isRegularFile(shown.get(0)));
    }

    @Test
    void imagePinsMatchTheRepositoryDeployment() throws IOException {
        Path repo = Path.of("").toAbsolutePath().getParent().getParent();
        String dockerfile = Files.readString(repo.resolve("docker/web/Dockerfile"));
        String compose = Files.readString(repo.resolve("deploy/compose/compose.yaml"));
        assertTrue(dockerfile.contains("ARG BASE=" + DockerBundle.BASE_IMAGE + "\n")
                || dockerfile.contains("ARG BASE=" + DockerBundle.BASE_IMAGE + "\r\n"), "docker/web/Dockerfile base");
        assertTrue(compose.contains("image: " + DockerBundle.POSTGRES_IMAGE), "deploy/compose postgres");
        assertTrue(compose.contains("image: " + DockerBundle.CADDY_IMAGE), "deploy/compose caddy");
    }

    @Test
    void severalNodesShareRedisAndAMinioSnapshotStoreSeededInTheDatabase() throws Exception {
        DraftService drafts = preset("web-hardened");
        drafts.saveJars(release().toString(), null);

        DockerBundle.Result result = DockerBundle.write(drafts, new DockerBundle.Options("postgres", true, 3), CLOCK);

        Map<String, byte[]> files = unzip(result.zip());
        String p = "jllm-docker-postgres/";
        assertTrue(files.containsKey(p + "web/lib-ext/cluster/lettuce.jar"), "the Redis cluster jars are in the image");
        assertTrue(entrypoint(text(files, p + "web/Dockerfile")).get(1).asText()
                .equals("-Dloader.path=/opt/jllm/lib-ext/sql,/opt/jllm/lib-ext/cluster,/opt/jllm/lib-ext"));

        String compose = text(files, p + "docker-compose.yml");
        for (int i = 1; i <= 3; i++) {
            assertTrue(compose.contains("  jllm-web-" + i + ":\n"), "node " + i);
            assertTrue(compose.contains("--jllm.cluster.node-id=jllm-web-" + i + "\n"));
            assertTrue(compose.contains("- jllm-data-" + i + ":/data"), "each node has its own data volume");
        }
        assertEquals(1, compose.split("context: ./web", -1).length - 1, "only the first node builds the image");
        assertEquals(3, compose.split("--jllm.cluster=redis", -1).length - 1);
        assertEquals(3, compose.split("docker.sock}:/var/run/docker.sock", -1).length - 1);
        assertTrue(compose.contains("image: " + DockerBundle.REDIS_IMAGE));
        assertTrue(compose.contains("image: " + DockerBundle.MINIO_IMAGE));
        assertTrue(compose.contains("minio-init: { condition: service_completed_successfully }"));
        assertTrue(compose.contains("mc mb --ignore-existing s/" + DockerBundle.S3_BUCKET));
        String caddy = text(files, p + "proxy/Caddyfile");
        assertTrue(caddy.contains("reverse_proxy jllm-web-1:8080 jllm-web-2:8080 jllm-web-3:8080 {"));
        assertTrue(caddy.contains("lb_policy round_robin"));

        String env = text(files, p + ".env");
        assertTrue(env.lines().anyMatch(l -> l.startsWith("REDIS_PASSWORD=") && l.length() > 40));
        assertTrue(env.lines().anyMatch(l -> l.startsWith("S3_SECRET=") && l.length() > 40));
        String key = env.lines().filter(l -> l.startsWith("JLLM_SNAPSHOT_KEY=")).findFirst().orElseThrow();
        assertEquals(32, java.util.Base64.getDecoder().decode(key.substring("JLLM_SNAPSHOT_KEY=".length())).length);

        // the snapshot store is a stored settings section: in the seed, so every node opens the MinIO store
        String sql = text(files, p + "db/10-jllm.sql");
        String row = sql.lines().filter(l -> l.contains("'web.snapshots'")).findFirst().orElseThrow();
        assertTrue(row.contains("http://minio:9000") && row.contains("env:" + DockerBundle.S3_SECRET_ENV), row);
        assertTrue(result.notes().stream().anyMatch(n -> n.startsWith("3 jllm-web nodes")));
    }

    @Test
    void severalNodesRefuseSqliteAndAnOutOfRangeCount() throws IOException {
        DraftService drafts = preset("web-open");
        drafts.saveJars(release().toString(), null);
        assertThrows(SetupException.class,
                () -> DockerBundle.write(drafts, new DockerBundle.Options("sqlite", false, 2), CLOCK));
        assertThrows(SetupException.class,
                () -> DockerBundle.write(drafts, new DockerBundle.Options("postgres", false, 0), CLOCK));
        assertThrows(SetupException.class,
                () -> DockerBundle.write(drafts, new DockerBundle.Options("postgres", false, DockerBundle.MAX_NODES + 1), CLOCK));
    }

    @Test
    void theSnapshotStoreIsOneJllmAccepts() {
        JsonNode store = DockerBundle.snapshotStore();
        assertEquals("s3", store.path("backend").asText());
        assertEquals(DockerBundle.S3_BUCKET, store.at("/s3/bucket").asText());
    }

    @Test
    void theSocketGroupIsLeftToTheAdministratorForARemoteDockerHost() {
        assertEquals("", DockerBundle.dockerGid("tcp://192.168.1.45:2375", dir.resolve("none.sock")));
        assertEquals("", DockerBundle.dockerGid("ssh://docker-host", dir.resolve("none.sock")));
        // no local socket to read: Docker Desktop passes root's socket
        assertEquals("0", DockerBundle.dockerGid(null, dir.resolve("none.sock")));
        assertEquals("0", DockerBundle.dockerGid("npipe:////./pipe/docker_engine", dir.resolve("none.sock")));
    }

    @Test
    void theTokenKeyIsStandardBase64OfThirtyTwoBytes() {
        for (int i = 0; i < 200; i++) {
            assertEquals(32, java.util.Base64.getDecoder().decode(DockerBundle.tokenKey()).length);
            assertTrue(DockerBundle.password().matches("[0-9a-f]{64}"));
        }
    }

    @Test
    void envValuesAreQuotedAndRefuseWhatCannotBe() {
        assertEquals("'https://jllm.example.com'", DockerBundle.value("https://jllm.example.com"));
        assertThrows(SetupException.class, () -> DockerBundle.value("it's"));
        assertThrows(SetupException.class, () -> DockerBundle.value("a\nb"));
    }
}
