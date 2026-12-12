package org.kendar.llm.web;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.identity.UserRepository;
import org.kendar.llm.web.backup.BackupService;
import org.kendar.llm.web.commons.MaintenanceState;
import org.kendar.llm.web.commons.auth.PasswordHasher;
import org.springframework.context.ConfigurableApplicationContext;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/** The web jar subcommands backup, restore and maintenance over the same service as the admin API. */
class BackupCliTest {

    private static final Function<String, String> ENV = Map.of("BK_PASS", "correct horse battery")::get;

    @TempDir
    Path tmp;

    private final ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
    private final ByteArrayOutputStream errBytes = new ByteArrayOutputStream();

    private int run(BackupService svc, String stdin, String... args) {
        return BackupCli.run(BackupCli.parse(args), svc, ENV, new ByteArrayInputStream(stdin.getBytes(StandardCharsets.UTF_8)),
                new PrintStream(outBytes, true, StandardCharsets.UTF_8), new PrintStream(errBytes, true, StandardCharsets.UTF_8));
    }

    @Test
    void parsingRefusesAPassphraseOnTheCommandLineAndBadInput() {
        assertTrue(BackupCli.is(new String[]{"restore", "x"}));
        assertFalse(BackupCli.is(new String[]{"--jllm.store=sql"}));
        assertThrows(IllegalArgumentException.class, () -> BackupCli.parse(new String[]{"backup", "a.zip", "--passphrase", "secret-secret"}));
        assertThrows(IllegalArgumentException.class, () -> BackupCli.parse(new String[]{"backup", "a.zip", "--passphrase=secret-secret"}));
        assertThrows(IllegalArgumentException.class, () -> BackupCli.parse(new String[]{"backup"}));
        assertThrows(IllegalArgumentException.class, () -> BackupCli.parse(new String[]{"maintenance", "maybe"}));
        assertThrows(IllegalArgumentException.class, () -> BackupCli.parse(new String[]{"restore", "a.zip", "--mode", "x"}));
        var c = BackupCli.parse(new String[]{"restore", "a.zip", "--skip", "chats,files", "--jllm.store=sql", "--passphrase-stdin"});
        assertEquals(java.util.Set.of("chats", "files"), c.skip());
        assertEquals(java.util.List.of("--jllm.store=sql"), c.rest());
        assertTrue(c.passphraseStdin());
    }

    @Test
    void backupThenRestoreWithPassphraseFromEnvAndStdinAndExitCodes() throws Exception {
        Path archive = tmp.resolve("out/backup.enc");
        try (ConfigurableApplicationContext src = RealHttpApp.start(Files.createDirectories(tmp.resolve("src")), "chats")) {
            src.getBean(UserRepository.class).create("alice", "Alice A", "poweru", PasswordHasher.hash("alice-password-1"), null);
            BackupService svc = src.getBean(BackupService.class);
            assertEquals(2, run(svc, "", "backup", archive.toString(), "--encrypt-archive"), "needs a passphrase");
            assertEquals(2, run(svc, "", "backup", archive.toString(), "--encrypt-archive", "--passphrase-env", "UNSET_VAR_X"));
            assertEquals(0, run(svc, "", "backup", archive.toString(), "--encrypt-archive", "--passphrase-env", "BK_PASS"), errBytes.toString());
            assertTrue(Files.size(archive) > 0);
            assertEquals("JLA1", new String(Files.readAllBytes(archive), 0, 4, StandardCharsets.ISO_8859_1));
            assertFalse(Files.exists(archive.resolveSibling("backup.enc.part")));

            assertEquals(0, run(svc, "", "maintenance", "on", "--message", "tests"));
            assertEquals(MaintenanceState.Mode.ON, src.getBean(MaintenanceState.class).mode());
            assertEquals(0, run(svc, "", "maintenance", "off"));
            assertEquals(MaintenanceState.Mode.OFF, src.getBean(MaintenanceState.class).mode());
        }
        try (ConfigurableApplicationContext dst = RealHttpApp.start(Files.createDirectories(tmp.resolve("dst")), "chats")) {
            BackupService svc = dst.getBean(BackupService.class);
            UserRepository users = dst.getBean(UserRepository.class);
            assertEquals(1, run(svc, "wrong passphrase", "restore", archive.toString(), "--passphrase-stdin"), "wrong passphrase");
            assertTrue(users.find("alice").isEmpty());
            assertEquals(1, run(svc, "", "restore", tmp.resolve("missing.zip").toString(), "--passphrase-env", "BK_PASS"));
            assertEquals(0, run(svc, "", "restore", archive.toString(), "--passphrase-env", "BK_PASS", "--validate-only"), errBytes.toString());
            assertTrue(users.find("alice").isEmpty(), "validate only writes nothing");
            assertEquals(0, run(svc, "correct horse battery\n", "restore", archive.toString(), "--passphrase-stdin", "--leave-maintenance"), errBytes.toString());
            assertEquals("Alice A", users.find("alice").orElseThrow().name());
            assertEquals(MaintenanceState.Mode.OFF, dst.getBean(MaintenanceState.class).mode());
        }
    }
}
