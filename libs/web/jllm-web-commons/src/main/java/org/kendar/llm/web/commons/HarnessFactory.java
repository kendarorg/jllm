package org.kendar.llm.web.commons;

import org.kendar.llm.harness.identity.HarnessIdentity;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.kendar.llm.harness.AgentHarness;
import org.kendar.llm.harness.AgentHarnessBuilder;
import org.kendar.llm.harness.HarnessConfig;
import org.kendar.llm.harness.context.mnemonic.FileMnemonicStore;
import org.kendar.llm.harness.context.mnemonic.MnemonicStore;
import org.kendar.llm.harness.llm.ModelClient;
import org.kendar.llm.harness.sandbox.ChatDirLayout;
import org.kendar.llm.harness.sandbox.DisabledSandboxExecutor;
import org.kendar.llm.harness.sandbox.RoutedSandboxExecutor;
import org.kendar.llm.harness.sandbox.SandboxKind;
import org.kendar.llm.harness.session.ChatSessionStore;
import org.kendar.llm.harness.session.FileChatSessionStore;
import org.kendar.llm.harness.session.HistoryRootLock;
import org.kendar.llm.harness.session.FileHistorySubAgentRunLog;
import org.kendar.llm.harness.session.InMemorySubAgentRunLog;
import org.kendar.llm.harness.session.SubAgentRunLog;
import org.kendar.llm.harness.settings.ConfigProvider;
import org.kendar.llm.harness.settings.PathSettings;
import org.kendar.llm.harness.settings.VirtualConfigProvider;
import org.kendar.llm.harness.settings.HarnessConfigMapper;
import org.kendar.llm.harness.settings.HarnessSettings;
import org.kendar.llm.harness.settings.HarnessSettingsLoader;
import org.kendar.llm.harness.settings.FolderTrust;
import org.kendar.llm.harness.settings.SettingsSink;
import org.kendar.llm.harness.settings.SettingsSource;
import org.kendar.llm.harness.state.FileStateStore;
import org.kendar.llm.harness.state.StateStore;
import org.kendar.llm.harness.tools.ExternalLinks;
import org.kendar.llm.web.commons.plugins.StoredPluginValues;

import java.nio.file.Path;

/**
 * Builds the {@link AgentHarness} and what the web host needs around it, from the {@code jllm.*} settings. A part the
 * application keeps elsewhere (a database) is passed in; null means the file-based default.
 */
public final class HarnessFactory {

    private HarnessFactory() {
    }

    /** What a chat reports when neither {@code jllm.provider} nor a stored default provider is set. */
    static final String NO_PROVIDER = "no provider configured: set jllm.provider or choose a default provider in admin";


    /**
     * The session entry of {@code jllm.apiKey}, {@code jllm.baseUrl} and {@code jllm.model}: the provider {@code
     * jllm.provider} (else the stored {@code defaultProvider}) with those fields replaced, without the user logins of
     * the original. Null when none is set.
     *
     * @throws IllegalArgumentException for an unknown provider, or for overrides without any provider to apply to
     */
    static org.kendar.llm.harness.llm.ProviderSettings sessionProvider(JllmProperties p, HarnessSettings settings,
                                                                       ObjectMapper mapper) {
        var catalog = new org.kendar.llm.harness.llm.ProviderCatalog(settings.providers(), mapper,
                p.maxTokensOrDefault(), org.kendar.llm.harness.auth.OAuthCredentialResolver.none());
        boolean overrides = JllmProperties.blankToNull(p.apiKey()) != null || JllmProperties.blankToNull(p.baseUrl()) != null
                || JllmProperties.blankToNull(p.model()) != null;
        String name = p.providerOrNull() != null ? p.providerOrNull()
                : settings.defaultProvider() == null ? null : settings.defaultProvider().trim().toLowerCase();
        if (name == null) {
            if (overrides) throw new IllegalArgumentException("jllm.api-key, jllm.base-url and jllm.model need a provider: "
                    + "set jllm.provider or choose a default provider in admin");
            return null;
        }
        var base = catalog.find(name);
        if (base == null) {
            throw new IllegalArgumentException("Unknown provider '" + name + "' (known: "
                    + String.join(", ", catalog.names()) + ")");
        }
        if (!overrides) return null;
        return base.overridden(p.apiKey(), p.baseUrl(), p.model(), p.maxTokensOrDefault());
    }

    /**
     * @param modelClient    a main model client the application built itself; null: the harness builds the provider
     *                       {@code jllm.provider} (with the {@code jllm.apiKey}, {@code baseUrl} and {@code model}
     *                       overrides) in its catalog, so it authenticates the user of each call
     * @param provider       where the configuration comes from: a {@link VirtualConfigProvider} (database or
     *                       server-only directory); anything else, or none, stops the start. No file of a working or chat
     *                       directory is ever read
     * @param settingsSink   the settings an administrator stored at runtime: their sections join the layers last, so a
     *                       stored value wins (null: none). Read when the harness is built, but the plugins' values,
     *                       read at each call ({@link StoredPluginValues})
     * @param sessionStore   the chats (null: files under each chat's history root)
     * @param backupRecords  where the sandbox keeps the backup record of a removed container (the SQL store; null: a
     *                       file per owner). The workspaces go to the snapshot store an administrator chose
     *                       ({@link org.kendar.llm.web.commons.admin.SnapshotStoreSettings}), by default a folder:
     *                       {@code sandbox.backups.path}, else {@code .snapshots} under the chats directory
     * @param snapshotLinks  which conversation step each workspace snapshot belongs to (the SQL store; null: in memory)
     * @param plugins        plugins supplied by the application (the tracing starters): installed like plugins passed in
     *                       code, so no entry under {@code plugins} is needed unless it says {@code enabled: false}
     */
    public static AgentHarness harness(JllmProperties p, ModelClient modelClient,
                                       ObjectMapper mapper, HarnessIdentity identity,
                                       ConfigProvider provider,
                                       SettingsSink settingsSink,
                                       ChatSessionStore sessionStore,
                                       SubAgentRunLog subAgentRunLog,
                                       MnemonicStore mnemonicStore,
                                       StateStore stateStore,
                                       org.kendar.llm.harness.sandbox.BackupRecordStore backupRecords,
                                       org.kendar.llm.snapshot.SnapshotLinks snapshotLinks,
                                       java.util.List<org.kendar.llm.harness.plugin.HarnessPlugin> plugins,
                                       org.kendar.llm.harness.plugin.ServiceRegistry services) {
        if (!(provider instanceof VirtualConfigProvider virtual)) {
            throw new IllegalStateException("The web host needs a virtual configuration: a SqlConfigProvider (jllm.store=sql) "
                    + "or a RemoteFileConfigProvider (jllm.store=file), not "
                    + (provider == null ? "none" : provider.getClass().getSimpleName()));
        }
        Path chatsDir = p.chatsPath();
        java.util.Map<String, Path> serverPaths = new java.util.LinkedHashMap<>();
        for (Path sp : virtual.serverPaths()) serverPaths.put("the configuration (" + virtual.describe() + ")", sp);
        String pluginDirName = JllmProperties.blankToNull(p.pluginDir());
        if (pluginDirName != null) serverPaths.put("jllm.plugin-dir", Path.of(pluginDirName));
        ChatsDirGuard.check(chatsDir, serverPaths);
        SettingsSource files = virtualOnly(virtual.settings());
        SettingsSource layers = settingsSink == null ? files : withStored(files, settingsSink);
        SettingsSource checked = () -> {
            var all = layers.layers();
            for (var layer : all) PathSettings.check(layer.tree(), layer.origin());
            return all;
        };
        // suspicious content in the settings: logged, and listed to the users by /api/content-warnings
        var contentWarnings = new org.kendar.llm.harness.safety.ContentWarnings();
        HarnessSettings settings = HarnessSettingsLoader.loadLayered(checked, null, System::getenv,
                FolderTrust.Prompt.NONE, null,
                org.slf4j.LoggerFactory.getLogger(HarnessFactory.class)::warn, contentWarnings);
        var instructions = virtual.instructions();
        String promptReplace = instructions.systemPromptReplace().orElse(null);
        String promptAppend = org.kendar.llm.harness.instructions.SystemPromptFiles.join(
                org.kendar.llm.harness.instructions.SystemPromptFiles.join(instructions.systemPromptAppend(),
                        instructions.renderGlobal()),
                JllmProperties.blankToNull(p.systemPrompt()));
        // same precedence as the CLI: the property wins over the settings file
        var b = withoutStdioMcpServers(withoutExternalLinks(settings)).toBuilder();
        b.instructionFiles(java.util.List.of()); // no instruction file is read from a disk of the server
        b.agents(mergeAgents(settings.agents(), virtual.agents().all()));
        if (p.contextTokens() != null && p.contextTokens() > 0) b.maxTokens(p.contextTokens());
        if (JllmProperties.blankToNull(p.contextStrategy()) != null) b.contextStrategy(p.contextStrategy());
        if (Boolean.TRUE.equals(p.smallModel())) b.smallModel(true);
        if (JllmProperties.blankToNull(p.sandbox()) != null) {
            LOG.warn("jllm.sandbox={} is ignored: on the web the sandbox (none, shared-local, docker-isolated or docker-open) is set per role by an "
                    + "administrator; jllm.docker-* only set the defaults of the docker sandboxes (the image comes from the role, see the allowed images)", p.sandbox());
        }
        if (JllmProperties.blankToNull(p.dockerScope()) != null) b.dockerScope(p.dockerScope());
        if (JllmProperties.blankToNull(p.dockerProfile()) != null) b.dockerProfile(p.dockerProfile());
        if (p.dockerRemote() != null || JllmProperties.blankToNull(p.dockerRemoteHost()) != null) {
            b.dockerRemote(p.dockerRemote(), JllmProperties.blankToNull(p.dockerRemoteHost()));
        }
        settings = b.build();
        // the plugins: settings files, then the properties; what an administrator stored wins, key by key, at the start
        // and at each call alike
        var storages = virtual.pluginStorages();
        var pluginValues = new StoredPluginValues(withPluginProperties(settings, p, mapper).plugins(),
                withPluginProperties(HarnessSettings.empty().toBuilder().plugins(StoredPluginValues.raw(files)).build(), p, mapper)
                        .plugins(), settingsSink, storages, services);
        services.publish(org.kendar.llm.harness.plugin.PluginValues.class, pluginValues);
        services.publish(StoredPluginValues.class, pluginValues);
        services.publish(org.kendar.llm.harness.plugin.PluginSwitch.class, pluginValues);
        settings = withUntrustedScriptPolicy(settings.toBuilder().plugins(pluginValues.atStart()).build());
        services.publish(org.kendar.llm.harness.plugin.PluginsSettings.class,
                new org.kendar.llm.harness.plugin.PluginsSettings(settings.plugins()));
        HarnessConfig config = HarnessConfigMapper.apply(settings, HarnessConfig.defaults());
        String searchKey = JllmProperties.blankToNull(p.searchApiKey());
        if (searchKey == null) searchKey = System.getenv("BRAVE_API_KEY");
        if (searchKey != null) config = config.withSearchApiKey(searchKey);
        if (p.maxTurns() != null && p.maxTurns() > 0) config = config.withMaxTurns(p.maxTurns());
        config = config.withMaxTokens(p.maxTokensOrDefault());

        ChatDirLayout sandbox = new ChatDirLayout(chatsDir);
        HistoryRootLock.acquire(sandbox.location()); // one process per base directory; held until the process ends
        // plugins find the host's plugin storage in the shared registry: the provider's, without the area of the host
        services.publish(org.kendar.llm.harness.plugin.PluginStorages.class, StoredPluginValues.guarded(storages));
        // flows may be marked unattended only by administrators and by roles that have the flag
        services.publish(org.kendar.llm.harness.workflows.UnattendedRoles.class, identity::mayRunUnattended);
        // shell commands from flows: administrators and roles with run-commands (editable in the role editor)
        services.publish(org.kendar.llm.harness.workflows.CommandRoles.class, identity::mayRunCommands);
        // the tools a user switched off per flow are kept in the user profile, in whichever store the users are
        if (identity.flowToolSwitches() != null) {
            services.publish(org.kendar.llm.harness.workflows.FlowToolSwitchService.class, identity.flowToolSwitches());
        }
        // the run limits an administrator stored (execution, loop) over the document, read at each run
        var storedLimits = settingsSink == null ? null
                : new org.kendar.llm.web.commons.admin.StoredLimits(virtual, settingsSink);
        AgentHarnessBuilder builder = new AgentHarnessBuilder().services(services)
                .scopedInstructionFiles(HarnessSettings.DEFAULT_INSTRUCTION_FILES);
        plugins.forEach(builder::plugin);
        if (JllmProperties.blankToNull(p.pluginDir()) != null) builder.pluginDir(Path.of(p.pluginDir()));
        else if (java.nio.file.Files.isDirectory(Path.of("plugins"))) builder.pluginDir(Path.of("plugins"));
        // the sandbox is built before the harness: it asks the chat store, later, whose chat a container belongs to
        var harnessRef = new java.util.concurrent.atomic.AtomicReference<AgentHarness>();
        // what must go with a user: the sandbox registers its step below, other parts attach theirs to this service
        var lifecycle = new org.kendar.llm.harness.identity.UserLifecycle();
        services.publish(org.kendar.llm.harness.identity.UserLifecycle.class, lifecycle);
        // the workspaces of the containers: the snapshot store an administrator chose, shared by every node
        var cluster = services.lookup(org.kendar.llm.cluster.Cluster.class).orElse(null);
        var snapshotStore = new org.kendar.llm.web.commons.admin.SnapshotStoreSettings(settingsSink, chatsDir,
                settings.sandboxBackupsPath(), measured(snapshotLinks == null
                        ? org.kendar.llm.snapshot.SnapshotLinks.memory() : snapshotLinks, harnessRef::get), System::getenv);
        services.publish(org.kendar.llm.web.commons.admin.SnapshotStoreSettings.class, snapshotStore);
        if (cluster != null) {
            snapshotStore.scheduleRetention(cluster);
            if (cluster.shared()) warnNodeLocalWorkspaces(snapshotStore, identity);
        }
        if (modelClient != null) {
            builder.modelClient(modelClient);
        } else {
            var session = sessionProvider(p, settings, mapper);
            // explicit jllm.provider, else the stored defaultProvider (the harness reads it from the settings)
            builder.activeProvider(session != null ? org.kendar.llm.harness.llm.ProviderCatalog.CUSTOM
                    : p.providerOrNull()).sessionProvider(session).noProviderMessage(NO_PROVIDER);
        }
        AgentHarness harness = builder
                .config(config)
                .systemPrompt(promptAppend)
                .systemPromptReplace(promptReplace)
                .sandbox(executor(identity, config, sandbox,
                        sharedLocalRequired(p, settings.sharedLocalSandbox(), identity.usesSharedLocal()),
                        p.allowMissingBwrap(), harnessRef, backupRecords,
                        services.lookup(org.kendar.llm.harness.sandbox.SandboxLeaseStore.class).orElse(null),
                        cluster, lifecycle, snapshotStore.snapshots(),
                        settings.sandboxBackupsPath()))
                // chat history: files under each chat's history root, unless the application supplies the beans
                .sessionStore(sessionStore != null ? sessionStore
                        : new FileChatSessionStore(sandbox::historyRoot, () -> chatHistoryRoots(sandbox), mapper))
                .subAgentRunLog(subAgentRunLog != null ? subAgentRunLog
                        : new FileHistorySubAgentRunLog(new InMemorySubAgentRunLog(), sandbox::historyRoot))
                .mnemonicStore(mnemonicStore != null ? mnemonicStore : new FileMnemonicStore(sandbox::historyRoot))
                .stateStore(stateStore != null ? stateStore : new FileStateStore(sandbox::historyRoot))
                .settings(settings)
                .globalLimits(() -> org.kendar.llm.harness.settings.GlobalLimits.of(storedLimits == null
                        ? virtual.settingsDocument() : storedLimits.overlay(virtual.settingsDocument())))
                .objectMapper(mapper)
                .credentialResolver(identity.credentials())
                .userPolicyResolver(identity.policies())
                .principalDirectory(identity.principals())
                .budgetGuard(identity.budget())
                .tokenStoreDir(identity.tokenDir())
                .tokenStore(identity.tokenStore())
                .contentWarnings(contentWarnings)
                .discoverPlugins()
                .build();
        harnessRef.set(harness);
        harness.enforceChatRetention(settings.chatRetentionLimit(), null);
        return harness;
    }

    /** The step links, each recorded snapshot also counted in the harness metrics (size, bytes added, time taken). */
    static org.kendar.llm.snapshot.SnapshotLinks measured(org.kendar.llm.snapshot.SnapshotLinks links,
                                                         java.util.function.Supplier<AgentHarness> harness) {
        return new org.kendar.llm.snapshot.SnapshotLinks() {
            @Override
            public void record(org.kendar.llm.snapshot.SnapshotLink link) {
                links.record(link);
                AgentHarness h = harness.get();
                if (h == null) return;
                try {
                    h.metrics().snapshot(link.reason(), link.size(), link.added(),
                            java.time.Duration.ofMillis(Math.max(0, link.durationMs())));
                } catch (RuntimeException e) { // boundary: metrics never fail a snapshot
                    LOG.debug("Snapshot metric not recorded: {}", e.toString());
                }
            }

            @Override
            public java.util.List<org.kendar.llm.snapshot.SnapshotLink> ofChat(String chatId) {
                return links.ofChat(chatId);
            }

            @Override
            public void deleteChat(String chatId) {
                links.deleteChat(chatId);
            }

            @Override
            public void deleteOwner(String owner) {
                links.deleteOwner(owner);
            }

            @Override
            public void deleteSnapshot(String owner, String snapshotId) {
                links.deleteSnapshot(owner, snapshotId);
            }
        };
    }

    /** The settings layers of a virtual provider: a project layer cannot exist (there is no project folder). */
    private static SettingsSource virtualOnly(SettingsSource base) {
        return () -> {
            var all = base.layers();
            for (var l : all) {
                if (l.kind() == org.kendar.llm.harness.settings.SettingsLayer.Kind.PROJECT) {
                    throw new IllegalStateException("Settings " + l.origin() + " is a project layer: the web host has no project folder");
                }
            }
            return all;
        };
    }

    /**
     * The layers, then the stored sections but {@code plugins}: those values replace each other whole and are never
     * expanded ({@link StoredPluginValues}).
     */
    private static SettingsSource withStored(SettingsSource base, SettingsSink sink) {
        return () -> {
            var out = new java.util.ArrayList<>(base.layers());
            sink.layer().ifPresent(l -> {
                var tree = ((com.fasterxml.jackson.databind.node.ObjectNode) l.tree()).deepCopy();
                tree.remove(StoredPluginValues.SECTION);
                if (!tree.isEmpty()) out.add(new org.kendar.llm.harness.settings.SettingsLayer(l.kind(), l.origin(), tree));
            });
            return out;
        };
    }

    /** The settings with the {@code jllm.plugins} properties over their plugins. */
    private static HarnessSettings withPluginProperties(HarnessSettings settings, JllmProperties p, ObjectMapper mapper) {
        if (p.plugins() == null) return settings;
        for (var e : p.plugins().entrySet()) {
            if (e.getValue() == null) continue;
            settings = settings.withPlugin(e.getKey(), e.getValue().enabled(),
                    e.getValue().settings() == null ? null : mapper.valueToTree(e.getValue().settings()));
        }
        return settings;
    }

    /** The agents of the settings, the provider's agents replacing those of the same name. */
    static java.util.List<org.kendar.llm.harness.settings.AgentSettings> mergeAgents(
            java.util.List<org.kendar.llm.harness.settings.AgentSettings> fromSettings,
            java.util.List<org.kendar.llm.harness.settings.AgentSettings> fromProvider) {
        var out = new java.util.LinkedHashMap<String, org.kendar.llm.harness.settings.AgentSettings>();
        if (fromSettings != null) fromSettings.forEach(a -> out.put(a.name(), a));
        fromProvider.forEach(a -> out.put(a.name(), a));
        return java.util.List.copyOf(out.values());
    }

    /** {@code <base>/<chatId>/.jllm/history} of every chat directory below the base; dot-directories (sandbox data) are not chats. */
    private static java.util.List<Path> chatHistoryRoots(ChatDirLayout sandbox) {
        Path base = sandbox.location();
        if (!java.nio.file.Files.isDirectory(base)) return java.util.List.of();
        try (var s = java.nio.file.Files.list(base)) {
            return s.filter(java.nio.file.Files::isDirectory)
                    .filter(d -> !d.getFileName().toString().startsWith("."))
                    .map(d -> sandbox.historyRoot(d.getFileName().toString()))
                    .filter(java.nio.file.Files::isDirectory).toList();
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    /**
     * The runner of the chats: one per sandbox kind, chosen by the role of the chat's user (see {@link
     * RoutedSandboxExecutor}). Roles have no sandbox unless an administrator gives them one: file tools and the shell
     * then fail with an error the model sees. A chat's user is the principal the host attached to it. Building the
     * container runner does not touch docker; it is used only by the chats whose role says docker.
     */
    private static org.kendar.llm.harness.sandbox.SandboxExecutor executor(HarnessIdentity identity, HarnessConfig config,
                                                                          ChatDirLayout layout,
                                                                          boolean sharedLocalUsed,
                                                                          boolean allowUnconfined,
                                                                          java.util.concurrent.atomic.AtomicReference<AgentHarness> harness,
                                                                          org.kendar.llm.harness.sandbox.BackupRecordStore backupRecords,
                                                                          org.kendar.llm.harness.sandbox.SandboxLeaseStore leases,
                                                                          org.kendar.llm.cluster.Cluster cluster,
                                                                          org.kendar.llm.harness.identity.UserLifecycle lifecycle,
                                                                          org.kendar.llm.snapshot.Snapshots snapshots,
                                                                          String formerTarballs) {
        java.util.function.Function<String, String> userOf = chatId -> {
            AgentHarness h = harness.get();
            return h == null ? null : h.sessions().find(chatId)
                    .map(org.kendar.llm.harness.session.ChatSessionData::principal).orElse(null);
        };
        java.util.function.Function<String, org.kendar.llm.harness.identity.RoleSandbox> roleSandboxOf = chatId -> {
            String user = userOf.apply(chatId);
            return user == null ? org.kendar.llm.harness.identity.RoleSandbox.NONE : identity.sandboxes().apply(user);
        };
        var docker = new org.kendar.llm.harness.sandbox.RemoteExecSandboxExecutor(config,
                new org.kendar.llm.harness.sandbox.ProcessDockerCommandRunner(), System.getenv("DOCKER_HOST"), layout,
                org.kendar.llm.harness.sandbox.RemoteExecSandboxExecutor.Kind.WEB, layout.location(), userOf,
                chatId -> policyOf(config, roleSandboxOf.apply(chatId), userOf.apply(chatId), identity), backupRecords, snapshots);
        // the workspace tarballs of the former storage move into the snapshot store (once: they are deleted)
        docker.importTarballs(layout.location().resolve(".backups"));
        if (formerTarballs != null) docker.importTarballs(Path.of(formerTarballs));
        // the node id of the cluster: stable across restarts, so a restarted node finds its leases again
        if (leases != null) {
            docker.shareRegistry(leases, cluster != null ? cluster
                    : org.kendar.llm.cluster.Cluster.memory(org.kendar.llm.cluster.Cluster.defaultNodeId(),
                    java.time.Clock.systemUTC()));
        }
        // users without an override of their own: the least loaded host of the pool, when the admin chose that
        docker.placementPool(identity::placementPool);
        // this deployment's id: so a chat or user id colliding with another installation's, on a shared docker host,
        // never collides on a container/volume name nor fools the orphan sweep
        docker.installationId(identity::installationId);
        docker.onWarning(LOG::warn);
        // lifecycle events (start, stop, backup, remove, drop, sweep): audit trail through the hooks, and the counters
        docker.onEvent(e -> {
            AgentHarness h = harness.get();
            org.kendar.llm.web.commons.admin.AdminAudit.emit(h, "system", "sandbox." + e.action(),
                    e.container() == null ? "sandbox" : e.container(),
                    (e.user() == null ? "" : "user " + e.user() + ": ") + e.detail());
            if (h != null) {
                h.metrics().sandboxEvent(e.action());
                h.metrics().sandboxContainers(e.containersPerHost());
            }
        });
        // the other nodes forget the containers of a user this node stopped or dropped (Docker is done once, here),
        // and those on a docker host another node recovered as lost
        if (cluster != null) {
            cluster.signals().subscribe(USER_SIGNAL, s -> {
                if (!cluster.nodeId().equals(s.origin())) docker.forgetUser(s.payload());
            });
            cluster.signals().subscribe(HOST_SIGNAL, s -> {
                if (!cluster.nodeId().equals(s.origin())) docker.forgetHost(s.payload());
            });
        }
        // a lost docker host is emptied by the sweep whenever it answers again
        docker.lostHosts(identity::lostDockerHosts);
        // a deleted or expired user: their containers, volumes, snapshots (with their step links), backup records and
        // lease rows, on every docker host. Registered before the web's "chats" step, so the chats are still listed:
        // a chat-scope workspace is kept under its chat, whatever sandbox the user's role has now
        lifecycle.register("sandbox", u -> {
            AgentHarness h = harness.get();
            java.util.List<String> chats = h == null ? java.util.List.of() : h.sessions().list(u).stream()
                    .map(org.kendar.llm.harness.session.ChatSessionData::chatId).toList();
            // dropUser throws when a container or volume genuinely failed to be removed, so this step (and so the
            // ACCOUNT phase that deletes the user row) fails too; the other nodes are told regardless, since this
            // node has already forgotten its own in-memory state whatever Docker did
            try {
                docker.dropUser(u, chats, identity.allDockerHosts());
            } finally {
                tellNodes(cluster, u);
            }
        });
        // a disabled user (and, first, a deleted one): their containers are stopped at once, data stays
        lifecycle.register("sandbox-stop", org.kendar.llm.harness.identity.UserLifecycle.Phase.REVOKE, u -> {
            docker.stopUser(u, identity.allDockerHosts());
            tellNodes(cluster, u);
        });
        // what the export says of it: the backup records (the snapshots stay where they are)
        lifecycle.registerExport("sandbox", (id, sink) -> sink.json("backups.json", docker.backupRecordsOf(id)));
        // the role decides (admin-only); the web never falls back because of a setting
        // outside Linux the fallback would run unconfined as the server user: only under the testing flag
        boolean confinable = allowUnconfined || System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("linux");
        docker.fallbackAllowed(chatId -> confinable && roleSandboxOf.apply(chatId).localFallback());
        var runners = new java.util.HashMap<SandboxKind, org.kendar.llm.harness.sandbox.SandboxExecutor>();
        runners.put(SandboxKind.NONE, new DisabledSandboxExecutor(layout));
        runners.put(SandboxKind.DOCKER_ISOLATED, docker);
        runners.put(SandboxKind.DOCKER_OPEN, docker);
        // fail closed: when the backend or a role uses shared-local, no working bwrap on Linux stops the start
        org.kendar.llm.harness.sandbox.SharedLocalSandbox.forHost(layout,
                chatId -> roleSandboxOf.apply(chatId).networkGranted(), sharedLocalUsed)
                .ifPresent(r -> runners.put(SandboxKind.SHARED_LOCAL, r));
        return new RoutedSandboxExecutor(roleSandboxOf, runners, layout);
    }

    /**
     * On a shared cluster: says what still keeps workspace files on one node. A {@code local} snapshot store must be
     * a folder every node mounts; the {@code shared-local} sandbox works in the chats directory of the node that runs
     * the chat (its chats need sticky routing).
     */
    private static void warnNodeLocalWorkspaces(org.kendar.llm.web.commons.admin.SnapshotStoreSettings store,
                                                HarnessIdentity identity) {
        if (org.kendar.llm.snapshot.LocalSnapshotStore.BACKEND.equals(store.current().backend())) {
            LOG.warn("jllm.cluster is shared but the workspace snapshot store is a local folder: every node must mount "
                    + "the same folder, or choose the s3 or restic store (admin, Snapshots)");
        }
        if (identity.usesSharedLocal()) {
            LOG.warn("jllm.cluster is shared and a role uses the shared-local sandbox: its files are in the chats "
                    + "directory of one node, so its chats need sticky routing; the docker sandboxes keep no files on a node");
        }
    }

    /** Topic of {@link #tellNodes}: the payload is the user id. */
    static final String USER_SIGNAL = "sandbox.user";
    /** Topic of a docker host recovered as lost: the payload is its endpoint; the other nodes forget its containers. */
    public static final String HOST_SIGNAL = "sandbox.host-lost";

    /**
     * The other nodes drop their connections to the user's containers. A signal that cannot be sent is logged: the
     * containers are already stopped or gone, so the other nodes' next call to one fails and connects again.
     */
    private static void tellNodes(org.kendar.llm.cluster.Cluster cluster, String userId) {
        if (cluster == null || !cluster.shared()) return;
        try {
            cluster.signals().publish(USER_SIGNAL, userId);
        } catch (RuntimeException e) { // boundary: the Docker part is done; the other nodes reconnect on failure
            LOG.warn("The other nodes were not told about the containers of user {}: {}", userId, e.getMessage());
        }
    }

    /**
     * What a role and its user decide for a container: profile, scope and network, the limits and clean-up policy of
     * the role's {@code sandbox} key over the configured defaults, and the docker host of the user.
     */
    static org.kendar.llm.harness.sandbox.SandboxPolicy policyOf(HarnessConfig config,
                                                                 org.kendar.llm.harness.identity.RoleSandbox rs,
                                                                 String userId, HarnessIdentity identity) {
        var limits = rs.limits();
        var cleanup = rs.cleanup() == null ? null : rs.cleanup().over(config.sandbox().docker().cleanup());
        var host = userId == null ? null : identity.dockerHosts().apply(userId);
        return new org.kendar.llm.harness.sandbox.SandboxPolicy(rs.profile(), rs.scope(),
                limits == null ? null : limits.memory(), limits == null ? null : limits.cpus(),
                limits == null ? null : limits.pidsLimit(), rs.network(), host, cleanup, identity.sandboxImages().apply(rs));
    }

    /**
     * Whether a missing or broken bwrap (or a non-Linux host, which has none) stops the start: the shared-local sandbox is used (backend or a role) and
     * {@code jllm.web.allow-missing-bwrap} is not true.
     */
    static boolean sharedLocalRequired(JllmProperties p, boolean backend, boolean anyRole) {
        return (backend || anyRole) && !p.allowMissingBwrap();
    }

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(HarnessFactory.class);

    /**
     * The settings with {@code files.externalLinks} forced to {@code none}: the web host never follows a link out of the
     * project, whatever the settings say. One WARN when the key names another value, which is ignored.
     */
    public static HarnessSettings withoutExternalLinks(HarnessSettings settings) {
        var f = settings.files();
        if (f != null && f.externalLinks() != null && f.externalLinks() != ExternalLinks.NONE) {
            LOG.warn("files.externalLinks={} is ignored: the web host never follows a link that leaves the project "
                    + "directory (it always uses none)", f.externalLinks().settingValue());
        }
        return settings.toBuilder().externalLinks(ExternalLinks.NONE).build();
    }

    /**
     * The settings without the stdio MCP servers: the web host never starts one. A stdio server is a child process of
     * the JVM, running on the host as the server's user outside any sandbox, and shared by every user with no identity
     * on its calls. One WARN per server dropped; streamable-HTTP servers are kept.
     */
    public static HarnessSettings withoutStdioMcpServers(HarnessSettings settings) {
        var servers = settings.mcpServers();
        if (servers == null || servers.stream().noneMatch(org.kendar.llm.harness.settings.McpServerSettings::isStdio)) {
            return settings;
        }
        var kept = new java.util.ArrayList<org.kendar.llm.harness.settings.McpServerSettings>();
        for (var m : servers) {
            if (m.isStdio()) {
                LOG.warn("MCP server '{}' is ignored: the web host does not start stdio MCP servers (they would run on "
                        + "the host as the server's user, shared by every user); use a streamable-HTTP server", m.name());
            } else {
                kept.add(m);
            }
        }
        return settings.toBuilder().mcpServers(java.util.List.copyOf(kept)).build();
    }

    /**
     * The web host serves untrusted users: unless the {@code js} plugin entry names a {@code policy}, its isolated
     * profile uses the {@code untrusted} sandbox policy. Does nothing when the plugin is not listed and enabled.
     */
    public static HarnessSettings withUntrustedScriptPolicy(HarnessSettings settings) {
        var plugins = settings.plugins();
        var js = plugins == null ? null : plugins.get("js");
        if (js == null || !js.path("enabled").asBoolean(false) || js.path("settings").has("policy")) return settings;
        var policy = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode().put("policy", "untrusted");
        return settings.withPlugin("js", null, policy);
    }

    /**
     * Loads the web plugins listed and enabled in the {@code plugins} the harness started with. Built
     * after the harness, whose plugins they may need.
     */
    public static org.kendar.llm.harness.plugin.WebPluginHost webPluginHost(AgentHarness harness, JllmProperties p) {
        var storages = harness.services().lookup(org.kendar.llm.harness.plugin.PluginStorages.class).orElseThrow();
        var listed = harness.services().lookup(org.kendar.llm.harness.plugin.PluginsSettings.class)
                .map(org.kendar.llm.harness.plugin.PluginsSettings::plugins).orElse(null);
        var host = new org.kendar.llm.harness.plugin.WebPluginHost(harness.services(), storages, listed);
        String dir = JllmProperties.blankToNull(p.pluginDir());
        Path pluginDir = dir != null ? Path.of(dir)
                : java.nio.file.Files.isDirectory(Path.of("plugins")) ? Path.of("plugins") : null;
        host.load(org.kendar.llm.harness.plugin.WebPluginHost.discover(pluginDir));
        host.warnings().forEach(w -> org.slf4j.LoggerFactory.getLogger(
                org.kendar.llm.harness.plugin.WebPluginHost.class).warn(w));
        return host;
    }

    /**
     * At startup and then periodically, with the container runner: the sweep of every docker host (the main one and
     * the {@code web.dockerHosts} allowlist), each run by one leader node of the cluster. Removes the web sandbox
     * containers whose chat no longer exists (left behind by a crash or a chat deleted while the application was
     * down) and, with {@code userExists}, the user containers of users that no longer exist; a container whose lease
     * a live node holds is left alone. On a shared cluster it also stops the idle containers of dead nodes. A host
     * that cannot be reached is skipped and the others go on. CLI containers are never touched.
     *
     * @param userExists whether a user id is known; null when the application has no users (the user containers are
     *                   then not swept)
     */
    public static void sweepContainers(AgentHarness harness, HarnessIdentity identity,
                                       java.util.function.Predicate<String> userExists) {
        if (!(harness.sandbox() instanceof RoutedSandboxExecutor routed)
                || !(routed.docker() instanceof org.kendar.llm.harness.sandbox.RemoteExecSandboxExecutor remote)) {
            return;
        }
        try {
            var done = remote.sweepHosts(chatId -> harness.sessions().find(chatId).isPresent(), userExists,
                    identity.allDockerHosts());
            if (!done.isEmpty()) LOG.info("Sandbox host sweep: {}", done);
        } catch (RuntimeException e) { // boundary: no docker on this host must not stop the server
            LOG.info("Sandbox host sweep skipped: {}", e.toString());
        }
    }
}
