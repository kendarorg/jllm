package org.kendar.llm.web.backup;

import org.kendar.llm.harness.AgentHarness;
import org.kendar.llm.harness.identity.LoginSessionRepository;
import org.kendar.llm.harness.identity.SkillRepository;
import org.kendar.llm.harness.identity.UserRepository;
import org.kendar.llm.harness.settings.ConfigProvider;
import org.kendar.llm.harness.settings.SettingsSink;
import org.kendar.llm.harness.settings.VirtualConfigProvider;
import org.kendar.llm.web.commons.HealthApi;
import org.kendar.llm.web.commons.HealthChecks;
import org.kendar.llm.web.commons.MaintenanceState;
import org.kendar.llm.web.commons.users.Permissions;
import org.kendar.llm.web.commons.users.SandboxBackend;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

import java.nio.file.Path;

/**
 * Backup, restore and maintenance mode. Settings: {@code jllm.backup.dir} (default {@code <jllm.webauth-dir>/backups}),
 * {@code jllm.backup.keep} (backups kept, default 7, 0 = all), {@code jllm.backup.schedule} (cron, off when empty),
 * {@code jllm.backup.include-chats}, {@code include-files}, {@code include-secrets} and {@code encrypt-archive} (whole archive) with
 * {@code jllm.backup.passphrase-env} (the environment variable holding the passphrase) for the scheduled backups,
 * {@code jllm.backup.max-upload-bytes} (default 4 GiB), {@code jllm.maintenance.drain-seconds} (default 60).
 */
@AutoConfiguration(afterName = {"org.kendar.llm.web.FileStoresAutoConfiguration",
        "org.kendar.llm.web.sql.spring.JllmSqlAutoConfiguration", "org.kendar.llm.web.spring.JllmWebAutoConfiguration"})
@ConditionalOnBean({AgentHarness.class, MaintenanceState.class})
public class JllmBackupAutoConfiguration {

    @Bean
    public Stores backupStores(AgentHarness harness, ConfigProvider config, SettingsSink sink, Permissions permissions,
                               UserRepository users, SkillRepository skills, LoginSessionRepository sessions) {
        if (!(config instanceof VirtualConfigProvider virtual)) {
            throw new IllegalStateException("Backup needs the virtual configuration of the web host");
        }
        return new Stores(harness, virtual, sink, permissions, users, skills, sessions, harness.auth().tokenStore(),
                SandboxBackend.of(harness), Stores.kindOf(sink));
    }

    @Bean(destroyMethod = "close")
    public BackupService backupService(Stores stores, MaintenanceState maintenance, Environment env,
                                       org.springframework.beans.factory.ObjectProvider<org.kendar.llm.web.commons.admin.LiteLlmKeys> liteLlm,
                                       org.kendar.llm.cluster.Cluster cluster,
                                       @Value("${jllm.webauth-dir:webauth}") String webauthDir) {
        String dir = env.getProperty("jllm.backup.dir");
        Path path = dir == null || dir.isBlank() ? Path.of(webauthDir).resolve("backups") : Path.of(dir);
        return new BackupService(stores, maintenance, path, env.getProperty("jllm.backup.keep", Integer.class, 7),
                env.getProperty("jllm.maintenance.drain-seconds", Integer.class, 60),
                BackupService.class.getPackage().getImplementationVersion(), liteLlm.getIfAvailable(org.kendar.llm.web.commons.admin.LiteLlmKeys::disabled), cluster);
    }

    /** Not ready while the maintenance mode is entering or on (the load balancer takes the node out). */
    @Bean
    public HealthApi.Check maintenanceCheck(MaintenanceState state) {
        return HealthChecks.maintenance(state);
    }

    @Bean(destroyMethod = "close")
    public BackupScheduler backupScheduler(BackupService service, Environment env, org.kendar.llm.cluster.Cluster cluster) {
        String cron = env.getProperty("jllm.backup.schedule");
        if (cron == null || cron.isBlank()) return null;
        boolean secrets = env.getProperty("jllm.backup.include-secrets", Boolean.class, false);
        boolean encrypt = env.getProperty("jllm.backup.encrypt-archive", Boolean.class, false);
        char[] pass = null;
        if (secrets || encrypt) {
            String name = env.getProperty("jllm.backup.passphrase-env");
            String v = name == null ? null : System.getenv(name);
            if (v == null || v.length() < 8) {
                throw new IllegalStateException("jllm.backup.include-secrets and jllm.backup.encrypt-archive need jllm.backup.passphrase-env naming an environment "
                        + "variable with a passphrase of at least 8 characters");
            }
            pass = v.toCharArray();
        }
        BackupScheduler s = new BackupScheduler(service, cron.strip(), new BackupRequest(secrets, pass, encrypt,
                env.getProperty("jllm.backup.include-chats", Boolean.class, false),
                env.getProperty("jllm.backup.include-files", Boolean.class, false), null), cluster);
        s.start();
        return s;
    }

    @Bean
    public BackupController backupController(BackupService service, Environment env) {
        return new BackupController(service, env.getProperty("jllm.backup.max-upload-bytes", Long.class, 4L * 1024 * 1024 * 1024));
    }
}
