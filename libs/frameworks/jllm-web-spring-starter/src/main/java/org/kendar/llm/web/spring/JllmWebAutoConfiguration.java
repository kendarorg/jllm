package org.kendar.llm.web.spring;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.kendar.llm.harness.AgentHarness;
import org.kendar.llm.harness.context.mnemonic.MnemonicStore;
import org.kendar.llm.harness.identity.ChatAccess;
import org.kendar.llm.harness.identity.HarnessIdentity;
import org.kendar.llm.harness.llm.ModelClient;
import org.kendar.llm.harness.plugin.ServiceRegistry;
import org.kendar.llm.harness.plugin.WebPluginHost;
import org.kendar.llm.harness.session.ChatSessionStore;
import org.kendar.llm.harness.session.SubAgentRunLog;
import org.kendar.llm.harness.settings.SettingsSink;
import org.kendar.llm.harness.settings.ConfigProvider;
import org.kendar.llm.harness.state.StateStore;
import org.kendar.llm.web.commons.ChatApi;
import org.kendar.llm.web.commons.ClientAddress;
import org.kendar.llm.web.commons.ChatsDirGuard;
import org.kendar.llm.web.commons.FilesApi;
import org.kendar.llm.web.commons.Gate;
import org.kendar.llm.web.commons.MaintenanceState;
import org.kendar.llm.web.commons.limits.RateLimits;
import org.kendar.llm.web.commons.HarnessFactory;
import org.kendar.llm.web.commons.JllmProperties;
import org.kendar.llm.web.commons.LiteLlmProperties;
import org.kendar.llm.web.commons.OAuthApi;
import org.kendar.llm.web.commons.WebAuthentication;
import org.kendar.llm.web.commons.admin.AdminApi;
import org.kendar.llm.web.commons.admin.ConfigAdminApi;
import org.kendar.llm.web.commons.auth.AuthApi;
import org.kendar.llm.web.commons.auth.OidcApi;
import org.kendar.llm.web.commons.auth.OidcProperties;
import org.kendar.llm.web.commons.auth.RoleMappingProperties;
import org.kendar.llm.web.commons.me.MeApi;
import org.kendar.llm.web.commons.plugins.PluginApi;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * The web API over the harness: the chat, file, OAuth and plugin endpoints, the {@code /api/**} gate. The application
 * supplies {@link WebAuthentication}, {@link ChatAccess} and {@link HarnessIdentity}; without them nobody signs in, no
 * chat is visible and no tool is allowed. When it supplies {@link AuthApi}, {@link OidcApi}, {@link MeApi} and
 * {@link AdminApi} beans, their endpoints are mounted too.
 */
@AutoConfiguration
public class JllmWebAutoConfiguration {

    // ── settings ──────────────────────────────────────────────────────────────

    /** {@code jllm.*}. */
    @Bean
    public JllmProperties jllmProperties(Environment env) {
        return Binder.get(env).bind("jllm", JllmProperties.class).orElseGet(JllmProperties::defaults);
    }

    /** {@code jllm.auth.*}. */
    @Bean
    public OidcProperties oidcProperties(Environment env) {
        return Binder.get(env).bind("jllm.auth", OidcProperties.class).orElseGet(() -> new OidcProperties(null, null));
    }

    /** {@code jllm.auth.oidc.role-mapping.*}: the initial values of the role mapping options. */
    /**
     * {@code jllm.litellm.*}. The master key is read as written (never placeholder-resolved by Spring): it must be an
     * {@code ${ENV_VAR}} reference, which {@link LiteLlmProperties#resolveMasterKey} resolves under the allowlist
     * {@code jllm.litellm.master-key-env-allow}, which a provider allowlist must not overlap.
     */
    @Bean
    public LiteLlmProperties liteLlmProperties(Environment env) {
        String url = JllmProperties.blankToNull(env.getProperty("jllm.litellm.url"));
        String key = JllmProperties.blankToNull(rawProperty(env, "jllm.litellm.master-key"));
        var limits = Binder.get(env).bind("jllm.litellm.default-limits", org.kendar.llm.harness.llm.LiteLlmLimits.class)
                .orElse(null);
        var allow = Binder.get(env).bind("jllm.litellm.master-key-env-allow",
                org.springframework.boot.context.properties.bind.Bindable.listOf(String.class)).orElse(null);
        Integer timeout = Binder.get(env).bind("jllm.litellm.timeout-seconds", Integer.class).orElse(null);
        return new LiteLlmProperties(url, key, allow, timeout, limits);
    }

    private static String rawProperty(Environment env, String name) {
        if (env instanceof org.springframework.core.env.ConfigurableEnvironment c) {
            for (var source : c.getPropertySources()) {
                Object v = source.getProperty(name);
                if (v != null) return v.toString();
            }
            return null;
        }
        return env.getProperty(name);
    }

    @Bean
    public RoleMappingProperties roleMappingProperties(Environment env) {
        return Binder.get(env).bind("jllm.auth.oidc.role-mapping", RoleMappingProperties.class)
                .orElse(RoleMappingProperties.NONE);
    }

    // ── cluster ───────────────────────────────────────────────────────────────

    /**
     * The cluster of this node: {@code jllm.cluster=memory} (default) keeps every coordination state in this process.
     * {@code redis} needs {@code jllm-cluster-redis-spring-starter} on the class path ({@code lib-ext/cluster}), whose
     * bean replaces this one; without it the start fails.
     */
    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean
    public org.kendar.llm.cluster.Cluster jllmCluster(Environment env) {
        String kind = env.getProperty("jllm.cluster", org.kendar.llm.cluster.Cluster.MEMORY).strip();
        if ("redis".equals(kind)) {
            throw new IllegalStateException("jllm.cluster=redis needs jllm-cluster-redis-spring-starter on the class path "
                    + "(the release ships it in lib-ext/cluster: add it to -Dloader.path)");
        }
        if (!org.kendar.llm.cluster.Cluster.MEMORY.equals(kind)) {
            throw new IllegalStateException("jllm.cluster must be memory or redis, not '" + kind + "'");
        }
        String node = env.getProperty("jllm.cluster.node-id");
        return org.kendar.llm.cluster.Cluster.memory(node == null || node.isBlank()
                ? org.kendar.llm.cluster.Cluster.defaultNodeId() : node.strip(), java.time.Clock.systemUTC());
    }

    /**
     * Settings changes reach the other nodes ({@link org.kendar.llm.web.commons.ClusterSettings}). A shared cluster
     * needs the SQL store: the file store is the disk of one node, so the start fails without it.
     */
    @Bean(destroyMethod = "close")
    public org.kendar.llm.web.commons.ClusterSettings clusterSettings(org.kendar.llm.cluster.Cluster cluster,
                                                                       ObjectProvider<SettingsSink> sink,
                                                                       ObjectProvider<javax.sql.DataSource> dataSource) {
        if (cluster.shared() && dataSource.getIfAvailable() == null) {
            throw new IllegalStateException("jllm.cluster=" + cluster.backend() + " needs jllm.store=sql with "
                    + "jllm-sql-spring-starter: the file store is the disk of one node and cannot be shared");
        }
        SettingsSink s = sink.getIfAvailable();
        return s == null ? org.kendar.llm.web.commons.ClusterSettings.none() : org.kendar.llm.web.commons.ClusterSettings.bind(s, cluster);
    }

    /**
     * The liveness lease of this node ({@code node:<id>}): renewed while the process lives, so the other nodes take
     * over its sandbox containers once it is gone. Refuses the start when a live node already uses the same id; while
     * it does not hold the lease the node takes no runs or containers (see {@link #clusterCheck}).
     */
    @Bean(initMethod = "start", destroyMethod = "close")
    public org.kendar.llm.cluster.NodeLiveness nodeLiveness(org.kendar.llm.cluster.Cluster cluster) {
        return new org.kendar.llm.cluster.NodeLiveness(cluster);
    }

    /**
     * Readiness covers the cluster backend when it is shared, and this node's liveness in it: a node that does not
     * hold its liveness lease (not taken yet, or held by another process with the same id) takes no work.
     */
    @Bean
    public org.kendar.llm.web.commons.HealthApi.Check clusterCheck(org.kendar.llm.cluster.Cluster cluster,
                                                                   org.kendar.llm.cluster.NodeLiveness liveness) {
        return new org.kendar.llm.web.commons.HealthApi.Check("cluster", () -> {
            if (!cluster.shared()) return "memory (single node)";
            try {
                cluster.ping();
            } catch (org.kendar.llm.cluster.ClusterUnavailableException e) {
                throw new org.kendar.llm.web.commons.HealthApi.CheckFailed(e.getMessage());
            }
            if (liveness.lost()) {
                throw new org.kendar.llm.web.commons.HealthApi.CheckFailed("another process holds the node id '"
                        + cluster.nodeId() + "' (" + liveness.holder() + "): give each node its own "
                        + "jllm.cluster.node-id");
            }
            if (!liveness.live()) {
                throw new org.kendar.llm.web.commons.HealthApi.CheckFailed("node " + cluster.nodeId()
                        + " does not hold its liveness lease");
            }
            return cluster.backend() + ", node " + cluster.nodeId() + ", fail-open " + cluster.failOpenCount();
        });
    }

    // ── harness ───────────────────────────────────────────────────────────────

    @Bean
    public ServiceRegistry serviceRegistry() {
        return new ServiceRegistry();
    }

    /**
     * Refuses to start when a file the server keeps for itself (webauth, flows seed folder) is inside the chats
     * directory, where the users' commands run. Created before the harness; the harness checks the configuration and
     * plugin folders.
     */
    @Bean
    public ChatsDirCheck chatsDirCheck(JllmProperties p, Environment env) {
        java.util.Map<String, java.nio.file.Path> server = new java.util.LinkedHashMap<>();
        String webauth = JllmProperties.blankToNull(env.getProperty("jllm.webauth-dir"));
        server.put("jllm.webauth-dir", java.nio.file.Path.of(webauth == null ? "webauth" : webauth));
        String flows = JllmProperties.blankToNull(env.getProperty("jllm.flows-seed-dir"));
        if (flows != null) server.put("jllm.flows-seed-dir", java.nio.file.Path.of(flows));
        ChatsDirGuard.check(p.chatsPath(), server);
        return new ChatsDirCheck(p.chatsPath());
    }

    /** Marker: the chats directory was checked. */
    public record ChatsDirCheck(java.nio.file.Path chatsDir) {
    }

    /**
     * The harness. The configuration comes from the application's {@link ConfigProvider} bean, which must be a
     * virtual one (SQL or server-only files): without it the start fails. A bean of the application for the stored
     * settings ({@link SettingsSink}: their sections join the layers last), the chat, sub-agent, mnemonic and state
     * stores replaces the file-based default. {@link org.kendar.llm.harness.plugin.HarnessPlugin} beans (the
     * tracing starters) are installed as plugins passed in code.
     */
    @Bean
    public AgentHarness agentHarness(JllmProperties p, ObjectProvider<ModelClient> modelClient,
                                     ObjectMapper mapper, HarnessIdentity identity, ChatsDirCheck chatsDirCheck,
                                     ObjectProvider<ConfigProvider> configProvider,
                                     ObjectProvider<SettingsSink> settingsSink,
                                     ObjectProvider<ChatSessionStore> sessionStore,
                                     ObjectProvider<SubAgentRunLog> subAgentRunLog,
                                     ObjectProvider<MnemonicStore> mnemonicStore,
                                     ObjectProvider<StateStore> stateStore,
                                     ObjectProvider<org.kendar.llm.harness.sandbox.BackupRecordStore> backupRecords,
                                     ObjectProvider<org.kendar.llm.snapshot.SnapshotLinks> snapshotLinks,
                                     ObjectProvider<org.kendar.llm.harness.plugin.HarnessPlugin> plugins,
                                     ObjectProvider<org.kendar.llm.harness.sandbox.SandboxLeaseStore> leases,
                                     org.kendar.llm.cluster.Cluster cluster,
                                     org.kendar.llm.cluster.NodeLiveness liveness,
                                     ServiceRegistry services) {
        leases.ifAvailable(l -> services.publish(org.kendar.llm.harness.sandbox.SandboxLeaseStore.class, l));
        // the sandbox names this node, reads the other nodes' liveness and elects its sweep leaders with it
        services.publish(org.kendar.llm.cluster.Cluster.class, cluster);
        return HarnessFactory.harness(p, modelClient.getIfAvailable(), mapper, identity,
                configProvider.getIfAvailable(),
                settingsSink.getIfAvailable(),
                sessionStore.getIfAvailable(), subAgentRunLog.getIfAvailable(),
                mnemonicStore.getIfAvailable(), stateStore.getIfAvailable(), backupRecords.getIfAvailable(),
                snapshotLinks.getIfAvailable(), plugins.orderedStream().toList(), services);
    }

    /** The workspace snapshot store in force (admin: Snapshots), built with the harness; closed with the context. */
    @Bean(destroyMethod = "close")
    public org.kendar.llm.web.commons.admin.SnapshotStoreSettings snapshotStoreSettings(AgentHarness harness,
                                                                                         ServiceRegistry services) {
        return services.lookup(org.kendar.llm.web.commons.admin.SnapshotStoreSettings.class)
                .orElseThrow(() -> new IllegalStateException("The harness published no snapshot store"));
    }

    /** Loads the web plugins; after the harness, whose plugins they may need. */
    @Bean(destroyMethod = "close")
    public WebPluginHost webPluginHost(AgentHarness harness, JllmProperties p) {
        return HarnessFactory.webPluginHost(harness, p);
    }

    /**
     * The sweep of the docker hosts, at start and every {@code jllm.sandbox.sweep-minutes} (default 5, 0: at start
     * only); each host by one leader node.
     */
    @Bean(destroyMethod = "close")
    SandboxSweep sandboxSweep(AgentHarness harness, HarnessIdentity identity,
                              ObjectProvider<org.kendar.llm.harness.identity.UserRepository> users, Environment env) {
        var repo = users.getIfAvailable();
        return new SandboxSweep(harness, identity, repo == null ? null : id -> repo.find(id).isPresent(),
                env.getProperty("jllm.sandbox.sweep-minutes", Integer.class, 5));
    }

    // ── defaults the application replaces ─────────────────────────────────────

    @Bean
    @ConditionalOnMissingBean
    public WebAuthentication webAuthentication() {
        return WebAuthentication.NONE;
    }

    @Bean
    @ConditionalOnMissingBean
    public ChatAccess chatAccess() {
        return ChatAccess.NONE;
    }

    @Bean
    @ConditionalOnMissingBean
    public HarnessIdentity harnessIdentity() {
        return HarnessIdentity.NONE;
    }

    // ── gate and handlers ─────────────────────────────────────────────────────

    /**
     * The maintenance mode, mirrored to the settings store (a restart in the middle of a restore comes back in
     * maintenance); {@code jllm.maintenance.poll-seconds} (default 0 = off): other nodes of a shared SQL store re-read it.
     */
    @Bean
    public MaintenanceState maintenanceState(ObjectProvider<SettingsSink> sink, Environment env) {
        MaintenanceState state = new MaintenanceState(sink.getIfAvailable());
        state.poll(env.getProperty("jllm.maintenance.poll-seconds", Integer.class, 0));
        return state;
    }

    /** The global "runs disabled" kill switch (admin API), mirrored to the settings store like the maintenance mode. */
    @Bean
    public org.kendar.llm.web.commons.RunsSwitch runsSwitch(ObjectProvider<SettingsSink> sink, Environment env) {
        var state = new org.kendar.llm.web.commons.RunsSwitch(sink.getIfAvailable());
        state.poll(env.getProperty("jllm.maintenance.poll-seconds", Integer.class, 0));
        return state;
    }

    /** The users an administrator disabled, mirrored to the settings store. */
    @Bean
    public org.kendar.llm.web.commons.DisabledUsers disabledUsers(ObjectProvider<SettingsSink> sink, Environment env) {
        var state = new org.kendar.llm.web.commons.DisabledUsers(sink.getIfAvailable());
        state.poll(env.getProperty("jllm.maintenance.poll-seconds", Integer.class, 0));
        return state;
    }

    /** When each user was last seen (memory). */
    @Bean
    public org.kendar.llm.web.commons.UserActivity userActivity() {
        return new org.kendar.llm.web.commons.UserActivity();
    }

    @Bean
    public Gate gate(WebAuthentication authentication, ChatAccess access, AgentHarness harness,
                     ObjectProvider<RateLimits> limits, MaintenanceState maintenance,
                     org.kendar.llm.web.commons.UserActivity activity,
                     ObjectProvider<org.kendar.llm.web.commons.legal.LegalApi> legal) {
        return new Gate(authentication, access, harness.sessions(), limits.getIfAvailable(() -> RateLimits.NONE),
                maintenance).activity(activity).legal(legal.getIfAvailable());
    }

    @Bean
    WebConfig jllmWebConfig(Gate gate, WebAuthentication authentication, ObjectMapper mapper, JllmProperties p,
                          Environment env, ObjectProvider<RateLimits> limits, ClientAddress addresses) {
        return new WebConfig(gate, authentication, mapper, p.web() != null && p.web().enforceOnLoopback(),
                ApiInterceptor.isLoopbackAddress(env.getProperty("server.address")),
                p.web() == null ? null : p.web().publicUrl(), limits.getIfAvailable(() -> RateLimits.NONE), addresses);
    }

    /** Who the throttle counts a caller as: the peer, or behind {@code jllm.web.trusted-proxies} the forwarded client. */
    @Bean
    ClientAddress jllmClientAddress(JllmProperties p) {
        return new ClientAddress(p.trustedProxies(), p.web() == null ? null : p.web().publicUrl());
    }

    @Bean
    SecurityHeadersFilter jllmSecurityHeadersFilter(JllmProperties p) {
        return new SecurityHeadersFilter(p.web() == null ? null : p.web().contentSecurityPolicy());
    }

    @Bean
    ApiExceptionAdvice apiExceptionAdvice() {
        return new ApiExceptionAdvice();
    }

    @Bean
    public ChatApi chatApi(AgentHarness harness, ObjectMapper mapper, ChatAccess access,
                           ObjectProvider<RateLimits> limits, org.kendar.llm.web.commons.RunsSwitch runsSwitch) {
        // flows and tasks (plugins) read the same switch from the shared services
        harness.services().publish(org.kendar.llm.harness.workflows.RunStartGate.class, runsSwitch);
        return new ChatApi(harness, mapper, access, limits.getIfAvailable(() -> RateLimits.NONE))
                .runsSwitch(runsSwitch);
    }

    @Bean
    public FilesApi filesApi(AgentHarness harness, ObjectProvider<RateLimits> limits) {
        return new FilesApi(harness, limits.getIfAvailable(() -> RateLimits.NONE));
    }

    /**
     * Refuses to start when a per-user source cannot work (see {@link OAuthApi#check}). After the web plugins, whose
     * connections are sources too.
     */
    @Bean(initMethod = "check")
    @org.springframework.context.annotation.DependsOn("webPluginHost")
    public OAuthApi oAuthApi(AgentHarness harness, JllmProperties p,
                             org.springframework.beans.factory.ObjectProvider<org.kendar.llm.web.commons.users.Permissions> permissions,
                             org.springframework.beans.factory.ObjectProvider<org.kendar.llm.harness.identity.UserRepository> users,
                             org.springframework.beans.factory.ObjectProvider<org.kendar.llm.web.commons.admin.LiteLlmKeys> liteLlm,
                             org.kendar.llm.cluster.Cluster cluster) {
        var perms = permissions.getIfAvailable();
        var repo = users.getIfAvailable();
        // without roles every signed-in user may enter their own key
        java.util.function.Predicate<String> may = perms == null || repo == null ? id -> true
                : id -> repo.find(id).flatMap(u -> perms.role(u.role())).map(r -> r.mayOwnProviderKeys()).orElse(true);
        return new OAuthApi(harness, p, may,
                liteLlm.getIfAvailable(org.kendar.llm.web.commons.admin.LiteLlmKeys::disabled), cluster)
                .principals(repo == null ? org.kendar.llm.harness.auth.HarnessPrincipal::of
                        : id -> repo.find(id).map(org.kendar.llm.harness.identity.User::principal)
                        .orElseGet(() -> org.kendar.llm.harness.auth.HarnessPrincipal.of(id)));
    }

    @Bean
    public PluginApi pluginApi(WebPluginHost host) {
        return new PluginApi(host);
    }

    /** The pages of the plugins; the files are looked up at each request, once every plugin is loaded. */
    @Bean
    public org.kendar.llm.web.commons.plugins.PluginPages pluginPages(AgentHarness harness, JllmProperties p) {
        return new org.kendar.llm.web.commons.plugins.PluginPages(
                org.kendar.llm.harness.plugin.PluginCatalog.of(harness.services()),
                org.kendar.llm.web.commons.LoginRequirements.publicUrl(p));
    }

    @Bean
    public PluginPageController pluginPageController(org.kendar.llm.web.commons.plugins.PluginPages pages) {
        return new PluginPageController(pages);
    }

    @Bean
    public ChatController chatController(ChatApi chat, WebAuthentication authentication) {
        return new ChatController(chat, authentication);
    }

    @Bean
    public FilesController filesController(FilesApi files) {
        return new FilesController(files);
    }

    @Bean
    public OAuthController oAuthController(OAuthApi oauth, WebAuthentication authentication) {
        return new OAuthController(oauth, authentication);
    }

    @Bean
    public PluginController pluginController(PluginApi plugins) {
        return new PluginController(plugins);
    }

    // ── sign-in, own settings and administration: when the application supplies them ──

    @Configuration(proxyBeanMethods = false)
    static class Identity {

        @Bean
        @ConditionalOnBean(AuthApi.class)
        AuthController authController(AuthApi api, ClientAddress addresses) {
            return new AuthController(api, addresses);
        }

        @Bean
        @ConditionalOnBean(OidcApi.class)
        OidcController oidcController(OidcApi api, ClientAddress addresses) {
            return new OidcController(api, addresses);
        }

        @Bean
        @ConditionalOnBean(MeApi.class)
        MeController meController(MeApi api) {
            return new MeController(api);
        }

        @Bean
        @ConditionalOnBean(RateLimits.class)
        LimitsController limitsController(RateLimits limits) {
            return new LimitsController(limits);
        }

        @Bean
        @ConditionalOnBean(AdminApi.class)
        AdminController adminController(AdminApi api) {
            return new AdminController(api);
        }

        @Bean
        @ConditionalOnBean(org.kendar.llm.web.commons.admin.AbuseControlApi.class)
        AbuseControlController abuseControlController(org.kendar.llm.web.commons.admin.AbuseControlApi api) {
            return new AbuseControlController(api);
        }

        @Bean
        @ConditionalOnBean(org.kendar.llm.web.commons.HealthApi.class)
        HealthController healthController(org.kendar.llm.web.commons.HealthApi api) {
            return new HealthController(api);
        }

        @Bean
        @ConditionalOnBean(org.kendar.llm.web.commons.admin.AuditApi.class)
        AuditController auditController(org.kendar.llm.web.commons.admin.AuditApi api) {
            return new AuditController(api);
        }

        @Bean
        @ConditionalOnBean(org.kendar.llm.web.commons.admin.UsageApi.class)
        UsageController usageController(org.kendar.llm.web.commons.admin.UsageApi api,
                                        org.kendar.llm.web.commons.admin.AdminWarnings warnings) {
            return new UsageController(api, warnings);
        }

        @Bean
        @ConditionalOnBean(org.kendar.llm.web.commons.legal.LegalApi.class)
        LegalController legalController(org.kendar.llm.web.commons.legal.LegalApi api) {
            return new LegalController(api);
        }

        @Bean
        @ConditionalOnBean(org.kendar.llm.web.commons.admin.FeedbackApi.class)
        FeedbackController feedbackController(org.kendar.llm.web.commons.admin.FeedbackApi api) {
            return new FeedbackController(api);
        }

        @Bean
        @ConditionalOnBean(org.kendar.llm.web.commons.admin.DemoContent.class)
        DemoController demoController(org.kendar.llm.web.commons.admin.DemoContent demo, AgentHarness harness) {
            return new DemoController(demo, harness);
        }

        @Bean
        @ConditionalOnBean(org.kendar.llm.web.commons.admin.SpendApi.class)
        SpendController spendController(org.kendar.llm.web.commons.admin.SpendApi api) {
            return new SpendController(api);
        }

        @Bean
        @ConditionalOnBean(ConfigAdminApi.class)
        ConfigAdminController configAdminController(ConfigAdminApi api) {
            return new ConfigAdminController(api);
        }

        @Bean
        @ConditionalOnBean(org.kendar.llm.web.commons.admin.ProviderAdminApi.class)
        ProviderAdminController providerAdminController(org.kendar.llm.web.commons.admin.ProviderAdminApi api) {
            return new ProviderAdminController(api);
        }

        @Bean
        @ConditionalOnBean(org.kendar.llm.web.commons.plugins.PluginSettingsApi.class)
        PluginSettingsController pluginSettingsController(org.kendar.llm.web.commons.plugins.PluginSettingsApi api) {
            return new PluginSettingsController(api);
        }

        @Bean
        @ConditionalOnBean(org.kendar.llm.web.commons.admin.LiteLlmKeys.class)
        LiteLlmAdminController liteLlmAdminController(org.kendar.llm.web.commons.admin.LiteLlmKeys keys) {
            return new LiteLlmAdminController(keys);
        }

        @Bean
        SnapshotAdminController snapshotAdminController(org.kendar.llm.web.commons.admin.SnapshotStoreSettings store,
                                                        AgentHarness harness) {
            return new SnapshotAdminController(new org.kendar.llm.web.commons.admin.SnapshotAdminApi(store, harness));
        }
    }
}
