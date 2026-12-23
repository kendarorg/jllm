package org.kendar.llm.web;

import org.kendar.llm.audit.AuditPlugin;
import org.kendar.llm.audit.FileAuditStore;
import org.kendar.llm.audit.siem.ForwardingAuditStore;
import org.kendar.llm.audit.siem.SiemSinks;
import org.kendar.llm.harness.AgentHarness;
import org.kendar.llm.harness.audit.AuditStore;
import org.kendar.llm.harness.session.ChatSessionData;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.env.Environment;
import org.springframework.core.io.ResourceLoader;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.util.ClassUtils;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The audit trail: an {@link AuditStore} and the {@link AuditPlugin} that writes to it (a {@code HarnessPlugin} bean,
 * installed by the web starter). {@code jllm.audit.store} is {@code none}, {@code file} or {@code sql}, by default the
 * kind of {@code jllm.store}. The SQL store is a bean of the SQL starter; the file store ({@code jllm.audit.dir},
 * default {@code <jllm.webauth-dir>/audit}) is made here. Settings of the plugin: {@code jllm.audit.retentionDays}
 * (365, 0 = forever), {@code jllm.audit.toolArgs} (false), {@code jllm.audit.onFull} ({@code block} or
 * {@code drop}), {@code jllm.audit.onWriteFailure} ({@code log} or {@code fail}), {@code jllm.audit.anchorInterval}
 * (15m, 0 = off), {@code jllm.audit.queue} (10000), {@code jllm.audit.node} (default the host name). {@code jllm.audit.siem.*} forwards the trail to a SIEM (see
 * {@link SiemSinks}); the type is {@code none} by default.
 */
@AutoConfiguration(afterName = {"org.kendar.llm.web.sql.spring.JllmSqlAutoConfiguration",
        "org.kendar.llm.web.FileStoresAutoConfiguration"})
public class AuditAutoConfiguration {

    /** The audit store kind in effect. */
    public enum Kind {NONE, FILE, SQL}

    /** {@code jllm.audit.store} resolved against {@code jllm.store}; an invalid value fails the start. */
    static Kind kind(Environment env, ClassLoader loader) {
        String store = trimmed(env.getProperty("jllm.store"));
        if (store == null) store = ClassUtils.isPresent(FileStoresAutoConfiguration.SQL_STARTER, loader) ? "sql" : "file";
        String audit = trimmed(env.getProperty("jllm.audit.store"));
        if (audit == null) audit = store;
        if (!Set.of("none", "file", "sql").contains(audit)) {
            throw new IllegalStateException("jllm.audit.store: '" + audit + "' is not valid, use 'none', 'file' or 'sql'");
        }
        if (audit.equals("sql") && !store.equals("sql")) {
            throw new IllegalStateException("jllm.audit.store=sql needs the SQL store (jllm.store=sql)");
        }
        return Kind.valueOf(audit.toUpperCase(Locale.ROOT));
    }

    private static String trimmed(String v) {
        return v == null || v.isBlank() ? null : v.strip();
    }

    /** Checks {@code jllm.audit.store}: always created, so a wrong value fails the start. */
    @Bean
    public static AuditSetting auditSetting(Environment env, ResourceLoader resources) {
        return new AuditSetting(kind(env, resources.getClassLoader()));
    }

    /** The audit store kind in effect. */
    public record AuditSetting(Kind kind) {
    }

    static final class FileKind implements Condition {
        @Override
        public boolean matches(ConditionContext c, AnnotatedTypeMetadata m) {
            return kind(c.getEnvironment(), c.getClassLoader()) == Kind.FILE;
        }
    }

    static final class AnyKind implements Condition {
        @Override
        public boolean matches(ConditionContext c, AnnotatedTypeMetadata m) {
            return kind(c.getEnvironment(), c.getClassLoader()) != Kind.NONE;
        }
    }

    /** JSON lines, one file per day, in {@code jllm.audit.dir} (default {@code <jllm.webauth-dir>/audit}). */
    @Bean(destroyMethod = "close")
    @Conditional(FileKind.class)
    public AuditStore fileAuditStore(Environment env) {
        String dir = trimmed(env.getProperty("jllm.audit.dir"));
        Path path = dir != null ? Path.of(dir)
                : Path.of(env.getProperty("jllm.webauth-dir", "webauth")).resolve("audit");
        return new FileAuditStore(path.toAbsolutePath().normalize());
    }

    /**
     * The store the plugin writes to: the audit store, wrapped in a SIEM forwarder when {@code jllm.audit.siem.type}
     * is not {@code none} (the default). Forwarding ships from the SQL audit table: with another store the start fails.
     * Closed after the plugin and before the store, so what is pending is shipped while the SIEM accepts it.
     */
    @Bean(destroyMethod = "close")
    @Conditional(AnyKind.class)
    public SiemHandle siemHandle(AuditStore store, Environment env) {
        Map<String, String> s = new HashMap<>();
        for (String k : SiemSinks.KEYS) {
            String v = env.getProperty(SiemSinks.PREFIX + k);
            if (v != null) s.put(SiemSinks.PREFIX + k, v);
        }
        try {
            return new SiemHandle(SiemSinks.wrap(store, s));
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException(e.getMessage());
        }
    }

    /** The store in effect for the audit plugin. */
    public record SiemHandle(AuditStore store) implements AutoCloseable {
        @Override
        public void close() {
            if (store instanceof ForwardingAuditStore f) f.stop();
        }
    }

    /**
     * The writer; closed before the store (it depends on it), so what is queued is written first. The actor of a chat
     * event is the user the chat belongs to.
     */
    @Bean(destroyMethod = "close")
    @Conditional(AnyKind.class)
    public AuditPlugin auditPlugin(SiemHandle siem, Environment env, ObjectProvider<AgentHarness> harness) {
        String onFull = env.getProperty("jllm.audit.onFull", "block").strip().toUpperCase(Locale.ROOT);
        AuditPlugin.OnFull mode;
        try {
            mode = AuditPlugin.OnFull.valueOf(onFull);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("jllm.audit.onFull: '" + onFull.toLowerCase(Locale.ROOT)
                    + "' is not valid, use 'block' or 'drop'");
        }
        String onWriteFailure = env.getProperty("jllm.audit.onWriteFailure", "log").strip().toUpperCase(Locale.ROOT);
        AuditPlugin.OnWriteFailure failure;
        try {
            failure = AuditPlugin.OnWriteFailure.valueOf(onWriteFailure);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("jllm.audit.onWriteFailure: '" + onWriteFailure.toLowerCase(Locale.ROOT)
                    + "' is not valid, use 'log' or 'fail'");
        }
        int retention = env.getProperty("jllm.audit.retentionDays", Integer.class, 365);
        if (retention < 0) throw new IllegalStateException("jllm.audit.retentionDays must be 0 (forever) or more");
        return new AuditPlugin(siem.store(), new AuditPlugin.Options(env.getProperty("jllm.audit.queue", Integer.class, 10_000),
                mode, failure, env.getProperty("jllm.audit.toolArgs", Boolean.class, false), retention,
                anchorInterval(env), node(env),
                chatId -> harness.getObject().sessions().find(chatId).map(ChatSessionData::principal).orElse(null),
                Clock.systemUTC()));
    }

    /** {@code jllm.audit.anchorInterval}: {@code 15m} by default, {@code 0} = off; {@code 30s}, {@code 1h}, ISO-8601. */
    static Duration anchorInterval(Environment env) {
        String v = trimmed(env.getProperty("jllm.audit.anchorInterval"));
        if (v == null) return Duration.ofMinutes(15);
        Duration d;
        try {
            d = DurationStyle.detectAndParse(v);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("jllm.audit.anchorInterval: '" + v + "' is not a duration (15m, 1h, 0)");
        }
        if (d.isNegative()) throw new IllegalStateException("jllm.audit.anchorInterval must be 0 (off) or more");
        return d;
    }

    private static String node(Environment env) {
        String n = trimmed(env.getProperty("jllm.audit.node"));
        if (n == null) n = trimmed(System.getenv("HOSTNAME"));
        if (n == null) n = trimmed(System.getenv("COMPUTERNAME"));
        return n;
    }
}
