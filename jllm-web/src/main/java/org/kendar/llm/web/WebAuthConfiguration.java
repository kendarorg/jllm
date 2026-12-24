package org.kendar.llm.web;

import org.kendar.llm.harness.AgentHarness;
import org.kendar.llm.harness.auth.CredentialResolver;
import org.kendar.llm.harness.auth.HarnessPrincipal;
import org.kendar.llm.harness.auth.TokenStore;
import org.kendar.llm.harness.auth.UserPolicyResolver;
import org.kendar.llm.web.commons.admin.ToolCatalogView;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.kendar.llm.web.commons.auth.CookieAuthentication;
import org.kendar.llm.web.commons.auth.OidcClient;
import org.kendar.llm.web.commons.admin.AdminApi;
import org.kendar.llm.web.commons.auth.AuthApi;
import org.kendar.llm.web.commons.auth.OidcApi;
import org.kendar.llm.web.commons.me.MeApi;
import org.kendar.llm.web.commons.auth.OidcProperties;
import org.kendar.llm.web.commons.auth.RoleMappingProperties;
import org.kendar.llm.web.commons.auth.RoleMappingSettings;
import org.kendar.llm.harness.settings.ConfigProvider;
import org.kendar.llm.harness.settings.SettingsSink;
import org.kendar.llm.harness.settings.VirtualConfigProvider;
import org.kendar.llm.web.commons.admin.ConfigAdminApi;
import org.kendar.llm.web.commons.JllmProperties;
import org.kendar.llm.web.commons.auth.LoginThrottle;
import org.kendar.llm.harness.identity.LoginSessionRepository;
import org.kendar.llm.harness.identity.HarnessIdentity;
import org.kendar.llm.harness.identity.RoleRepository;
import org.kendar.llm.harness.identity.SkillRepository;
import org.kendar.llm.harness.identity.UserRepository;
import org.kendar.llm.harness.identity.User;
import org.kendar.llm.web.commons.users.Permissions;
import org.kendar.llm.web.commons.users.UserCredentialResolver;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.nio.file.Path;
import java.util.function.Function;

/**
 * Sign-in, users, roles and skills of the web application, over whichever {@link UserRepository},
 * {@link RoleRepository}, {@link SkillRepository} and {@link LoginSessionRepository} beans exist: SQL ones from the
 * SQL starter, else the file ones of {@link FileStoresAutoConfiguration}. Supplies the authentication and
 * authorization the common web API needs.
 */
@Configuration
public class WebAuthConfiguration {

    private static Path root(String webauthDir) {
        return Path.of(webauthDir).toAbsolutePath().normalize();
    }

    @Bean
    public Permissions permissions(RoleRepository roles, ObjectProvider<ConfigProvider> config) {
        ConfigProvider c = config.getIfAvailable();
        return new Permissions(roles).instructions(c == null ? null : c.instructions());
    }

    /** The administration of the virtual configuration (settings, instructions, agents); only with such a provider. */
    @Bean
    public ConfigAdminApi configAdminApi(ObjectProvider<ConfigProvider> config, SettingsSink sink,
            @Value("${jllm.admin.provider-env-allow:*_API_KEY,*_API_TOKEN,JLLM_PROVIDER_*}") String envAllow) {
        ConfigProvider c = config.getIfAvailable();
        if (!(c instanceof VirtualConfigProvider v)) {
            throw new IllegalStateException("The web host needs a virtual configuration provider (SQL or server-only files)");
        }
        // every writer of the settings document (the admin API, the import) is held to the same allowlist
        v.envAllow(java.util.Arrays.stream(envAllow.split(",")).map(String::trim).filter(x -> !x.isEmpty()).toList());
        return new ConfigAdminApi(v, sink);
    }

    /** The administration of the LLM providers and their per-user credentials. */
    @Bean
    public org.kendar.llm.web.commons.admin.ProviderAdminApi providerAdminApi(ConfigAdminApi unused,
            ObjectProvider<ConfigProvider> config, SettingsSink sink, org.kendar.llm.harness.AgentHarness harness,
            UserRepository users, org.kendar.llm.cluster.Cluster cluster) {
        return new org.kendar.llm.web.commons.admin.ProviderAdminApi((VirtualConfigProvider) config.getObject(), sink,
                harness, users, cluster);
    }

    /** The settings of the plugins: global, per role and per user. After the bean that sets the variables a secret may name. */
    @Bean
    public org.kendar.llm.web.commons.plugins.PluginSettingsApi pluginSettingsApi(ConfigAdminApi unused,
            ObjectProvider<ConfigProvider> config, SettingsSink sink, AgentHarness harness, Permissions permissions,
            org.kendar.llm.cluster.Cluster cluster, JllmProperties jllm) {
        return new org.kendar.llm.web.commons.plugins.PluginSettingsApi((VirtualConfigProvider) config.getObject(), sink,
                harness, permissions, cluster, org.kendar.llm.web.commons.LoginRequirements.of(harness, jllm));
    }

    /** Random passwords instead of the default ones when {@code jllm.web.use-real-password=true}. */
    @Bean
    public RealPasswordInitializer realPasswordInitializer(UserRepository users, JllmProperties jllm) {
        return new RealPasswordInitializer(users, jllm);
    }

    /** Sign-in locks: on this node, or over the cluster when it is shared (then a lock holds on every node). */
    @Bean
    public LoginThrottle loginThrottle(org.kendar.llm.cluster.Cluster cluster) {
        return cluster.shared() ? new org.kendar.llm.web.commons.auth.SharedLoginThrottle(cluster) : new org.kendar.llm.web.commons.auth.LocalLoginThrottle();
    }

    /**
     * The OpenID Connect client. With {@code jllm.auth.mode} {@code oidc} or {@code both} the settings are checked and
     * the provider's discovery document is read at startup; a mistake stops the server naming the key.
     */
    @Bean
    public OidcClient oidcClient(OidcProperties auth, JllmProperties jllm, Permissions permissions, ObjectMapper mapper) {
        String publicUrl = jllm.web() == null ? null : jllm.web().publicUrl();
        auth.validate(publicUrl, System::getenv, role -> permissions.role(role).isPresent());
        OidcClient client = new OidcClient(auth, publicUrl, System::getenv, mapper);
        if (auth.oidcEnabled()) {
            try {
                client.discover();
            } catch (java.io.IOException e) {
                throw new IllegalStateException("jllm.auth.oidc.issuer: discovery failed: " + e.getMessage(), e);
            }
        }
        return client;
    }

    /**
     * The role mapping options: the {@code jllm.auth.oidc.role-mapping.*} properties, overridden by what an
     * administrator stores in the settings sink. Invalid properties stop the server naming the key.
     */
    @Bean
    public RoleMappingSettings roleMappingSettings(RoleMappingProperties properties, OidcProperties auth,
                                                   ObjectProvider<SettingsSink> sink) {
        return new RoleMappingSettings(properties, sink.getIfAvailable(),
                auth.oidc() == null ? null : auth.oidc().defaultRole());
    }

    /** The allowlist of docker hosts of the sandbox containers (stored settings; admin only). */
    @Bean
    public org.kendar.llm.web.commons.admin.DockerHostSettings dockerHostSettings(ObjectProvider<SettingsSink> sink) {
        return new org.kendar.llm.web.commons.admin.DockerHostSettings(sink.getIfAvailable());
    }

    /** The image of the dedicated container of the container script strategy of run_js (stored setting; admin only), published for the dockerjs plugin. */
    @Bean
    public org.kendar.llm.harness.sandbox.ScriptImage scriptImage(AgentHarness harness,
                                                                  org.kendar.llm.web.commons.admin.ImageSettings images) {
        org.kendar.llm.harness.sandbox.ScriptImage image = images::scriptImage;
        harness.services().publish(org.kendar.llm.harness.sandbox.ScriptImage.class, image);
        return image;
    }

    /** The container images roles may use (stored settings; admin only). */
    @Bean
    public org.kendar.llm.web.commons.admin.ImageSettings imageSettings(ObjectProvider<SettingsSink> sink) {
        return new org.kendar.llm.web.commons.admin.ImageSettings(sink.getIfAvailable());
    }

    /** This deployment's id, mixed into sandbox container/volume names so two installations never collide when they
     * share a Docker host (stored settings; admin only). Provisioned now, at boot, rather than as a side effect of
     * the first sandbox container placement: a backup taken right after startup then already carries it, so a
     * restore to the same instance (or a dry-run comparison) never sees it as a spurious later change. */
    @Bean
    public org.kendar.llm.web.commons.admin.InstallationSettings installationSettings(ObjectProvider<SettingsSink> sink) {
        var settings = new org.kendar.llm.web.commons.admin.InstallationSettings(sink.getIfAvailable());
        settings.current();
        return settings;
    }

    /**
     * The LiteLLM keys of the users; the proxy client exists only when {@code jllm.litellm.url} and {@code master-key}
     * are set. A bad master-key reference stops the server.
     */
    @Bean
    public org.kendar.llm.web.commons.admin.LiteLlmKeys liteLlmKeys(org.kendar.llm.web.commons.LiteLlmProperties props,
            AgentHarness harness, UserRepository users, Permissions permissions, ObjectMapper mapper,
            org.kendar.llm.cluster.Cluster cluster,
            @Value("${jllm.admin.provider-env-allow:*_API_KEY,*_API_TOKEN,JLLM_PROVIDER_*}") String envAllow) {
        if (!props.configured()) return org.kendar.llm.web.commons.admin.LiteLlmKeys.disabled();
        var providerAllow = java.util.Arrays.stream(envAllow.split(",")).map(String::trim).filter(x -> !x.isEmpty()).toList();
        String master = props.resolveMasterKey(providerAllow, System::getenv);
        var admin = new org.kendar.llm.harness.llm.LiteLlmAdminClient(props.url(), master, mapper, props.timeout());
        var keys = org.kendar.llm.web.commons.admin.LiteLlmKeys.over(harness, users, permissions, admin, props.limits(),
                cluster);
        keys.installResetLookup();
        return keys;
    }

    /** The clean-up steps of a deleted or expired user: the one the harness built, with the sandbox step registered. */
    @Bean
    public org.kendar.llm.harness.identity.UserLifecycle userLifecycle(AgentHarness harness,
            org.kendar.llm.harness.identity.SpendingManager spend,
            org.kendar.llm.web.commons.admin.LiteLlmKeys liteLlm,
            org.kendar.llm.web.commons.limits.RateLimits rateLimits) {
        var lifecycle = harness.services().lookup(org.kendar.llm.harness.identity.UserLifecycle.class).orElseThrow();
        // a failing step keeps the user (500, retry); the LiteLLM key step does nothing when no proxy is configured
        org.kendar.llm.web.commons.admin.UserDataSteps.registerRateLimits(lifecycle, rateLimits);
        lifecycle.registerExport("spend", (id, sink) -> {
            var all = new java.util.LinkedHashMap<String, Object>();
            for (var period : org.kendar.llm.harness.identity.CostBudget.Period.values()) {
                String key = period.key(java.time.Instant.now()); // the current day, week, month and the total
                all.put(key, spend.get(id, key));
            }
            sink.json("spend.json", all);
        });
        return lifecycle.register("spend", spend::deleteUser).register("litellm-key", liteLlm::delete);
    }

    /**
     * The rate limits of the users, from the {@code limits} setting of their role. Counters are per user, on this node
     * or, with a shared cluster, over every node (the running runs too: their run leases).
     * {@code jllm.web.rateLimit.anonymousPerMinute}: per address limit of the sign-in endpoints (default 0 = none).
     */
    @Bean
    public org.kendar.llm.web.commons.limits.RateLimits rateLimits(UserRepository users, Permissions permissions,
            ObjectProvider<AgentHarness> harness, org.kendar.llm.cluster.Cluster cluster,
            @Value("${jllm.web.rate-limit.anonymous-per-minute:${jllm.web.rateLimit.anonymousPerMinute:0}}") int anonymous) {
        java.util.function.ToIntFunction<String> running = id -> {
            var now = harness.getObject().runningChats();
            return (int) harness.getObject().sessions().list(id).stream().filter(s -> now.contains(s.chatId())).count();
        };
        java.util.function.ToIntFunction<String> chats = id -> harness.getObject().sessions().list(id).size();
        return new org.kendar.llm.web.commons.limits.RateLimits(
                id -> users.find(id).flatMap(u -> permissions.role(u.role()))
                        .map(r -> org.kendar.llm.web.commons.limits.RoleLimits.of(r.settings()))
                        .orElse(org.kendar.llm.web.commons.limits.RoleLimits.NONE),
                running, chats, ctx -> harness.getObject().runHooks(ctx),
                cluster.shared() ? new org.kendar.llm.web.commons.limits.SharedRateLimiter(cluster)
                        : new org.kendar.llm.web.commons.limits.InMemoryRateLimiter(java.time.Clock.systemUTC()),
                cluster.shared() ? new org.kendar.llm.web.commons.limits.SharedUsageLedger(cluster)
                        : new org.kendar.llm.web.commons.limits.LocalUsageLedger(java.time.Clock.systemUTC()),
                anonymous);
    }

    /** The limits inside a run: start of a run, tool calls, sandbox time. */
    @Bean
    public org.kendar.llm.web.commons.limits.LimitHooks limitHooks(org.kendar.llm.web.commons.limits.RateLimits limits,
            ObjectProvider<AgentHarness> harness) {
        return new org.kendar.llm.web.commons.limits.LimitHooks(limits,
                chatId -> harness.getObject().sessions().find(chatId)
                        .map(org.kendar.llm.harness.session.ChatSessionData::principal).orElse(null));
    }

    /** Installs the limit hooks into the harness (a plugin passed in code). */
    @Bean
    public org.kendar.llm.harness.plugin.HarnessPlugin rateLimitsPlugin(
            org.kendar.llm.web.commons.limits.LimitHooks hooks) {
        return new org.kendar.llm.web.commons.limits.LimitsPlugin(hooks);
    }

    /** The budget of a user: the cost-budget of their role, their own limit in place of the role's. */
    @Bean
    public org.kendar.llm.web.commons.users.UserBudgets userBudgets(UserRepository users, Permissions permissions) {
        return new org.kendar.llm.web.commons.users.UserBudgets(users, permissions);
    }

    /** Spend of the users against their budgets: {@code /api/me/usage}, {@code /api/admin/spend}, the reset. */
    @Bean
    public org.kendar.llm.web.commons.admin.SpendApi spendApi(UserRepository users,
            org.kendar.llm.web.commons.users.UserBudgets budgets,
            org.kendar.llm.harness.identity.SpendingManager spend, AgentHarness harness) {
        return new org.kendar.llm.web.commons.admin.SpendApi(users, budgets, spend, harness,
                java.time.Clock.systemUTC());
    }

    /** Usage per user for administrators: {@code /api/admin/usage} and its CSV. */
    @Bean
    public org.kendar.llm.web.commons.admin.UsageApi usageApi(UserRepository users,
            org.kendar.llm.harness.identity.SpendingManager spend, org.kendar.llm.web.commons.limits.RateLimits limits,
            org.kendar.llm.web.commons.UserActivity activity, AgentHarness harness) {
        return new org.kendar.llm.web.commons.admin.UsageApi(users, spend, limits, activity, harness,
                java.time.Clock.systemUTC());
    }

    /** Dangerous configuration shown to administrators (auto-provision into a role without limits); logged at startup. */
    @Bean(initMethod = "logAtStartup")
    public org.kendar.llm.web.commons.admin.AdminWarnings adminWarnings(OidcProperties auth, RoleMappingSettings mapping,
            Permissions permissions) {
        return new org.kendar.llm.web.commons.admin.AdminWarnings(auth, mapping::defaultRole, permissions);
    }

    /**
     * Wipes idle chats and workspaces once a day: {@code jllm.retention.idleChatDays} and
     * {@code jllm.retention.idleWorkspaceDays} (0 = off, the default). With a shared cluster one node sweeps per day.
     */
    @Bean(destroyMethod = "close")
    public org.kendar.llm.web.commons.admin.RetentionSweep retentionSweep(AgentHarness harness,
            org.kendar.llm.cluster.Cluster cluster,
            @Value("${jllm.retention.idleChatDays:0}") int chatDays,
            @Value("${jllm.retention.idleWorkspaceDays:0}") int workspaceDays) {
        return new org.kendar.llm.web.commons.admin.RetentionSweep(harness, java.time.Clock.systemUTC(), chatDays,
                workspaceDays, cluster).start(10);
    }

    /**
     * The legal pages ({@code jllm.web.legal.enabled}, {@code .dir}, {@code .version}) and the acceptance of them; off by
     * default.
     */
    @Bean
    public org.kendar.llm.web.commons.legal.LegalApi legalApi(AgentHarness harness, SettingsSink sink,
            org.kendar.llm.harness.identity.UserLifecycle lifecycle, JllmProperties jllm,
            @Value("${jllm.web.legal.enabled:false}") boolean enabled,
            @Value("${jllm.web.legal.dir:legal}") String dir,
            @Value("${jllm.web.legal.version:}") String version) {
        var pages = new org.kendar.llm.web.commons.legal.LegalPages(enabled, enabled ? root(dir) : null, version);
        return new org.kendar.llm.web.commons.legal.LegalApi(pages, sink, harness::runHooks, java.time.Clock.systemUTC(),
                jllm.web() == null ? null : jllm.web().abuseContact()).register(lifecycle);
    }

    /** In-app feedback, kept in the plugin storage of the host (files or SQL). */
    @Bean
    public org.kendar.llm.web.commons.admin.FeedbackApi feedbackApi(AgentHarness harness,
            org.kendar.llm.harness.identity.ChatAccess access) {
        return new org.kendar.llm.web.commons.admin.FeedbackApi(harness, access, java.time.Clock.systemUTC());
    }

    /**
     * Demo skills, flow and getting-started chat. {@code jllm.demo.install=true} installs the skills and the flow at
     * startup (never overwriting); {@code jllm.demo.roles} (comma separated) shares the flow with those roles only.
     */
    @Bean
    public org.kendar.llm.web.commons.admin.DemoContent demoContent(SkillRepository skills, AgentHarness harness) {
        return new org.kendar.llm.web.commons.admin.DemoContent(skills, harness);
    }

    @Bean
    public org.springframework.boot.ApplicationRunner demoInstaller(org.kendar.llm.web.commons.admin.DemoContent demo,
            @Value("${jllm.demo.install:false}") boolean install, @Value("${jllm.demo.roles:}") String roles) {
        return args -> {
            if (!install) return;
            var done = demo.install(java.util.Arrays.stream(roles.split(",")).map(String::trim).filter(x -> !x.isEmpty()).toList());
            org.slf4j.LoggerFactory.getLogger(WebAuthConfiguration.class).info("Demo content: {}", done);
        };
    }

    /** Role changes made by the mapping are raised to the harness hooks ({@code ROLE_CHANGED}). */
    @Bean
    public OidcApi oidcApi(OidcProperties auth, OidcClient client, UserRepository users,
                           LoginSessionRepository sessions, LoginThrottle throttle, RoleMappingSettings roleMapping,
                           Permissions permissions, AgentHarness harness, JllmProperties jllm,
                           org.kendar.llm.web.commons.admin.LiteLlmKeys liteLlm,
                           org.kendar.llm.web.commons.DisabledUsers disabled, org.kendar.llm.cluster.Cluster cluster) {
        return new OidcApi(auth, client, users, sessions, throttle, roleMapping, permissions, harness::runHooks,
                jllm.sessionMaxAge(), java.time.Clock.systemUTC(), liteLlm, cluster)
                .disabledUsers(disabled).abuseContact(jllm.web() == null ? null : jllm.web().abuseContact());
    }

    @Bean
    public AuthApi authApi(UserRepository users, CookieAuthentication authentication, LoginSessionRepository sessions,
                           LoginThrottle throttle, OidcProperties auth, JllmProperties jllm,
                           org.kendar.llm.web.commons.admin.LiteLlmKeys liteLlm, AgentHarness harness,
                           org.kendar.llm.web.commons.DisabledUsers disabled) {
        return new AuthApi(users, authentication, sessions, throttle, auth, jllm.sessionMaxAge(),
                java.time.Clock.systemUTC(), liteLlm, harness::runHooks).disabledUsers(disabled);
    }

    /** The runs kill switch, the one-shot disable of a user and the active users list. */
    @Bean
    public org.kendar.llm.web.commons.admin.AbuseControlApi abuseControlApi(UserRepository users,
            org.kendar.llm.harness.identity.UserLifecycle lifecycle, AgentHarness harness,
            org.kendar.llm.web.commons.RunsSwitch runs, org.kendar.llm.web.commons.DisabledUsers disabled,
            org.kendar.llm.web.commons.UserActivity activity, org.kendar.llm.web.commons.limits.RateLimits limits,
            org.kendar.llm.harness.identity.SpendingManager spend) {
        return new org.kendar.llm.web.commons.admin.AbuseControlApi(users, lifecycle, harness, runs, disabled,
                activity, limits, spend, java.time.Clock.systemUTC());
    }

    /** The audit trail for administrators ({@code /api/admin/audit}); answers 404 when the audit store is off. */
    @Bean
    public org.kendar.llm.web.commons.admin.AuditApi auditApi(
            ObjectProvider<org.kendar.llm.harness.audit.AuditStore> store) {
        return new org.kendar.llm.web.commons.admin.AuditApi(store.getIfAvailable());
    }

    /**
     * Liveness and readiness ({@code /api/health/*}, {@code /api/admin/health}). Checks: the store, the default
     * provider, the main Docker host and the workspace snapshot store (both only when a role uses a docker sandbox)
     * and every {@code HealthApi.Check} bean
     * (the maintenance mode of the backup adds one). {@code jllm.health.timeout}: seconds per check (default 2).
     */
    @Bean
    public org.kendar.llm.web.commons.HealthApi healthApi(AgentHarness harness, Permissions permissions,
            ObjectProvider<javax.sql.DataSource> dataSource,
            ObjectProvider<org.kendar.llm.web.commons.HealthApi.Check> extra,
            org.kendar.llm.web.commons.admin.SnapshotStoreSettings snapshots,
            @Value("${jllm.webauth-dir:webauth}") String webauthDir,
            @Value("${jllm.health.timeout:2}") long timeoutSeconds) {
        java.time.Duration timeout = java.time.Duration.ofSeconds(Math.max(1, timeoutSeconds));
        java.util.List<org.kendar.llm.web.commons.HealthApi.Check> checks = new java.util.ArrayList<>();
        javax.sql.DataSource ds = dataSource.getIfAvailable();
        checks.add(ds != null ? org.kendar.llm.web.commons.HealthChecks.sql(ds)
                : org.kendar.llm.web.commons.HealthChecks.files(root(webauthDir)));
        checks.add(org.kendar.llm.web.commons.HealthChecks.provider(harness));
        checks.add(org.kendar.llm.web.commons.HealthChecks.docker(
                () -> permissions.roles().stream().anyMatch(r -> r.sandbox().kind().docker()),
                new org.kendar.llm.harness.sandbox.ProcessDockerCommandRunner(), timeout));
        checks.add(org.kendar.llm.web.commons.HealthChecks.snapshots(
                () -> permissions.roles().stream().anyMatch(r -> r.sandbox().kind().docker()), snapshots));
        extra.orderedStream().forEach(checks::add);
        return new org.kendar.llm.web.commons.HealthApi(checks, timeout);
    }

    @Bean
    public MeApi meApi(UserRepository users, Permissions permissions, SkillRepository skills,
                       LoginSessionRepository sessions, LoginThrottle throttle, AgentHarness harness,
                       ToolCatalogView catalog) {
        return new MeApi(users, permissions, skills, sessions, throttle, harness, catalog,
                org.kendar.llm.web.commons.users.SandboxBackend.of(harness));
    }

    @Bean
    public AdminApi adminApi(UserRepository users, Permissions permissions, SkillRepository skills,
                             LoginSessionRepository sessions, AgentHarness harness, ToolCatalogView catalog,
                             RoleMappingSettings roleMapping, LoginThrottle throttle,
                             org.kendar.llm.web.commons.admin.DockerHostSettings dockerHosts,
                             org.kendar.llm.web.commons.admin.ImageSettings images,
                             org.kendar.llm.web.commons.admin.InstallationSettings installation,
                             org.kendar.llm.harness.identity.UserLifecycle lifecycle,
                             org.kendar.llm.web.commons.admin.LiteLlmKeys liteLlm) {
        return new AdminApi(users, permissions, skills, sessions, harness, catalog, roleMapping, throttle, dockerHosts,
                images, installation, lifecycle, org.kendar.llm.web.commons.users.SandboxBackend.of(harness), liteLlm);
    }

    /**
     * Removes the users whose optional expiry has passed, every {@code jllm.user-expiry-sweep-minutes} (default 5); one
     * node per period.
     */
    @Bean(destroyMethod = "close")
    public org.kendar.llm.web.commons.admin.UserExpirySweep userExpirySweep(
            AdminApi admin, org.kendar.llm.cluster.Cluster cluster,
            @Value("${jllm.user-expiry-sweep-minutes:5}") long minutes) {
        return new org.kendar.llm.web.commons.admin.UserExpirySweep(admin, minutes, cluster);
    }

    /** Both the {@code WebAuthentication} and the {@code ChatAccess} of the web API. */
    @Bean
    public CookieAuthentication cookieAuthentication(UserRepository users, LoginSessionRepository sessions,
                                                     org.kendar.llm.web.commons.DisabledUsers disabled) {
        return new CookieAuthentication(users, sessions).disabledUsers(disabled);
    }

    @Bean
    public ToolCatalogView toolCatalogView(AgentHarness harness) {
        return new ToolCatalogView(harness);
    }

    /** A {@link TokenStore} bean (e.g. a database) replaces the token files. */
    @Bean
    public HarnessIdentity harnessIdentity(UserRepository users, Permissions permissions, SkillRepository skills,
                                           ObjectProvider<TokenStore> tokenStoreBean,
                                           org.kendar.llm.web.commons.admin.DockerHostSettings dockerHosts,
                                           org.kendar.llm.web.commons.admin.ImageSettings images,
                                           org.kendar.llm.web.commons.admin.InstallationSettings installation,
                                           org.kendar.llm.web.commons.users.UserBudgets budgets,
                                           org.kendar.llm.harness.identity.SpendingManager spend,
                                           ObjectProvider<AgentHarness> harnessLate,
                                           @Value("${jllm.webauth-dir:webauth}") String webauthDir) {
        // the harness is built from this identity: looked up when a user is blocked, not now
        var budget = new org.kendar.llm.web.commons.users.RoleBudgetGuard(budgets, spend, java.time.Clock.systemUTC())
                .onBlocked((user, message) -> org.kendar.llm.web.commons.admin.AdminAudit.emit(
                        harnessLate.getIfAvailable(), "system", "budget.blocked", user, message));
        Path tokens = root(webauthDir).resolve("tokens");
        TokenStore tokenStore = tokenStoreBean.getIfAvailable();
        CredentialResolver credentials = new UserCredentialResolver(users);
        UserPolicyResolver policies = permissions.resolver(users, skills);
        Function<String, HarnessPrincipal> principals = id -> users.find(id).map(User::principal).orElse(null);
        Function<String, org.kendar.llm.harness.identity.RoleSandbox> sandboxes = id -> permissions.sandboxOf(users, id);
        var hostOf = dockerHosts.forUsers(users);
        return new HarnessIdentity() {
            @Override
            public org.kendar.llm.harness.auth.BudgetGuard budget() {
                return budget;
            }

            @Override
            public Function<org.kendar.llm.harness.identity.RoleSandbox, String> sandboxImages() {
                return images::resolve;
            }

            @Override
            public Function<String, org.kendar.llm.harness.sandbox.DockerHostSpec> dockerHosts() {
                return hostOf;
            }

            @Override
            public java.util.List<org.kendar.llm.harness.sandbox.DockerHostSpec> allDockerHosts() {
                return dockerHosts.all();
            }

            @Override
            public java.util.List<org.kendar.llm.harness.sandbox.DockerHostSpec> placementPool() {
                return dockerHosts.pool();
            }

            @Override
            public java.util.Set<String> lostDockerHosts() {
                return dockerHosts.lostHosts();
            }

            @Override
            public String installationId() {
                return installation.current();
            }

            @Override
            public Function<String, org.kendar.llm.harness.identity.RoleSandbox> sandboxes() {
                return sandboxes;
            }

            @Override
            public boolean mayRunUnattended(java.util.Set<String> roles) {
                return permissions.mayRunUnattended(roles);
            }

            @Override
            public boolean mayRunCommands(java.util.Set<String> roles) {
                return permissions.mayRunCommands(roles);
            }

            @Override
            public org.kendar.llm.harness.workflows.FlowToolSwitchService flowToolSwitches() {
                return new org.kendar.llm.web.commons.users.UserFlowToolSwitches(users);
            }

            @Override
            public boolean usesSharedLocal() {
                return permissions.usesSharedLocal();
            }

            @Override
            public CredentialResolver credentials() {
                return credentials;
            }

            @Override
            public UserPolicyResolver policies() {
                return policies;
            }

            @Override
            public Function<String, HarnessPrincipal> principals() {
                return principals;
            }

            /** {@code <webauth>/tokens}: one encrypted file per user. */
            @Override
            public Path tokenDir() {
                return tokens;
            }

            @Override
            public TokenStore tokenStore() {
                return tokenStore;
            }
        };
    }
}
