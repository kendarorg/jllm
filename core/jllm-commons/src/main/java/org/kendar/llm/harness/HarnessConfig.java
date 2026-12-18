package org.kendar.llm.harness;

import org.kendar.llm.harness.context.ContextStrategyKind;
import org.kendar.llm.harness.tools.ExternalLinks;

import java.util.List;
import java.util.Set;

/** Plain configuration of the harness. Every field has a default in {@link #defaults()}. */
public record HarnessConfig(String agentId, int maxTurns, int maxTokens, boolean parallelToolUse,
                            boolean serializeRuns, int toolBatchThreshold, int approvalTimeoutSeconds,
                            int contextBudgetTokens, int keepRecentTurns, Set<String> coreGroups,
                            Sandbox sandbox, Web web, Compaction compaction, Output output,
                            ContextStrategyKind contextStrategy, Mnemonic mnemonic, boolean useContextStack,
                            Loop loop, ExternalLinks externalLinks) {

    /** @param localDirSandboxAllowed allow falling back to the shared-local sandbox when docker is unavailable (default false) */
    public record Sandbox(String baseDir, int timeoutSeconds, boolean localDirSandboxAllowed, Docker docker) {
        public static Sandbox defaults() {
            return new Sandbox(System.getProperty("java.io.tmpdir") + "/agent-harness", 120, false, Docker.defaults());
        }
    }

    /**
     * Settings of the container runner ({@code sandbox.backend=docker}): one long-running container with an exec
     * daemon, see docs/guides/sandbox.md.
     *
     * @param network {@code hardened} profile only: {@code none} (default: no network at all) or {@code default}
     *                (docker's default network, an explicit grant); the {@code standard} profile always uses docker's
     *                default network
     * @param remote  the docker daemon is not on this machine. Nothing can be bind-mounted, so the
     *                workspace is uploaded to the container when it is created and downloaded back as a backup
     * @param remoteHost address at which this machine reaches the ports published by the remote docker host; blank:
     *                taken from {@code DOCKER_HOST}. A {@code https://} prefix makes the daemon traffic TLS
     * @param allowInsecure remote daemon: accept plain http to a non-loopback host (token and commands travel in
     *                cleartext); false (default) refuses it, and a remote daemon is then served over TLS
     * @param trustStore path of a PKCS12/JKS truststore for https daemon URLs; blank: the JDK default trust store
     * @param trustStorePassword password of {@code trustStore}; blank: empty password
     * @param profile {@code standard} (default) or {@code hardened}: hardened has no network by default (see
     *                {@code network}) and is meant for temporary users
     * @param scope   {@code chat} (default: one container per chat) or {@code user} (one container per user, one
     *                work dir per chat inside it)
     * @param cleanup what happens to idle containers
     * @param tlsCert path (on the docker host) of an operator-supplied certificate the daemon serves instead of a
     *                generated one; blank: the daemon generates a self-signed one that jllm pins by fingerprint
     * @param tlsKey  path (on the docker host) of the private key of {@code tlsCert}
     * @param bindAddress single IP the docker host publishes the daemon port on; blank: {@code 0.0.0.0} for a remote
     *                host, {@code 127.0.0.1} for a local one
      * @param allowedClients CIDRs the daemon accepts connections from, checked before the TLS handshake; empty: all
      * @param seccompProfile path of a seccomp profile JSON file passed as {@code --security-opt seccomp=<path>};
      *                empty: Docker's built-in default profile. Not validated beyond trimming — the file must exist
      *                wherever the container is created, which may be a remote Docker host jllm cannot inspect
      * @param apparmorProfile name of an AppArmor profile already loaded on the Docker host's kernel (via
      *                {@code apparmor_parser}), passed as {@code --security-opt apparmor=<name>}; empty: no profile.
      *                Validated to letters, digits, {@code _}, {@code .} and {@code -} only
      */
    public record Docker(String binary, String image, String memory, String cpus, int pidsLimit, String user,
                         String network, boolean remote, String remoteHost,
                         boolean allowInsecure, String trustStore, String trustStorePassword,
                         String profile, String scope, Cleanup cleanup,
                         String tlsCert, String tlsKey, String bindAddress, List<String> allowedClients,
                         String runtime, String seccompProfile, String apparmorProfile) {

        /** The image of the containers unless a role or setting names another: pinned by digest, never a floating tag. */
        public static final String DEFAULT_IMAGE =
                "python:3.12-slim@sha256:5b5fe805d367f8f5a359ded6ab2652b7f9a206453ee6ee789c0045ba6ec15016";

        /** The defaults; the only way to build a Docker besides {@link #toBuilder()}. */
        public static Docker defaults() {
            return new Docker("docker", DEFAULT_IMAGE, "512m", "1.0", 256, "1000:1000", "none", false, "", false,
                    "", "", "standard", "chat", Cleanup.defaults(), "", "", "", List.of(), "", "", "");
        }

        /** A builder starting from the defaults. */
        public static Builder builder() {
            return defaults().toBuilder();
        }

        /** A builder starting from this value: set only the fields that change. */
        public Builder toBuilder() {
            Builder b = new Builder();
            b.binary = binary;
            b.image = image;
            b.memory = memory;
            b.cpus = cpus;
            b.pidsLimit = pidsLimit;
            b.user = user;
            b.network = network;
            b.remote = remote;
            b.remoteHost = remoteHost;
            b.allowInsecure = allowInsecure;
            b.trustStore = trustStore;
            b.trustStorePassword = trustStorePassword;
            b.profile = profile;
            b.scope = scope;
            b.cleanup = cleanup;
            b.tlsCert = tlsCert;
            b.tlsKey = tlsKey;
            b.bindAddress = bindAddress;
            b.allowedClients = allowedClients;
            b.runtime = runtime;
            b.seccompProfile = seccompProfile;
            b.apparmorProfile = apparmorProfile;
            return b;
        }

        /** Mutable builder; the sole place that calls the canonical constructor. */
        public static final class Builder {
            private String binary;
            private String image;
            private String memory;
            private String cpus;
            private int pidsLimit;
            private String user;
            private String network;
            private boolean remote;
            private String remoteHost;
            private boolean allowInsecure;
            private String trustStore;
            private String trustStorePassword;
            private String profile;
            private String scope;
            private Cleanup cleanup;
            private String tlsCert;
            private String tlsKey;
            private String bindAddress;
            private List<String> allowedClients;
            private String runtime;
            private String seccompProfile;
            private String apparmorProfile;

            public Builder binary(String v) {
                this.binary = v;
                return this;
            }

            public Builder image(String v) {
                this.image = v;
                return this;
            }

            public Builder memory(String v) {
                this.memory = v;
                return this;
            }

            public Builder cpus(String v) {
                this.cpus = v;
                return this;
            }

            public Builder pidsLimit(int v) {
                this.pidsLimit = v;
                return this;
            }

            public Builder user(String v) {
                this.user = v;
                return this;
            }

            public Builder network(String v) {
                this.network = v;
                return this;
            }

            public Builder remote(boolean v) {
                this.remote = v;
                return this;
            }

            public Builder remoteHost(String v) {
                this.remoteHost = v;
                return this;
            }

            public Builder allowInsecure(boolean v) {
                this.allowInsecure = v;
                return this;
            }

            public Builder trustStore(String v) {
                this.trustStore = v;
                return this;
            }

            public Builder trustStorePassword(String v) {
                this.trustStorePassword = v;
                return this;
            }

            public Builder profile(String v) {
                this.profile = v;
                return this;
            }

            public Builder scope(String v) {
                this.scope = v;
                return this;
            }

            public Builder cleanup(Cleanup v) {
                this.cleanup = v;
                return this;
            }

            public Builder tlsCert(String v) {
                this.tlsCert = v;
                return this;
            }

            public Builder tlsKey(String v) {
                this.tlsKey = v;
                return this;
            }

            public Builder bindAddress(String v) {
                this.bindAddress = v;
                return this;
            }

            public Builder allowedClients(List<String> v) {
                this.allowedClients = v;
                return this;
            }

            public Builder runtime(String v) {
                this.runtime = v;
                return this;
            }

            public Builder seccompProfile(String v) {
                this.seccompProfile = v;
                return this;
            }

            public Builder apparmorProfile(String v) {
                this.apparmorProfile = v;
                return this;
            }

            public Docker build() {
                return new Docker(binary, image, memory, cpus, pidsLimit, user, network, remote, remoteHost, allowInsecure, trustStore, trustStorePassword, profile, scope, cleanup, tlsCert, tlsKey, bindAddress, allowedClients, runtime, seccompProfile, apparmorProfile);
            }
        }

        /** True for the hardened profile. */
        public boolean hardened() {
            return "hardened".equalsIgnoreCase(profile);
        }

        /** True when one container serves all the chats of a user. */
        public boolean userScope() {
            return "user".equalsIgnoreCase(scope);
        }
    }

    /**
     * What the sweep does with a container nobody used for a while.
     *
     * @param idleMinutes       inactivity after which {@code action} applies; 0 = never
     * @param action            {@code stop}, {@code backup-remove} (back the workspace up and commit an image, then
     *                          remove the container; both are restored on next use) or {@code remove}
     * @param retentionDays     days a backup (tarball and image) is kept; 0 = forever
     * @param maxWorkspaceBytes largest workspace (volume) allowed, default {@link #DEFAULT_MAX_WORKSPACE_BYTES}; 0 = no
     *                          limit on the workspace, but a backup download is still capped at that default. Checked at
     *                          backup and by the sweep
     * @param maxImageBytes     largest {@code docker commit} image kept, default {@link #DEFAULT_MAX_IMAGE_BYTES}; 0 = no
     *                          limit. Over the cap the image is dropped and only the workspace zip is kept
     * @param keepImages        backup images kept besides the newest one (each backup commits a new image); default 0:
     *                          an older image goes as soon as a newer backup is recorded
     */
    public record Cleanup(int idleMinutes, String action, int retentionDays, long maxWorkspaceBytes,
                          long maxImageBytes, int keepImages) {
        /** 1 GiB. */
        public static final long DEFAULT_MAX_WORKSPACE_BYTES = 1024L * 1024 * 1024;
        /** 2 GiB. */
        public static final long DEFAULT_MAX_IMAGE_BYTES = 2L * 1024 * 1024 * 1024;

        public static Cleanup defaults() {
            return new Cleanup(0, "stop", 0, DEFAULT_MAX_WORKSPACE_BYTES, DEFAULT_MAX_IMAGE_BYTES, 0);
        }
    }

    /** @param downloadMaxBytes largest file {@code web_download} accepts */
    public record Web(String searchProvider, String searchApiKey, int fetchMaxChars, long downloadMaxBytes) {
        public Web(String searchProvider, String searchApiKey, int fetchMaxChars) {
            this(searchProvider, searchApiKey, fetchMaxChars, 100_000_000L);
        }

        public static Web defaults() {
            return new Web("brave", "", 40_000, 100_000_000L);
        }
    }

    /**
     * @param auto       compact when the prompt nears the ceiling, and on a too-long rejection; off = only /compact
     * @param keepTokens newest tokens of the conversation that stay verbatim next to the summary
     * @param buffer     tokens kept free below the context window; null = max(15% of the window, 16k)
     * @param deferOnThinkingOverflow Anthropic: never compact while the turn in progress holds thinking blocks (their
     *                   signatures break when history is rewritten). false (default) = compact anyway and switch
     *                   thinking off for the rest of that turn; true keeps thinking but the prompt may exceed the
     *                   budget until the turn ends, which can cost more
     */
    public record Compaction(boolean auto, int keepTokens, Integer buffer, boolean deferOnThinkingOverflow) {
        public Compaction(boolean auto, int keepTokens, Integer buffer) {
            this(auto, keepTokens, buffer, false);
        }

        public static Compaction defaults() {
            return new Compaction(true, 15_000, null, false);
        }

        /** Prompt size at which compaction starts for a context window of {@code window} tokens. */
        public long ceiling(long window) {
            if (buffer != null && buffer > 0 && buffer < window) return window - buffer;
            long reserve = Math.round(window * 0.15);
            if (window >= 32_000) reserve = Math.max(reserve, 16_000);
            return window - reserve;
        }
    }

    /**
     * @param toolMaxChars  tool output kept in the context; the rest is cut with a "[truncated N chars]" note
     * @param eventMaxChars tool output carried by the {@code tool_result} event sent to the front end
     * @param validation    check of tool-call arguments against the tool schema: {@code off}, {@code lenient}
     *                      (default: repairs "5" for 5 and the like) or {@code strict}; {@code /validation} overrides it per chat
     * @param taintDocuments the text a document reader extracted ({@code read_file} on a pdf, docx...) taints the chat
     *                      like outside content (default false)
     */
    public record Output(int toolMaxChars, int eventMaxChars, String sanitize, boolean taintGating,
                         java.util.List<String> extraPatterns, String validation, boolean taintDocuments) {
        public Output {
            if (sanitize == null || sanitize.isBlank()) sanitize = "wrap";
            extraPatterns = extraPatterns == null ? java.util.List.of() : java.util.List.copyOf(extraPatterns);
            if (validation == null || validation.isBlank()) validation = "lenient";
        }

        public Output(int toolMaxChars, int eventMaxChars, String sanitize, boolean taintGating,
                      java.util.List<String> extraPatterns) {
            this(toolMaxChars, eventMaxChars, sanitize, taintGating, extraPatterns, "lenient", false);
        }

        public Output(int toolMaxChars, int eventMaxChars) {
            this(toolMaxChars, eventMaxChars, "wrap", true, java.util.List.of(), "lenient", false);
        }

        public static Output defaults() {
            return new Output(30_000, 2_000);
        }
    }

    /**
     * Settings of the mnemonic context strategy. Sizes in tokens; null = derived from the compaction ceiling
     * ({@link Compaction#ceiling}) of the context window.
     *
     * @param maskTrigger      prompt size that starts a masking batch; null = 60% of the ceiling
     * @param maskTarget       a batch masks the oldest content until the prompt is this small; null = 30% of the ceiling
     * @param minBatchTokens   a batch is committed only if it frees at least this much; null = 20% of the ceiling
     * @param minMaskTokens    smaller items are never masked
     * @param keepRecentTokens newest tokens never masked; null = {@code compaction.keepTokens}
     * @param minAgeTurns      content younger than this many assistant turns is never masked
     * @param tailMaxTokens    verbatim tail kept by a segment switch; null = 25% of the window
     * @param notesMaxTokens   size of the handoff notes written at a segment switch
     * @param indexMaxTokens   size of the recall-id index added after the handoff notes
     * @param recallMaxChars   characters returned by one {@code history_recall} call
     * @param dropOldThinking  drop reasoning blocks of earlier user turns while masking
     */
    public record Mnemonic(Integer maskTrigger, Integer maskTarget, Integer minBatchTokens, int minMaskTokens,
                           Integer keepRecentTokens, int minAgeTurns, Integer tailMaxTokens, int notesMaxTokens,
                           int indexMaxTokens, int recallMaxChars, boolean dropOldThinking) {
        public static Mnemonic defaults() {
            return new Mnemonic(null, null, null, 300, null, 2, null, 2000, 1500, 12_000, true);
        }

        public long trigger(long ceiling) {
            return maskTrigger != null ? maskTrigger : Math.round(ceiling * 0.6);
        }

        public long target(long ceiling) {
            return maskTarget != null ? maskTarget : Math.round(ceiling * 0.3);
        }

        public long minBatch(long ceiling) {
            return minBatchTokens != null ? minBatchTokens : Math.round(ceiling * 0.2);
        }

        public long keepRecent(Compaction compaction) {
            return keepRecentTokens != null ? keepRecentTokens : compaction.keepTokens();
        }

        public long tailMax(long window) {
            return tailMaxTokens != null ? tailMaxTokens : Math.round(window * 0.25);
        }
    }

    public HarnessConfig {
        coreGroups = Set.copyOf(coreGroups);
        if (contextStrategy == null) contextStrategy = ContextStrategyKind.COMPACTION;
        if (mnemonic == null) mnemonic = Mnemonic.defaults();
        if (loop == null) loop = Loop.defaults();
        if (externalLinks == null) externalLinks = ExternalLinks.DEFAULT;
    }

    public static HarnessConfig defaults() {
        return new HarnessConfig("agent", 40, 8192, true, true, 12, 600, 100_000, 6,
                Set.of("Files", "Shell"), Sandbox.defaults(), Web.defaults(), Compaction.defaults(), Output.defaults(),
                ContextStrategyKind.COMPACTION, Mnemonic.defaults(), true, Loop.defaults(), ExternalLinks.DEFAULT);
    }

    public HarnessConfig withAgentId(String v) {
        return new HarnessConfig(v, maxTurns, maxTokens, parallelToolUse, serializeRuns, toolBatchThreshold,
                approvalTimeoutSeconds, contextBudgetTokens, keepRecentTurns, coreGroups, sandbox, web, compaction, output, contextStrategy, mnemonic, useContextStack, loop, externalLinks);
    }

    public HarnessConfig withMaxTurns(int v) {
        return new HarnessConfig(agentId, v, maxTokens, parallelToolUse, serializeRuns, toolBatchThreshold,
                approvalTimeoutSeconds, contextBudgetTokens, keepRecentTurns, coreGroups, sandbox, web, compaction, output, contextStrategy, mnemonic, useContextStack, loop, externalLinks);
    }

    public HarnessConfig withMaxTokens(int v) {
        return new HarnessConfig(agentId, maxTurns, v, parallelToolUse, serializeRuns, toolBatchThreshold,
                approvalTimeoutSeconds, contextBudgetTokens, keepRecentTurns, coreGroups, sandbox, web, compaction, output, contextStrategy, mnemonic, useContextStack, loop, externalLinks);
    }

    public HarnessConfig withToolBatchThreshold(int v) {
        return new HarnessConfig(agentId, maxTurns, maxTokens, parallelToolUse, serializeRuns, v,
                approvalTimeoutSeconds, contextBudgetTokens, keepRecentTurns, coreGroups, sandbox, web, compaction, output, contextStrategy, mnemonic, useContextStack, loop, externalLinks);
    }

    public HarnessConfig withApprovalTimeoutSeconds(int v) {
        return new HarnessConfig(agentId, maxTurns, maxTokens, parallelToolUse, serializeRuns, toolBatchThreshold,
                v, contextBudgetTokens, keepRecentTurns, coreGroups, sandbox, web, compaction, output, contextStrategy, mnemonic, useContextStack, loop, externalLinks);
    }

    public HarnessConfig withContextBudgetTokens(int v) {
        return new HarnessConfig(agentId, maxTurns, maxTokens, parallelToolUse, serializeRuns, toolBatchThreshold,
                approvalTimeoutSeconds, v, keepRecentTurns, coreGroups, sandbox, web, compaction, output, contextStrategy, mnemonic, useContextStack, loop, externalLinks);
    }

    public HarnessConfig withKeepRecentTurns(int v) {
        return new HarnessConfig(agentId, maxTurns, maxTokens, parallelToolUse, serializeRuns, toolBatchThreshold,
                approvalTimeoutSeconds, contextBudgetTokens, v, coreGroups, sandbox, web, compaction, output, contextStrategy, mnemonic, useContextStack, loop, externalLinks);
    }

    public HarnessConfig withCoreGroups(Set<String> v) {
        return new HarnessConfig(agentId, maxTurns, maxTokens, parallelToolUse, serializeRuns, toolBatchThreshold,
                approvalTimeoutSeconds, contextBudgetTokens, keepRecentTurns, v, sandbox, web, compaction, output, contextStrategy, mnemonic, useContextStack, loop, externalLinks);
    }

    public HarnessConfig withSandbox(Sandbox v) {
        return new HarnessConfig(agentId, maxTurns, maxTokens, parallelToolUse, serializeRuns, toolBatchThreshold,
                approvalTimeoutSeconds, contextBudgetTokens, keepRecentTurns, coreGroups, v, web, compaction, output, contextStrategy, mnemonic, useContextStack, loop, externalLinks);
    }

    public HarnessConfig withWeb(Web v) {
        return new HarnessConfig(agentId, maxTurns, maxTokens, parallelToolUse, serializeRuns, toolBatchThreshold,
                approvalTimeoutSeconds, contextBudgetTokens, keepRecentTurns, coreGroups, sandbox, v, compaction, output, contextStrategy, mnemonic, useContextStack, loop, externalLinks);
    }

    public HarnessConfig withSandboxBaseDir(String dir) {
        return withSandbox(new Sandbox(dir, sandbox.timeoutSeconds(), sandbox.localDirSandboxAllowed(), sandbox.docker()));
    }

    public HarnessConfig withDocker(Docker d) {
        return withSandbox(new Sandbox(sandbox.baseDir(), sandbox.timeoutSeconds(), sandbox.localDirSandboxAllowed(), d));
    }

    public HarnessConfig withDockerImage(String image) {
        return withDocker(sandbox.docker().toBuilder().image(image).build());
    }

    public HarnessConfig withDockerProfile(String profile) {
        return withDocker(sandbox.docker().toBuilder().profile(profile).build());
    }

    public HarnessConfig withDockerScope(String scope) {
        return withDocker(sandbox.docker().toBuilder().scope(scope).build());
    }

    public HarnessConfig withDockerRemote(boolean remote, String remoteHost) {
        return withDocker(sandbox.docker().toBuilder().remote(remote).remoteHost(remoteHost).build());
    }

    public HarnessConfig withSandboxTimeoutSeconds(int secs) {
        return withSandbox(new Sandbox(sandbox.baseDir(), secs, sandbox.localDirSandboxAllowed(), sandbox.docker()));
    }

    public HarnessConfig withLocalDirSandboxAllowed(boolean allowed) {
        return withSandbox(new Sandbox(sandbox.baseDir(), sandbox.timeoutSeconds(), allowed, sandbox.docker()));
    }

    public HarnessConfig withFetchMaxChars(int max) {
        return withWeb(new Web(web.searchProvider(), web.searchApiKey(), max, web.downloadMaxBytes()));
    }

    public HarnessConfig withSearchApiKey(String key) {
        return withWeb(new Web(web.searchProvider(), key, web.fetchMaxChars(), web.downloadMaxBytes()));
    }

    public HarnessConfig withDownloadMaxBytes(long max) {
        return withWeb(new Web(web.searchProvider(), web.searchApiKey(), web.fetchMaxChars(), max));
    }

    public HarnessConfig withCompaction(Compaction v) {
        return new HarnessConfig(agentId, maxTurns, maxTokens, parallelToolUse, serializeRuns, toolBatchThreshold,
                approvalTimeoutSeconds, contextBudgetTokens, keepRecentTurns, coreGroups, sandbox, web, v, output, contextStrategy, mnemonic, useContextStack, loop, externalLinks);
    }

    public HarnessConfig withOutput(Output v) {
        return new HarnessConfig(agentId, maxTurns, maxTokens, parallelToolUse, serializeRuns, toolBatchThreshold,
                approvalTimeoutSeconds, contextBudgetTokens, keepRecentTurns, coreGroups, sandbox, web, compaction, v, contextStrategy, mnemonic, useContextStack, loop, externalLinks);
    }

    public HarnessConfig withContextStrategy(ContextStrategyKind v) {
        return new HarnessConfig(agentId, maxTurns, maxTokens, parallelToolUse, serializeRuns, toolBatchThreshold,
                approvalTimeoutSeconds, contextBudgetTokens, keepRecentTurns, coreGroups, sandbox, web, compaction, output,
                v, mnemonic, useContextStack, loop, externalLinks);
    }

    /**
     * Sub-agents continue the parent's request prefix (same pinned text, system prompt and tool list, then the
     * parent's history) instead of building their own, so a prefix-caching server can reuse the parent's KV cache and
     * the parent's cache is untouched when the sub-agent returns. Their role text moves into the first message and
     * their tool restrictions apply at execution time.
     */
    public HarnessConfig withUseContextStack(boolean v) {
        return new HarnessConfig(agentId, maxTurns, maxTokens, parallelToolUse, serializeRuns, toolBatchThreshold,
                approvalTimeoutSeconds, contextBudgetTokens, keepRecentTurns, coreGroups, sandbox, web, compaction, output,
                contextStrategy, mnemonic, v, loop, externalLinks);
    }

    public HarnessConfig withMnemonic(Mnemonic v) {
        return new HarnessConfig(agentId, maxTurns, maxTokens, parallelToolUse, serializeRuns, toolBatchThreshold,
                approvalTimeoutSeconds, contextBudgetTokens, keepRecentTurns, coreGroups, sandbox, web, compaction, output,
                contextStrategy, v, useContextStack, loop, externalLinks);
    }

    /**
     * Run-loop guards.
     *
     * @param stuck  detection of an agent that repeats itself
     * @param verify re-entry after a STOP hook vetoed the stop
     * @param innerCallsPerTurn tool calls made by {@code run_js} scripts that cost one model turn of the budget; zero
     *                          or less: inner calls are not counted
     * @param planFirst the main agent must call {@code todo_write} before the first tool that changes things
     *                  (default false; needs the todo tools)
     * @param completion structured completion result of the main agent
     * @param turnExtension the model may ask for more turns (off by default)
     */
    public record Loop(Stuck stuck, Verify verify, int innerCallsPerTurn, boolean planFirst, Completion completion,
                       TurnExtension turnExtension) {
        public static final int DEFAULT_INNER_CALLS_PER_TURN = 10;

        public Loop {
            if (stuck == null) stuck = Stuck.defaults();
            if (verify == null) verify = Verify.defaults();
            if (completion == null) completion = Completion.defaults();
            if (turnExtension == null) turnExtension = TurnExtension.defaults();
        }

        public static Loop defaults() {
            return new Loop(Stuck.defaults(), Verify.defaults(), DEFAULT_INNER_CALLS_PER_TURN, false,
                    Completion.defaults(), TurnExtension.defaults());
        }
    }

    /**
     * The opt-in tool {@code request_more_turns}: when the turn budget of a run is used, the model may ask for more
     * turns, within these caps. A run started with an explicit turn budget ({@code RunRequest.maxTurns}) is fixed and
     * refuses it. A human's answer to the "continue" question is separate and not counted here.
     *
     * @param enabled              offer the tool (default false)
     * @param maxExtensions        most extensions one run may get, positive
     * @param maxTurnsPerExtension most turns one extension may add, positive; a larger request is cut to it
     */
    public record TurnExtension(boolean enabled, int maxExtensions, int maxTurnsPerExtension) {
        public static final int DEFAULT_MAX_EXTENSIONS = 3;
        public static final int DEFAULT_MAX_TURNS_PER_EXTENSION = 20;

        public TurnExtension {
            if (maxExtensions <= 0) throw new IllegalArgumentException("turnExtension.maxExtensions must be positive");
            if (maxTurnsPerExtension <= 0) {
                throw new IllegalArgumentException("turnExtension.maxTurnsPerExtension must be positive");
            }
        }

        public static TurnExtension defaults() {
            return new TurnExtension(false, DEFAULT_MAX_EXTENSIONS, DEFAULT_MAX_TURNS_PER_EXTENSION);
        }
    }

    /**
     * @param structured the main agent ends with a JSON result ({@code status} done, needs_input or error, and a
     *                   {@code summary}); a malformed one is refused (default false)
     * @param maxRetries times a malformed result is sent back before the run fails
     */
    public record Completion(boolean structured, int maxRetries) {
        public Completion {
            maxRetries = Math.max(0, maxRetries);
        }

        public static Completion defaults() {
            return new Completion(false, 2);
        }
    }

    /**
     * @param enabled           off = only the turn limit stops a looping agent
     * @param repeat            the same step (or the same failing call) this many times in a row is a loop
     * @param alternationCycles A-B-A-B alternation of two steps this many cycles is a loop
     * @param malformed         unknown tool, rejected input or cut-off call this many times in a row is a loop
     * @param polling           tools whose successful calls are not counted (a status check that returns the same
     *                          result while waiting is not a loop); a failing call still counts
     * @param wrapUp            when the run would stop as stuck, the agent first gets one more turn with tool use
     *                          off to answer with what it has
     * @param confirm           before acting on a detection, the fast model reads the last steps and may judge them
     *                          progress; without a fast model the detection stands
     */
    public record Stuck(boolean enabled, int repeat, int alternationCycles, int malformed, Set<String> polling,
                        boolean wrapUp, boolean confirm) {
        public Stuck {
            repeat = Math.max(2, repeat);
            alternationCycles = Math.max(2, alternationCycles);
            malformed = Math.max(2, malformed);
            polling = polling == null ? Set.of() : Set.copyOf(polling);
        }

        public static Stuck defaults() {
            return new Stuck(true, 3, 3, 3, Set.of(), true, false);
        }
    }

    /** @param maxReentries times a STOP hook may send the agent back to work before the run ends unverified */
    public record Verify(int maxReentries) {
        public Verify {
            maxReentries = Math.max(0, maxReentries);
        }

        public static Verify defaults() {
            return new Verify(3);
        }
    }

    /** {@code files.externalLinks}: what the file tools do with a link that leaves the work dir. */
    public HarnessConfig withExternalLinks(ExternalLinks v) {
        return new HarnessConfig(agentId, maxTurns, maxTokens, parallelToolUse, serializeRuns, toolBatchThreshold,
                approvalTimeoutSeconds, contextBudgetTokens, keepRecentTurns, coreGroups, sandbox, web, compaction, output,
                contextStrategy, mnemonic, useContextStack, loop, v);
    }

    public HarnessConfig withLoop(Loop v) {
        return new HarnessConfig(agentId, maxTurns, maxTokens, parallelToolUse, serializeRuns, toolBatchThreshold,
                approvalTimeoutSeconds, contextBudgetTokens, keepRecentTurns, coreGroups, sandbox, web, compaction, output,
                contextStrategy, mnemonic, useContextStack, v, externalLinks);
    }
}
