package org.kendar.llm.harness.sandbox;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.HarnessConfig;
import org.kendar.llm.harness.sandbox.RemoteExecSandboxExecutorTest.FakeDocker;
import org.kendar.llm.harness.tools.FileSystemAgentTools;
import org.kendar.llm.harness.tools.HarnessTool;
import org.kendar.llm.harness.tools.ToolContext;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Scope (chat or user), profile (standard or hardened), policy override, backups with records, quota, idle sweep and
 * dropped users, against the real {@code sandbox-agent.py} behind a fake docker CLI (python and sh needed).
 */
class SandboxScopeProfileTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Duration T = Duration.ofSeconds(30);

    @TempDir
    Path tmp;
    FakeDocker docker;
    HarnessConfig config = HarnessConfig.defaults();
    final List<String> warnings = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        Assumptions.assumeTrue(TestPython.available(), "python needed (python, python3 or py)");
        Assumptions.assumeTrue(has("sh", "-c", "true"), "sh needed");
        System.setProperty("jllm.home", tmp.resolve("home").toString());
        docker = new FakeDocker(tmp.resolve("ws"));
    }

    @AfterEach
    void tearDown() {
        if (docker != null) docker.stopDaemon();
        System.clearProperty("jllm.home");
    }

    private static boolean has(String... cmd) {
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            p.getInputStream().readAllBytes();
            return p.waitFor() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private RemoteExecSandboxExecutor web(Path base, Function<String, String> userOf,
                                          Function<String, SandboxPolicy> policy, BackupRecordStore store) {
        return new RemoteExecSandboxExecutor(config, docker, null, new ChatDirLayout(base),
                RemoteExecSandboxExecutor.Kind.WEB, base, userOf, policy, store, null).onWarning(warnings::add);
    }

    private RemoteExecSandboxExecutor cli(Path project) {
        return new RemoteExecSandboxExecutor(config, docker, null, new CwdLayout(config, project),
                RemoteExecSandboxExecutor.Kind.CLI, project, null, null, null, null);
    }

    private static HarnessConfig.Cleanup cleanup(int idle, String action, int retention, long quota) {
        return new HarnessConfig.Cleanup(idle, action, retention, quota, 0, 0);
    }

    private HarnessConfig withCleanup(HarnessConfig.Cleanup c) {
        return config.withDocker(new SandboxPolicy(null, null, null, null, null, null, null, c, null)
                .over(config.sandbox().docker()));
    }

    private static String run(RemoteExecSandboxExecutor box, String tool, String chat, String json) throws Exception {
        ToolContext c = new ToolContext(chat, box.workDir(chat), box.scratchDir(chat, "main"), false, null,
                org.kendar.llm.harness.permission.PermissionMode.DEFAULT, null, box.files(chat, "main"));
        for (HarnessTool t : new FileSystemAgentTools().tools()) {
            if (t.name().equals(tool)) return t.execute(c, JSON.readTree(json));
        }
        throw new IllegalArgumentException(tool);
    }

    // ── scope keys and names ──────────────────────────────────────────────────

    @Test
    void cliChatScopeIsOneContainerPerSessionAndUserScopeOnePerProject() throws Exception {
        Path project = Files.createDirectories(tmp.resolve("project"));
        Placement chat = cli(project).placement("c1");
        String h = RemoteExecSandboxExecutor.projectHash(project);
        assertEquals(h + "-c1", chat.key());
        assertEquals("jllm-cli-" + h + "-c1", chat.name());
        assertEquals(h, chat.project());
        assertFalse(chat.userScope());
        assertNotEquals(chat.name(), cli(project).placement("c2").name());

        config = config.withDockerScope("user");
        Placement user = cli(project).placement("c1");
        assertEquals(h, user.key());
        assertEquals("jllm-" + System.getProperty("user.name").toLowerCase().replaceAll("[^a-z0-9_.-]", "_") + "-" + h, user.name());
        assertEquals(user.name(), cli(project).placement("c2").name(), "one container for every session");
    }

    @Test
    void cliUserScopeContainerNameIsOsUserAndTwelveHexOfTheCanonicalPathWithTheFullPathLabelled() throws Exception {
        config = config.withDockerScope("user");
        Path a = Files.createDirectories(tmp.resolve("a"));
        Path b = Files.createDirectories(tmp.resolve("b"));
        Placement pa = cli(a).placement("c1");
        String hex = Placement.hash(a.toRealPath().toString()).substring(0, 12);
        assertEquals(RemoteExecSandboxExecutor.cliUserContainerName(System.getProperty("user.name"), hex), pa.name());
        assertTrue(pa.name().matches("jllm-[a-z0-9_.-]+-[0-9a-f]{12}"), pa.name());
        assertEquals(pa.name(), cli(a).placement("c2").name(), "same path, same name");
        assertNotEquals(pa.name(), cli(b).placement("c1").name(), "different paths differ");
        assertEquals(a.toRealPath().toString(), pa.projectPath(), "the full path goes in the label");
        assertTrue(cli(a).sandboxStatus("c1").contains("project: " + a.toRealPath()), "/status shows it");
        // odd user names stay valid docker name parts
        assertEquals("jllm-john_doe-" + hex, RemoteExecSandboxExecutor.cliUserContainerName("John Doe", hex));
        assertEquals("jllm-u_x-" + hex, RemoteExecSandboxExecutor.cliUserContainerName("_x", hex));
        // a symbolic link to the project is canonicalised to the same container
        Path link = tmp.resolve("link");
        try {
            Files.createSymbolicLink(link, a);
        } catch (UnsupportedOperationException | java.io.IOException e) {
            return; // no symbolic links here (Windows without the privilege)
        }
        assertEquals(pa.name(), cli(link).placement("c1").name());
        assertEquals(pa.project(), cli(link).placement("c1").project());
        box_label(cli(a));
    }

    private void box_label(RemoteExecSandboxExecutor box) throws Exception {
        assertEquals(0, box.execute("c1", "true", T).exitCode());
        String create = String.join(" ", docker.first("create"));
        assertTrue(create.contains("--label jllm.path="), create);
    }

    @Test
    void webScopeKeysNamesAndVolumes() throws Exception {
        Path base = Files.createDirectories(tmp.resolve("web"));
        Placement chat = web(base, c -> "alice", null, null).placement("chat-1");
        assertEquals("chat-1", chat.key());
        assertEquals("jllm-web-chat-1", chat.name());
        assertNull(chat.volume());
        assertEquals("alice", chat.userId());

        config = config.withDockerScope("user");
        RemoteExecSandboxExecutor box = web(base, c -> "alice", null, null);
        Placement user = box.placement("chat-1");
        assertEquals("alice", user.key());
        assertEquals("jllm-web-user-alice", user.name());
        assertEquals("jllm-alice", user.volume());
        assertEquals(user.name(), box.placement("chat-2").name());
        assertEquals("user/alice", user.ownerKey());
        assertEquals(16, Placement.safe("a b@c").length(), "odd ids are hashed");

        // no user known: stricter per-chat container, with a warning
        Placement none = web(base, c -> null, null, null).placement("chat-9");
        assertFalse(none.userScope());
        assertEquals("jllm-web-chat-9", none.name());
        assertFalse(warnings.isEmpty());
    }

    @Test
    void webScopeNamesAreMixedWithTheInstallationIdSoTwoInstallationsNeverCollide() throws Exception {
        Path base = Files.createDirectories(tmp.resolve("web-install"));
        RemoteExecSandboxExecutor chatBox = web(base, c -> "alice", null, null).installationId(() -> "prod");
        Placement chat = chatBox.placement("chat-1");
        assertEquals("chat-1", chat.key(), "the registry/lease key is still the plain chat id");
        assertEquals("jllm-web-prod-chat-1", chat.name(), "the installation id is mixed into the container name");

        config = config.withDockerScope("user");
        RemoteExecSandboxExecutor userBox = web(base, c -> "alice", null, null).installationId(() -> "prod");
        Placement user = userBox.placement("chat-1");
        assertEquals("jllm-web-user-prod-alice", user.name());
        assertEquals("jllm-prod-alice", user.volume());

        RemoteExecSandboxExecutor otherInstall = web(base, c -> "alice", null, null).installationId(() -> "staging");
        assertNotEquals(user.name(), otherInstall.placement("chat-1").name(),
                "the same user id from another installation never collides on a container name");
        assertNotEquals(user.volume(), otherInstall.placement("chat-1").volume());
    }

    @Test
    void policyScopeOverridesTheConfiguration() throws Exception {
        Path base = Files.createDirectories(tmp.resolve("web"));
        RemoteExecSandboxExecutor box = web(base, c -> "alice",
                c -> c.equals("temp") ? new SandboxPolicy("hardened", "user", "128m", null, 64, null, new DockerHostSpec("h", "tcp://h:1", null, null, false), null, null)
                        : null, null);
        Placement p = box.placement("temp");
        assertTrue(p.userScope() && p.docker().hardened());
        assertEquals("128m", p.docker().memory());
        assertEquals(64, p.docker().pidsLimit());
        assertEquals("1.0", p.docker().cpus(), "unset keeps the configuration");
        assertEquals("tcp://h:1", p.dockerHost());
        Placement other = box.placement("normal");
        assertFalse(other.userScope() || other.docker().hardened());
        assertNull(other.dockerHost());
    }

    // ── user scope ────────────────────────────────────────────────────────────

    @Test
    void userScopeSharesOneContainerWithOneDirectoryPerChat() throws Exception {
        config = config.withDockerScope("user");
        Path base = Files.createDirectories(tmp.resolve("web"));
        RemoteExecSandboxExecutor box = web(base, c -> "alice", null, null);
        assertEquals("/workspace/chat-1", box.displayPath(box.workDir("chat-1")));
        assertEquals("/workspace/chat-1/.jllm/scratchpad/main", box.displayPath(box.scratchDir("chat-1", "main")));

        assertEquals(0, box.execute("chat-1", "echo one > f.txt; pwd", T).exitCode());
        assertEquals(0, box.execute("chat-2", "echo two > f.txt", T).exitCode());
        assertEquals(1, docker.count("create"), "one container for the user's chats");
        String create = String.join(" ", docker.first("create"));
        assertTrue(create.contains("--name jllm-web-user-alice"), create);
        assertTrue(create.contains("-v jllm-alice:/workspace"), create);
        assertTrue(create.contains("--label jllm.scope=user"), create);
        assertTrue(create.contains("--label jllm.user=alice"), create);
        assertEquals("one", Files.readString(tmp.resolve("ws/chat-1/f.txt")).strip());
        assertEquals("two", Files.readString(tmp.resolve("ws/chat-2/f.txt")).strip());

        // the file tools see the chat's directory (X-Jllm-Chat), not the whole volume
        assertEquals("1\tone\n", run(box, "read_file", "chat-1", "{\"path\":\"f.txt\"}"));
        assertEquals("1\ttwo\n", run(box, "read_file", "chat-2", "{\"path\":\"f.txt\"}"));
        run(box, "write_file", "chat-1", "{\"path\":\"sub/g.txt\",\"content\":\"g\"}");
        assertEquals("g", Files.readString(tmp.resolve("ws/chat-1/sub/g.txt")));
        assertThrows(IllegalArgumentException.class, () -> run(box, "read_file", "chat-1", "{\"path\":\"../chat-2/f.txt\"}"));
    }

    /** The context {@code RunJsTool.run} gives the script's tool calls: {@code LoopRunScope.jail} of the chat's context. */
    private static String scripted(RemoteExecSandboxExecutor box, String tool, String chat, String json) throws Exception {
        var files = box.files(chat, "main");
        ToolContext c = new ToolContext(chat, box.workDir(chat), box.scratchDir(chat, "main"), false, null,
                org.kendar.llm.harness.permission.PermissionMode.DEFAULT, null,
                box.sharedWorkDir() ? new ScratchJailBackend(files) : files);
        for (HarnessTool t : new FileSystemAgentTools().tools()) {
            if (t.name().equals(tool)) return t.execute(c, JSON.readTree(json));
        }
        throw new IllegalArgumentException(tool);
    }

    @Test
    void scriptFileJailRootMatchesTheLayoutOnTheRemoteRunner() throws Exception {
        // CLI: the project is shared, the jail is the agent's scratch directory, in the container
        Path project = Files.createDirectories(tmp.resolve("project"));
        Files.writeString(tmp.resolve("ws/secret.txt"), "project data"); // the fake docker's /workspace
        RemoteExecSandboxExecutor cli = cli(project);
        assertTrue(cli.sharedWorkDir());
        assertEquals(cli.displayPath(cli.scratchDir("c1", "main")), new ScratchJailBackend(cli.files("c1", "main")).workRoot());
        assertEquals(0, cli.execute("c1", "cat secret.txt", T).exitCode(), "the project is in the container");
        scripted(cli, "write_file", "c1", "{\"path\":\"mine.txt\",\"content\":\"x\"}");
        assertTrue(Files.exists(tmp.resolve("ws/.jllm/scratchpad/main/mine.txt")), "written in the agent's scratch dir");
        for (String path : new String[]{"secret.txt", "../../../secret.txt", "/workspace/secret.txt"}) {
            assertThrows(Exception.class, () -> scripted(cli, "read_file", "c1", "{\"path\":\"" + path + "\"}"), path);
        }
        // web, user scope: the work dir is the chat's own directory, a script cannot leave it for another chat's
        config = config.withDockerScope("user");
        Path base = Files.createDirectories(tmp.resolve("web"));
        RemoteExecSandboxExecutor web = web(base, c -> "alice", null, null);
        assertFalse(web.sharedWorkDir(), "the work dir belongs to the chat: no extra jail");
        assertEquals(web.displayPath(web.workDir("chat-1")), web.files("chat-1", "main").workRoot());
        assertEquals(0, web.execute("chat-2", "echo two > f.txt", T).exitCode());
        scripted(web, "write_file", "chat-1", "{\"path\":\"g.txt\",\"content\":\"g\"}");
        assertEquals("g", Files.readString(tmp.resolve("ws/chat-1/g.txt")));
        assertThrows(Exception.class, () -> scripted(web, "read_file", "chat-1", "{\"path\":\"../chat-2/f.txt\"}"));
    }

    @Test
    void deletingAChatInUserScopeRemovesOnlyItsDirectory() throws Exception {
        config = config.withDockerScope("user");
        Path base = Files.createDirectories(tmp.resolve("web"));
        RemoteExecSandboxExecutor box = web(base, c -> "alice", null, null);
        box.execute("chat-1", "echo one > f.txt", T);
        box.execute("chat-2", "echo two > f.txt", T);
        box.deleteWorkDir("chat-1");
        assertFalse(Files.exists(tmp.resolve("ws/chat-1")));
        assertTrue(Files.exists(tmp.resolve("ws/chat-2/f.txt")));
        assertEquals(0, docker.count("rm"), "the shared container stays");
        assertFalse(Files.exists(base.resolve("chat-1")));
    }

    @Test
    void chatScopeDeleteRemovesTheContainerAndItsBackup() throws Exception {
        Path base = Files.createDirectories(tmp.resolve("web"));
        RemoteExecSandboxExecutor box = web(base, c -> "alice", null, null);
        box.execute("chat-1", "echo x > f.txt", T);
        assertTrue(box.backup("chat-1").startsWith("Backed up"));
        assertTrue(Files.isDirectory(base.resolve(".snapshots/chat/chat-1")));
        box.deleteWorkDir("chat-1");
        assertFalse(Files.exists(base.resolve("chat-1")));
        assertEquals(1, docker.count("rmi"), "the image of the backup goes too");
        assertTrue(docker.count("rm") >= 1);
    }

    // ── profiles ──────────────────────────────────────────────────────────────

    @Test
    void standardProfileGetsANetworkOfItsOwnPerChat() throws Exception {
        Path base = Files.createDirectories(tmp.resolve("web"));
        RemoteExecSandboxExecutor box = web(base, null, null, null);
        box.execute("c1", "true", T);
        String create = String.join(" ", docker.first("create"));
        assertTrue(create.contains("--network jllm-web-c1"), "not docker's shared default bridge: " + create);
        assertTrue(create.contains("-p 127.0.0.1::8080"), create);
        assertEquals(java.util.Set.of("jllm-web-c1"), docker.networks);
        List<String> made = docker.calls.stream().filter(c -> c.size() > 2 && c.get(1).equals("network")
                && c.get(2).equals("create")).findFirst().orElseThrow();
        assertTrue(String.join(" ", made).contains("--label jllm=1"), made.toString());
        assertTrue(docker.calls.indexOf(made) < docker.calls.indexOf(docker.first("create")), "network before container");

        docker.stopDaemon(); // the fake docker knows one container: forget it so the next chat makes its own
        box.execute("c2", "true", T);
        assertEquals(java.util.Set.of("jllm-web-c1", "jllm-web-c2"), docker.networks, "another chat, another network");

        box.deleteWorkDir("c1");
        assertEquals(java.util.Set.of("jllm-web-c2"), docker.networks, "removed with its container");
    }

    @Test
    void userScopeSharesOneNetworkPerUserAndUsersNeverShareOne() throws Exception {
        config = config.withDockerScope("user");
        Path base = Files.createDirectories(tmp.resolve("web"));
        RemoteExecSandboxExecutor box = web(base, c -> c.startsWith("a") ? "alice" : "bob", null, null);
        box.execute("a1", "true", T);
        box.execute("a2", "true", T);
        assertEquals(java.util.Set.of("jllm-web-user-alice"), docker.networks, "one network for all of alice's chats");
        docker.stopDaemon(); // the fake docker knows one container: forget it so the next user makes their own
        box.execute("b1", "true", T);
        assertEquals(java.util.Set.of("jllm-web-user-alice", "jllm-web-user-bob"), docker.networks);
    }

    @Test
    void hardenedProfileHasNoNetworkAndTheDaemonIsReachedThroughTheTunnel() throws Exception {
        config = config.withDockerProfile("hardened");
        RemoteExecSandboxExecutor box = web(Files.createDirectories(tmp.resolve("web")), null, null, null);
        ExecutionResult r = box.execute("c1", "echo tunnel; echo data > d.txt", T);
        assertEquals(0, r.exitCode(), r.stderr());
        assertTrue(r.stdout().contains("tunnel"));
        String create = String.join(" ", docker.first("create"));
        for (String flag : List.of("--network none", "--read-only", "--cap-drop ALL", "no-new-privileges",
                "--memory 512m", "--pids-limit 256", "--user 1000:1000", "--tmpfs /tmp:rw,size=64m",
                "--label jllm.profile=hardened")) {
            assertTrue(create.contains(flag), flag + " in " + create);
        }
        assertFalse(create.contains(" -p "), "docker cannot publish a port without a network: " + create);
        assertEquals(0, docker.count("port"));
        List<String> exec = docker.calls.stream()
                .filter(c -> c.size() > 2 && c.get(1).equals("exec") && c.get(2).equals("-i")).findFirst()
                .orElseThrow(() -> new AssertionError("the daemon is reached with docker exec -i"));
        assertEquals(List.of("exec", "-i", "jllm-web-c1", "python", "-c"), exec.subList(1, 6));
        assertTrue(exec.get(6).startsWith("import base64;exec(base64.b64decode('"), exec.get(6));
        // the file tools use the same tunnel
        assertEquals("1\tdata\n", run(box, "read_file", "c1", "{\"path\":\"d.txt\"}"));
    }

    @Test
    void runtimeOptionIsPassedValidatedAndPartOfTheHash() throws Exception {
        RemoteExecSandboxExecutor box = web(Files.createDirectories(tmp.resolve("web")), null, null, null);
        assertEquals(0, box.execute("c1", "echo a", T).exitCode());
        assertFalse(String.join(" ", docker.first("create")).contains("--runtime"), "empty = the Docker default");
        assertEquals(1, docker.count("create"));

        config = config.withDocker(config.sandbox().docker().toBuilder().runtime("runsc").build());
        assertEquals(0, web(Files.createDirectories(tmp.resolve("web")), null, null, null).execute("c1", "echo b", T).exitCode());
        assertEquals(2, docker.count("create"), "a changed runtime recreates the container");
        assertTrue(String.join(" ", docker.calls.stream().filter(c -> c.size() > 1 && c.get(1).equals("create"))
                .reduce((a, b) -> b).orElseThrow()).contains("--runtime runsc"));

        config = config.withDocker(config.sandbox().docker().toBuilder().runtime("bad name;rm").build());
        assertThrows(SandboxUnavailableException.class,
                () -> web(Files.createDirectories(tmp.resolve("web")), null, null, null).execute("c1", "echo c", T));
    }

    @Test
    void seccompProfileOptionIsPassedAndPartOfTheHash() throws Exception {
        RemoteExecSandboxExecutor box = web(Files.createDirectories(tmp.resolve("web")), null, null, null);
        assertEquals(0, box.execute("c1", "echo a", T).exitCode());
        assertFalse(String.join(" ", docker.first("create")).contains("seccomp="), "empty = the Docker default");
        assertEquals(1, docker.count("create"));

        config = config.withDocker(config.sandbox().docker().toBuilder()
                .seccompProfile("/profiles/jllm-sandbox.json").build());
        assertEquals(0, web(Files.createDirectories(tmp.resolve("web")), null, null, null).execute("c1", "echo b", T).exitCode());
        assertEquals(2, docker.count("create"), "a changed seccomp profile recreates the container");
        assertTrue(String.join(" ", docker.calls.stream().filter(c -> c.size() > 1 && c.get(1).equals("create"))
                .reduce((a, b) -> b).orElseThrow()).contains("--security-opt seccomp=/profiles/jllm-sandbox.json"));
    }

    @Test
    void apparmorProfileOptionIsValidatedAndPartOfTheHash() throws Exception {
        RemoteExecSandboxExecutor box = web(Files.createDirectories(tmp.resolve("web")), null, null, null);
        assertEquals(0, box.execute("c1", "echo a", T).exitCode());
        assertFalse(String.join(" ", docker.first("create")).contains("apparmor="), "empty = no profile");
        assertEquals(1, docker.count("create"));

        config = config.withDocker(config.sandbox().docker().toBuilder().apparmorProfile("jllm-sandbox").build());
        assertEquals(0, web(Files.createDirectories(tmp.resolve("web")), null, null, null).execute("c1", "echo b", T).exitCode());
        assertEquals(2, docker.count("create"), "a changed apparmor profile recreates the container");
        assertTrue(String.join(" ", docker.calls.stream().filter(c -> c.size() > 1 && c.get(1).equals("create"))
                .reduce((a, b) -> b).orElseThrow()).contains("--security-opt apparmor=jllm-sandbox"));

        config = config.withDocker(config.sandbox().docker().toBuilder().apparmorProfile("bad name;rm").build());
        assertThrows(SandboxUnavailableException.class,
                () -> web(Files.createDirectories(tmp.resolve("web")), null, null, null).execute("c1", "echo c", T));
    }

    @Test
    void anAdminGrantGivesTheHardenedProfileTheDefaultNetwork() throws Exception {
        config = config.withDockerProfile("hardened");
        RemoteExecSandboxExecutor box = web(Files.createDirectories(tmp.resolve("web")), null,
                c -> new SandboxPolicy(null, null, null, null, null, "default", null, null, null), null);
        assertEquals(0, box.execute("c1", "true", T).exitCode());
        String create = String.join(" ", docker.first("create"));
        assertTrue(create.contains("--network jllm-web-c1"), "granted a network: its own, not the default bridge: " + create);
        assertTrue(create.contains("-p 127.0.0.1::8080"), create);
        assertTrue(docker.calls.stream().noneMatch(c -> c.size() > 2 && c.get(1).equals("exec") && c.get(2).equals("-i")),
                "no tunnel when the container has a network");
    }

    @Test
    void policyLimitsFeedTheContainerAndRecreateItWhenTheyChange() throws Exception {
        Path base = Files.createDirectories(tmp.resolve("web"));
        web(base, null, c -> new SandboxPolicy(null, null, "128m", "0.5", 64, null, null, null, null), null)
                .execute("c1", "true", T);
        String create = String.join(" ", docker.first("create"));
        assertTrue(create.contains("--memory 128m") && create.contains("--cpus 0.5") && create.contains("--pids-limit 64"), create);
        docker.stopDaemonKeepContainer();
        web(base, null, c -> new SandboxPolicy(null, null, "256m", "0.5", 64, null, null, null, null), null)
                .execute("c1", "true", T);
        assertEquals(2, docker.count("create"), "other limits: the container is made again");
    }

    // ── backups ───────────────────────────────────────────────────────────────

    @Test
    void closeBacksUpWithImageAndRecordAndTheNextContainerRestoresFromThem() throws Exception {
        Path base = Files.createDirectories(tmp.resolve("web"));
        RemoteExecSandboxExecutor box = web(base, c -> "alice", null, null);
        box.execute("chat-1", "echo kept > keep.txt", T);
        box.close();
        BackupRecord rec = new FileBackupRecordStore(k -> base.resolve("chat-1/.jllm"), base).get("chat/chat-1").orElseThrow();
        assertTrue(rec.image().startsWith("jllm-backup/web-chat-chat-1:g"), rec.image());
        assertNotNull(rec.snapshot());
        assertEquals("default", rec.dockerHost());
        assertEquals("alice", rec.userId());
        assertEquals(0, rec.expiresAt());
        assertEquals(1, docker.count("commit"));
        assertTrue(docker.first("commit").contains(rec.image()));
        assertFalse(String.join(" ", docker.first("commit")).contains("JLLM_TOKEN"), "nothing to blank: the token is never in the container config");
        docker.stopDaemon();
        assertEquals("kept", web(base, c -> "alice", null, null).execute("chat-1", "cat keep.txt", T).stdout().strip());
        String create = String.join(" ", docker.calls.stream().filter(c -> c.get(1).equals("create")).reduce((a, b) -> b).orElseThrow());
        assertTrue(create.contains(rec.image() + " python"), "created from the committed image: " + create);
    }

    @Test
    void theImageIsNotUsedOnAnotherDockerHostButTheTarballStillRestores() throws Exception {
        Path base = Files.createDirectories(tmp.resolve("web"));
        RemoteExecSandboxExecutor box = web(base, null, null, null);
        box.execute("chat-1", "echo kept > keep.txt", T);
        box.close();
        docker.stopDaemon();
        RemoteExecSandboxExecutor other = web(base, null, c -> new SandboxPolicy(null, null, null, null, null, null, new DockerHostSpec("e", "tcp://elsewhere:2375", null, null, false), null, null), null);
        // the record says "default": the override host cannot use that image, but the tarball restores
        Placement p = other.placement("chat-1");
        DockerEndpoint ep = new DockerEndpoint(config, docker, p.dockerHost(), true);
        WorkspaceBackups wb = new WorkspaceBackups(new ChatDirLayout(base), RemoteExecSandboxExecutor.Kind.WEB, base, null, null, null);
        assertNull(wb.usableImage(p, ep));
        assertNotNull(wb.initialWorkspace(p, false));
    }

    @Test
    void aWorkspaceOverTheQuotaIsNotBackedUpAndTheContainerIsKept() throws Exception {
        config = withCleanup(cleanup(0, "stop", 0, 10));
        Path base = Files.createDirectories(tmp.resolve("web"));
        RemoteExecSandboxExecutor box = web(base, null, null, null);
        box.execute("chat-1", "head -c 5000 /dev/zero > big.bin", T);
        String msg = box.backup("chat-1");
        assertTrue(msg.startsWith("Backup refused") && msg.contains("over the limit"), msg);
        assertFalse(Files.exists(base.resolve(".snapshots/chat/chat-1")));
        long removed = docker.count("rm");
        box.close();
        assertEquals(removed, docker.count("rm"), "container kept so the files are not lost");
        assertTrue(warnings.stream().anyMatch(w -> w.contains("was kept")), warnings.toString());
    }

    @Test
    void aBackupBiggerThanTheQuotaIsNeverDownloadedWhole() throws Exception {
        // random data does not compress: the archive is over quota + 1 MiB, so the download stops at the cap
        config = withCleanup(cleanup(0, "stop", 0, 1000));
        Path base = Files.createDirectories(tmp.resolve("web"));
        RemoteExecSandboxExecutor box = web(base, null, null, null);
        assertEquals(0, box.execute("chat-1", "head -c 3000000 /dev/urandom > big.bin", T).exitCode());
        String msg = box.backup("chat-1");
        assertTrue(msg.startsWith("Backup refused") && msg.contains("over the limit"), msg);
        assertFalse(Files.exists(base.resolve(".snapshots/chat/chat-1")));
    }

    @Test
    void theSweepWarnsAboutAWorkspaceOverTheQuota() throws Exception {
        Assumptions.assumeTrue(has("du", "-sb", "."), "du -sb needed");
        config = withCleanup(cleanup(0, "stop", 0, 10));
        RemoteExecSandboxExecutor box = web(Files.createDirectories(tmp.resolve("web")), null, null, null);
        box.execute("chat-1", "head -c 5000 /dev/zero > big.bin; echo hi > small.txt", T);
        box.sweep(System.currentTimeMillis());
        assertTrue(warnings.stream().anyMatch(w -> w.contains("over its limit")), warnings.toString());
        // file writes of a flagged workspace are refused, reads and the shell (to delete files) are not
        Exception e = assertThrows(IllegalArgumentException.class,
                () -> run(box, "write_file", "chat-1", "{\"path\":\"x.txt\",\"content\":\"x\"}"));
        assertTrue(e.getMessage().contains("over its size limit"), e.getMessage());
        assertTrue(run(box, "read_file", "chat-1", "{\"path\":\"small.txt\"}").contains("hi"));
        assertEquals(0, box.execute("chat-1", "rm big.bin", T).exitCode());
        box.sweep(System.currentTimeMillis());
        run(box, "write_file", "chat-1", "{\"path\":\"x.txt\",\"content\":\"x\"}"); // under the quota again
    }

    // ── sweep ─────────────────────────────────────────────────────────────────

    @Test
    void idleContainersAreBackedUpAndRemovedThenRestoredOnNextUse() throws Exception {
        config = withCleanup(cleanup(5, "backup-remove", 7, 0));
        Path base = Files.createDirectories(tmp.resolve("web"));
        RemoteExecSandboxExecutor box = web(base, null, null, null);
        box.execute("chat-1", "echo kept > keep.txt", T);
        long now = System.currentTimeMillis();
        assertTrue(box.sweep(now + 60_000).isEmpty(), "not idle long enough");
        assertEquals(List.of("backed up and removed jllm-web-chat-1"), box.sweep(now + 6 * 60_000));
        assertTrue(Files.isDirectory(base.resolve(".snapshots/chat/chat-1")));
        BackupRecord rec = new FileBackupRecordStore(k -> base.resolve("chat-1/.jllm"), base).get("chat/chat-1").orElseThrow();
        assertTrue(rec.expiresAt() > now, "retention of 7 days");
        docker.stopDaemon();
        assertEquals("kept", box.execute("chat-1", "cat keep.txt", T).stdout().strip());
        assertEquals(2, docker.count("create"));
    }

    @Test
    void imageOverTheCapIsDroppedAndOnlyTheZipIsKept() throws Exception {
        config = withCleanup(new HarnessConfig.Cleanup(0, "stop", 0, 0, 1000, 0));
        Path base = Files.createDirectories(tmp.resolve("web"));
        RemoteExecSandboxExecutor box = web(base, null, null, null);
        box.execute("chat-1", "echo kept > keep.txt", T);
        docker.imageSize = 5000;
        box.backup("chat-1");
        BackupRecordStore store = new FileBackupRecordStore(k -> base.resolve("chat-1/.jllm"), base);
        assertNull(store.get("chat/chat-1").orElseThrow().image(), "over the cap: no image in the record");
        assertEquals(1, docker.count("rmi"), "and the committed image is removed");
        assertTrue(Files.isDirectory(base.resolve(".snapshots/chat/chat-1")));

        docker.imageSize = 500;
        box.backup("chat-1");
        assertNotNull(store.get("chat/chat-1").orElseThrow().image(), "under the cap the image is kept");
        assertEquals(1, docker.count("rmi"));
    }

    @Test
    void imageCapZeroMeansNoLimit() throws Exception {
        config = withCleanup(new HarnessConfig.Cleanup(0, "stop", 0, 0, 0, 0));
        Path base = Files.createDirectories(tmp.resolve("web"));
        RemoteExecSandboxExecutor box = web(base, null, null, null);
        box.execute("chat-1", "true", T);
        docker.imageSize = Long.MAX_VALUE;
        box.backup("chat-1");
        assertNotNull(new FileBackupRecordStore(k -> base.resolve("chat-1/.jllm"), base).get("chat/chat-1").orElseThrow().image());
    }

    @Test
    void eachBackupIsANewImageAndOlderOnesAreRemovedByDefault() throws Exception {
        Path base = Files.createDirectories(tmp.resolve("web"));
        RemoteExecSandboxExecutor box = web(base, null, null, null);
        BackupRecordStore store = new FileBackupRecordStore(k -> base.resolve("chat-1/.jllm"), base);
        box.execute("chat-1", "true", T);
        box.backup("chat-1");
        String first = store.get("chat/chat-1").orElseThrow().image();
        box.backup("chat-1");
        String second = store.get("chat/chat-1").orElseThrow().image();
        assertNotEquals(first, second, "a tag per generation");
        assertEquals(java.util.Set.of(second), docker.images, "keepImages 0: only the newest is left");
    }

    @Test
    void keepImagesKeepsThatManyOlderImages() throws Exception {
        config = withCleanup(new HarnessConfig.Cleanup(0, "stop", 0, 0, 0, 1));
        Path base = Files.createDirectories(tmp.resolve("web"));
        RemoteExecSandboxExecutor box = web(base, null, null, null);
        BackupRecordStore store = new FileBackupRecordStore(k -> base.resolve("chat-1/.jllm"), base);
        box.execute("chat-1", "true", T);
        List<String> made = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            box.backup("chat-1");
            made.add(store.get("chat/chat-1").orElseThrow().image());
        }
        assertEquals(java.util.Set.of(made.get(1), made.get(2)), docker.images, "the newest and one older");
    }

    @Test
    void expiryRemovesEveryImageGeneration() throws Exception {
        config = withCleanup(new HarnessConfig.Cleanup(0, "stop", 0, 0, 0, 5));
        Path base = Files.createDirectories(tmp.resolve("web"));
        RemoteExecSandboxExecutor box = web(base, null, null, null);
        box.execute("chat-1", "true", T);
        box.backup("chat-1");
        box.backup("chat-1");
        assertEquals(2, docker.images.size());
        BackupRecordStore store = new FileBackupRecordStore(k -> base.resolve("chat-1/.jllm"), base);
        BackupRecord rec = store.get("chat/chat-1").orElseThrow();
        store.put("chat/chat-1", new BackupRecord(rec.image(), rec.snapshot(), rec.dockerHost(), rec.createdAt(),
                1, rec.userId()));
        box.sweep();
        assertTrue(docker.images.isEmpty(), docker.images.toString());
    }

    @Test
    void sweepSkipsAContainerWithARunningCommandAndTheIdleClockStartsWhenItEnds() throws Exception {
        config = withCleanup(cleanup(1, "stop", 0, 0));
        RemoteExecSandboxExecutor box = web(Files.createDirectories(tmp.resolve("web")), null, null, null);
        box.execute("chat-1", "true", T);
        long later = System.currentTimeMillis() + 2 * 60_000;
        Thread t = new Thread(() -> box.execute("chat-1", "sleep 3", T));
        t.start();
        try {
            long end = System.currentTimeMillis() + 10_000;
            while (!box.registryBusy("chat-1") && System.currentTimeMillis() < end) Thread.sleep(20);
            assertTrue(box.registryBusy("chat-1"), "the command is running");
            assertTrue(box.sweep(later).isEmpty(), "a busy container is never reaped, however old its last use");
        } finally {
            t.join();
        }
        assertFalse(box.registryBusy("chat-1"));
        assertTrue(box.sweep(System.currentTimeMillis() + 30_000).isEmpty(), "idle time counts from the end of the command");
        assertEquals(List.of("stopped jllm-web-chat-1"), box.sweep(System.currentTimeMillis() + 2 * 60_000));
    }

    @Test
    void sweepAppliesThePolicyOfEachRole() throws Exception {
        Path base = Files.createDirectories(tmp.resolve("web"));
        var stop = new HarnessConfig.Cleanup(1, "stop", 0, 0, 0, 0);
        var never = new HarnessConfig.Cleanup(0, "stop", 0, 0, 0, 0);
        RemoteExecSandboxExecutor box = web(base, null,
                c -> new SandboxPolicy(null, null, null, null, null, null, null, c.equals("a") ? stop : never, null), null);
        box.execute("a", "true", T);
        box.execute("b", "true", T);
        assertEquals(List.of("stopped jllm-web-a"), box.sweep(System.currentTimeMillis() + 2 * 60_000));
    }

    @Test
    void hostSpecGivesTheTrustStoreAndMakesARemoteHostRemote() throws Exception {
        Path base = Files.createDirectories(tmp.resolve("web"));
        var spec = new DockerHostSpec("far", "tcp://far.example:2376", "/etc/far.p12", "pw", false);
        Placement p = web(base, null, c -> new SandboxPolicy(null, null, null, null, null, null, spec, null, null), null)
                .placement("c1");
        assertEquals("tcp://far.example:2376", p.dockerHost());
        assertEquals("/etc/far.p12", p.docker().trustStore());
        assertEquals("pw", p.docker().trustStorePassword());
        assertFalse(p.docker().allowInsecure());
        assertTrue(p.docker().remote(), "its published ports are reached over the network");
        Placement local = web(base, null, c -> new SandboxPolicy(null, null, null, null, null, null,
                new DockerHostSpec("l", "unix:///var/run/docker.sock", null, null, true), null, null), null).placement("c1");
        assertFalse(local.docker().remote());
        assertNull(web(base, null, null, null).placement("c1").dockerHost(), "no host: the process's own");
    }

    @Test
    void theDockerHostOfEachUserResolvesInThePlacementOfTheirChats() throws Exception {
        Path base = Files.createDirectories(tmp.resolve("web"));
        var west = new DockerHostSpec("west", "ssh://jllm@west", null, null, false);
        java.util.Map<String, String> userOfChat = java.util.Map.of("c-alice", "alice", "c-bob", "bob");
        java.util.Map<String, DockerHostSpec> hostOfUser = java.util.Map.of("alice", west);
        RemoteExecSandboxExecutor box = web(base, userOfChat::get, c -> new SandboxPolicy(null, null, null, null, null, null,
                hostOfUser.get(userOfChat.get(c)), null, null), null);
        assertEquals("ssh://jllm@west", box.placement("c-alice").dockerHost());
        assertNull(box.placement("c-bob").dockerHost(), "no override: the main host");
    }

    @Test
    void lifecycleEventsReachTheSinkWithTheContainerCount() throws Exception {
        Path base = Files.createDirectories(tmp.resolve("web"));
        List<SandboxEvent> events = new ArrayList<>();
        RemoteExecSandboxExecutor box = web(base, c -> "alice", null, null).onEvent(events::add);
        box.execute("chat-1", "echo hi > f.txt", T);
        assertEquals("start", events.get(0).action());
        assertEquals("jllm-web-chat-1", events.get(0).container());
        assertEquals("alice", events.get(0).user());
        assertEquals(1, events.get(0).containers());
        assertEquals(java.util.Map.of("default", 1), events.get(0).containersPerHost());
        box.close();
        List<String> actions = events.stream().map(SandboxEvent::action).toList();
        assertTrue(actions.contains("backup"), actions.toString());
        box.execute("chat-2", "true", T);
        box.dropUser("alice");
        actions = events.stream().map(SandboxEvent::action).toList();
        assertEquals("drop", actions.get(actions.size() - 1), actions.toString());
        assertEquals(0, events.get(events.size() - 1).containers(), "nothing tracked after the drop");
        assertEquals(java.util.Map.of("default", 0), events.get(events.size() - 1).containersPerHost(),
                "a host that had containers is reported with 0");
        // a failing sink never breaks the sandbox
        RemoteExecSandboxExecutor boom = web(base, c -> "alice", null, null).onEvent(e -> { throw new IllegalStateException("x"); });
        assertEquals(0, boom.execute("chat-3", "true", T).exitCode());
    }

    // ── G7: failures fail the call, the next call recovers ────────────────────

    @Test
    void aDaemonThatDiesFailsTheCurrentCallClearlyAndTheNextCallRestartsAndKeepsTheFiles() throws Exception {
        Path base = Files.createDirectories(tmp.resolve("web"));
        RemoteExecSandboxExecutor box = web(base, c -> "alice", null, null);
        assertEquals(0, box.execute("chat-1", "echo kept > f.txt", T).exitCode());
        docker.stopDaemonKeepContainer(); // the daemon crashed, the container is still there
        var failed = box.execute("chat-1", "cat f.txt", T);
        assertNotEquals(0, failed.exitCode(), "this call fails");
        assertTrue(failed.stderr().contains("Sandbox unavailable"), failed.stderr());
        var again = box.execute("chat-1", "cat f.txt", T); // get-or-start: reattach to the stopped container
        assertEquals(0, again.exitCode(), again.stderr());
        assertEquals("kept", again.stdout().strip());
        assertEquals(1, docker.count("create"), "the same container, not a new one");
    }

    @Test
    void aFailedContainerCreationRaisesACreateFailedEventAndStillFailsTheCall() throws Exception {
        Path base = Files.createDirectories(tmp.resolve("web"));
        List<SandboxEvent> events = new ArrayList<>();
        RemoteExecSandboxExecutor box = web(base, c -> "alice", null, null).onEvent(events::add);
        docker.versionFails = true;
        assertThrows(SandboxUnavailableException.class, () -> box.execute("chat-1", "true", T));
        SandboxEvent failed = events.stream().filter(e -> e.action().equals("create.failed")).findFirst().orElseThrow();
        assertEquals("alice", failed.user());
        assertTrue(failed.detail().contains("Docker sandbox unavailable"), failed.detail());
        assertEquals(0, events.stream().filter(e -> e.action().equals("start")).count());
        docker.versionFails = false;
        assertEquals(0, box.execute("chat-1", "true", T).exitCode());
        assertEquals(1, events.stream().filter(e -> e.action().equals("start")).count());
    }

    @Test
    void aDockerHostThatIsDownRaisesTheErrorOfTheToolCallAndCallsWorkOnceItIsBack() throws Exception {
        Path base = Files.createDirectories(tmp.resolve("web"));
        RemoteExecSandboxExecutor box = web(base, c -> "alice", null, null);
        docker.versionFails = true;
        SandboxUnavailableException e = assertThrows(SandboxUnavailableException.class, () -> box.execute("chat-1", "true", T));
        assertTrue(e.getMessage().contains("Docker sandbox unavailable"), e.getMessage());
        assertThrows(SandboxUnavailableException.class, () -> box.execute("chat-1", "true", T), "still down: still an error");
        assertEquals(0, docker.count("create"), "nothing was started on a dead host");
        docker.versionFails = false;
        assertEquals(0, box.execute("chat-1", "true", T).exitCode(), "recovered without a restart of the server");
    }

    @Test
    void aRestartedServerReattachesToTheContainersThatAreStillRunning() throws Exception {
        Path base = Files.createDirectories(tmp.resolve("web"));
        RemoteExecSandboxExecutor first = web(base, c -> "alice", null, null);
        assertEquals(0, first.execute("chat-1", "echo live > f.txt", T).exitCode());
        // a new JVM: an empty registry over the same docker daemon and container
        RemoteExecSandboxExecutor second = web(base, c -> "alice", null, null);
        var r = second.execute("chat-1", "cat f.txt", T);
        assertEquals("live", r.stdout().strip(), r.stderr());
        assertEquals(1, docker.count("create"), "reattached, not recreated");
    }

    @Test
    void aContainerThatIsGoneIsRestoredFromItsBackupAtTheNextCallAndNeverFallsBackToTheHost() throws Exception {
        Path base = Files.createDirectories(tmp.resolve("web"));
        RemoteExecSandboxExecutor box = web(base, c -> "alice", null, null);
        assertEquals(0, box.execute("chat-1", "echo saved > f.txt", T).exitCode());
        box.close(); // backed up and removed
        assertEquals(0, docker.count("create") - 1);
        docker.stopDaemon();
        var r = box.execute("chat-1", "cat f.txt", T);
        assertEquals("saved", r.stdout().strip(), r.stderr());
        // no fallback unless the role allows it: a dead host is an error, not the shared-local runner
        docker.versionFails = true;
        docker.stopDaemon();
        assertThrows(SandboxUnavailableException.class, () -> web(base, c -> "alice", null, null).execute("chat-9", "true", T));
    }

    @Test
    void stopActionStopsTheIdleContainerAndTheNextUseStartsIt() throws Exception {
        config = withCleanup(cleanup(1, "stop", 0, 0));
        RemoteExecSandboxExecutor box = web(Files.createDirectories(tmp.resolve("web")), null, null, null);
        box.execute("chat-1", "true", T);
        assertEquals(List.of("stopped jllm-web-chat-1"), box.sweep(System.currentTimeMillis() + 2 * 60_000));
        assertEquals(1, docker.count("stop"));
        assertEquals(0, box.execute("chat-1", "true", T).exitCode());
        assertEquals(1, docker.count("create"), "the stopped container is reused");
    }

    @Test
    void expiredBackupsAreDeletedByTheSweep() throws Exception {
        config = withCleanup(cleanup(0, "stop", 1, 0));
        Path base = Files.createDirectories(tmp.resolve("web"));
        RemoteExecSandboxExecutor box = web(base, null, null, null);
        box.execute("chat-1", "echo x > f", T);
        assertTrue(box.backup("chat-1").startsWith("Backed up"));
        assertTrue(box.sweep(System.currentTimeMillis()).isEmpty());
        List<String> done = box.sweep(System.currentTimeMillis() + 2 * 86_400_000L);
        assertEquals(List.of("expired backup chat/chat-1"), done);
        assertFalse(Files.exists(base.resolve(".snapshots/chat/chat-1")));
        assertFalse(Files.exists(base.resolve("chat-1/.jllm/backup.json")));
        assertEquals(1, docker.count("rmi"));
    }

    // ── dropped users and orphans ─────────────────────────────────────────────

    @Test
    void droppingAUserRemovesContainersVolumesBackupsAndRecords() throws Exception {
        config = config.withDockerScope("user");
        Path base = Files.createDirectories(tmp.resolve("web"));
        RemoteExecSandboxExecutor box = web(base, c -> "alice", null, null);
        box.execute("chat-1", "echo x > f", T);
        assertTrue(box.backup("chat-1").startsWith("Backed up"));
        Path tar = base.resolve(".snapshots/user/alice");
        assertTrue(Files.isDirectory(tar), "user-scope snapshots in a dot directory, not a chat directory");
        assertTrue(Files.isRegularFile(base.resolve(".sandbox/alice/backup.json")));
        docker.listing = "jllm-web-user-alice jllm.user=alice\n";
        List<String> removed = box.dropUser("alice");
        assertTrue(removed.contains("jllm-web-user-alice") && removed.contains("backup user/alice"), removed.toString());
        assertFalse(Files.exists(tar));
        assertFalse(Files.exists(base.resolve(".sandbox/alice/backup.json")));
        assertTrue(docker.count("rm") >= 1);
        assertEquals(1, docker.count("rmi"));
        assertTrue(docker.calls.stream().anyMatch(c -> c.size() > 3 && c.get(1).equals("volume") && c.get(2).equals("rm")
                && c.get(c.size() - 1).equals("jllm-alice")), "the named volume is removed");
    }

    @Test
    void lifecycleHookDropsEverythingOfOneUserAndNothingOfAnother() throws Exception {
        config = config.withDockerScope("user");
        Path base = Files.createDirectories(tmp.resolve("web"));
        RemoteExecSandboxExecutor box = web(base, c -> c.equals("chat-a") ? "alice" : "bob", null, null);
        var lifecycle = new org.kendar.llm.harness.identity.UserLifecycle();
        List<String> other = new java.util.ArrayList<>();
        lifecycle.register("sandbox", box::dropUser).register("later-step", other::add);
        box.execute("chat-a", "echo a > f", T);
        box.execute("chat-b", "echo b > f", T);
        assertTrue(box.backup("chat-a").startsWith("Backed up"));
        assertTrue(box.backup("chat-b").startsWith("Backed up"));
        Path alice = base.resolve(".snapshots/user/alice"), bob = base.resolve(".snapshots/user/bob");
        assertTrue(Files.isDirectory(alice) && Files.isDirectory(bob));
        docker.listing = "jllm-web-user-alice jllm.user=alice\n";
        docker.calls.clear();
        var result = lifecycle.drop("alice");
        assertTrue(result.complete(), result.toString());
        assertEquals(List.of("sandbox", "later-step"), result.done());
        assertEquals(List.of("alice"), other, "the registered hook gets the user id");
        assertFalse(Files.exists(alice));
        assertFalse(Files.exists(base.resolve(".sandbox/alice/backup.json")));
        assertTrue(Files.isDirectory(bob), "another user's snapshots stay");
        assertTrue(Files.isRegularFile(base.resolve(".sandbox/bob/backup.json")), "another user's record stays");
        assertTrue(docker.calls.stream().anyMatch(c -> c.size() > 3 && c.get(1).equals("volume") && c.get(2).equals("rm")
                && c.get(c.size() - 1).equals("jllm-alice")));
        assertTrue(docker.calls.stream().noneMatch(c -> c.contains("jllm-bob")), "bob's volume is not touched");
    }

    @Test
    void orphanSweepsTouchOnlyTheirScope() throws Exception {
        RemoteExecSandboxExecutor box = web(Files.createDirectories(tmp.resolve("web")), null, null, null);
        docker.listing = "jllm-web-gone jllm=1,jllm.kind=web,jllm.owner=gone,jllm.scope=chat\n"
                + "jllm-web-user-bob jllm=1,jllm.kind=web,jllm.owner=bob,jllm.scope=user\n";
        assertEquals(List.of("jllm-web-gone"), box.sweepOrphans(c -> false, List.of()), "user containers are not chats");
        docker.calls.clear();
        assertEquals(List.of("jllm-web-user-bob"), box.sweepOrphanUsers(u -> false, List.of()));
    }

    // ── status ────────────────────────────────────────────────────────────────

    @Test
    void statusDescribesRunnerProfileScopeAndContainer() throws Exception {
        config = config.withDockerProfile("hardened").withDockerScope("user");
        RemoteExecSandboxExecutor box = web(Files.createDirectories(tmp.resolve("web")), c -> "alice", null, null);
        String s = box.sandboxStatus("chat-1");
        assertTrue(s.contains("container") && s.contains("hardened") && s.contains("no network") && s.contains("scope: user")
                && s.contains("jllm-web-user-alice") && s.contains("/workspace/chat-1") && s.contains("run_js storage: host"), s);
        assertTrue(LocalSandboxExecutor.of(config).sandboxStatus("c").contains("no isolation"));
    }
}
