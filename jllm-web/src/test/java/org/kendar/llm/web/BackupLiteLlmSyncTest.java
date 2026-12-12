package org.kendar.llm.web;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kendar.llm.harness.AgentHarness;
import org.kendar.llm.harness.identity.UserRepository;
import org.kendar.llm.harness.llm.LiteLlmLimits;
import org.kendar.llm.harness.settings.ConfigProvider;
import org.kendar.llm.harness.settings.VirtualConfigProvider;
import org.kendar.llm.web.backup.BackupRequest;
import org.kendar.llm.web.backup.BackupService;
import org.kendar.llm.web.backup.RestoreRequest;
import org.kendar.llm.web.backup.Stores;
import org.kendar.llm.web.commons.MaintenanceState;
import org.kendar.llm.web.commons.admin.LiteLlmKeys;
import org.kendar.llm.web.commons.auth.PasswordHasher;
import org.kendar.llm.web.commons.users.Permissions;
import org.springframework.context.ConfigurableApplicationContext;

import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** After a restore the per-user LiteLLM keys are synced, best effort (fake provisioner, no proxy). */
class BackupLiteLlmSyncTest {

    @TempDir
    Path tmp;

    private static BackupService.Task restore(BackupService svc, Path archive) throws Exception {
        var task = svc.startRestore(archive, new RestoreRequest("replace", true, null, Set.of()), "test");
        long end = System.nanoTime() + 90_000_000_000L;
        while ("RUNNING".equals(task.state()) && System.nanoTime() < end) Thread.sleep(100);
        return task;
    }

    @Test
    void aRestoreSyncsTheKeysAndReportsFailuresWithoutFailing() throws Exception {
        Path archive = tmp.resolve("a.zip");
        try (ConfigurableApplicationContext src = RealHttpApp.start(Files.createDirectories(tmp.resolve("src")), "chats")) {
            src.getBean(UserRepository.class).create("alice", "Alice A", "poweru", PasswordHasher.hash("alice-password-1"), null);
            var config = (VirtualConfigProvider) src.getBean(ConfigProvider.class);
            var doc = (ObjectNode) config.settingsDocument().deepCopy();
            doc.putArray("providers").addObject().put("name", "litellm").put("type", "litellm").put("baseUrl", "http://127.0.0.1:9/v1")
                    .put("model", "m").put("userAuth", "token").put("provisioned", true);
            config.putSettings(doc);
            try (OutputStream o = Files.newOutputStream(archive)) {
                src.getBean(BackupService.class).backup(o, BackupRequest.configOnly(), "test");
            }
        }
        try (ConfigurableApplicationContext dst = RealHttpApp.start(Files.createDirectories(tmp.resolve("dst")), "chats")) {
            AgentHarness harness = dst.getBean(AgentHarness.class);
            var prov = new LiteLlmWebTest.FakeProvisioner();
            var keys = new LiteLlmKeys(harness, dst.getBean(UserRepository.class), dst.getBean(Permissions.class), prov,
                    u -> Optional.empty(), LiteLlmLimits.NONE, Clock.systemUTC(), Runnable::run, org.kendar.llm.cluster.Cluster.memory());
            var svc = new BackupService(dst.getBean(Stores.class), dst.getBean(MaintenanceState.class), tmp.resolve("bk"), 7, 0, null, keys, org.kendar.llm.cluster.Cluster.memory());

            var done = restore(svc, archive);
            assertEquals("DONE", done.state(), done.message());
            @SuppressWarnings("unchecked") Map<String, Object> sync = (Map<String, Object>) done.json().get("litellm");
            assertNotNull(sync, done.json().toString());
            assertTrue(prov.calls.contains("create alice poweru"), prov.calls.toString());
            assertEquals(List.of(), sync.get("failed"));
            assertNotNull(harness.auth().tokenStore().get("alice", "provider:litellm").orElse(null));

            // the proxy is down and the key is gone: the restore is still DONE, the failure is in the result
            harness.auth().tokenStore().remove("alice", "provider:litellm");
            prov.failCreate = true;
            var failed = restore(svc, archive);
            assertEquals("DONE", failed.state(), failed.message());
            @SuppressWarnings("unchecked") Map<String, Object> bad = (Map<String, Object>) failed.json().get("litellm");
            assertFalse(((List<?>) bad.get("failed")).isEmpty(), bad.toString());
            assertNotNull(dst.getBean(UserRepository.class).find("alice").orElse(null));
        }
    }

    @Test
    void withoutLiteLlmTheResultHasNoSyncEntry() throws Exception {
        Path archive = tmp.resolve("b.zip");
        try (ConfigurableApplicationContext src = RealHttpApp.start(Files.createDirectories(tmp.resolve("src")), "chats")) {
            try (OutputStream o = Files.newOutputStream(archive)) {
                src.getBean(BackupService.class).backup(o, BackupRequest.configOnly(), "test");
            }
        }
        try (ConfigurableApplicationContext dst = RealHttpApp.start(Files.createDirectories(tmp.resolve("dst")), "chats")) {
            var svc = new BackupService(dst.getBean(Stores.class), dst.getBean(MaintenanceState.class), tmp.resolve("bk"), 7, 0, null,
                    LiteLlmKeys.disabled(), org.kendar.llm.cluster.Cluster.memory());
            var done = restore(svc, archive);
            assertEquals("DONE", done.state(), done.message());
            assertFalse(done.json().containsKey("litellm"));
        }
    }
}
