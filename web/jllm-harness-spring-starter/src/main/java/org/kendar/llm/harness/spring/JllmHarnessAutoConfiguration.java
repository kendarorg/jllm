package org.kendar.llm.harness.spring;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.kendar.llm.harness.AgentHarness;
import org.kendar.llm.harness.AgentHarnessBuilder;
import org.kendar.llm.harness.HarnessConfig;
import org.kendar.llm.harness.HarnessMetrics;
import org.kendar.llm.harness.HarnessPricing;
import org.kendar.llm.harness.auth.CredentialResolver;
import org.kendar.llm.harness.auth.TokenStore;
import org.kendar.llm.harness.auth.UserPolicyResolver;
import org.kendar.llm.harness.llm.ModelClient;
import org.kendar.llm.harness.llm.ModelClientFactory;
import org.kendar.llm.harness.llm.ProviderNames;
import org.kendar.llm.harness.permission.ToolApprovalPolicy;
import org.kendar.llm.harness.plugin.HarnessPlugin;
import org.kendar.llm.harness.sandbox.SandboxExecutor;
import org.kendar.llm.harness.session.ChatSessionStore;
import org.kendar.llm.harness.session.SubAgentRunLog;
import org.kendar.llm.harness.state.StateStore;
import org.kendar.llm.harness.tools.HarnessTool;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

import java.util.Locale;
import java.util.Set;

/**
 * The agent harness as Spring beans, without the web layer: a {@link ModelClient} for {@code jllm.harness.provider}
 * and an {@link AgentHarness} that picks up, when present in the context, every {@link HarnessTool}, every
 * {@link HarnessPlugin}, and the beans {@link HarnessMetrics}, {@link ToolApprovalPolicy}, {@link ChatSessionStore},
 * {@link SubAgentRunLog}, {@link StateStore}, {@link SandboxExecutor}, {@link CredentialResolver}, {@link TokenStore},
 * {@link UserPolicyResolver} and {@link HarnessPrincipalDirectory}; every {@link HarnessHookRegistration} becomes a hook
 * on its event. Every bean is replaceable (a bean of the application wins). Without further beans the
 * chats are kept in memory and a tool that is not read-only asks for approval. Settings: {@link HarnessProperties}.
 * <p>
 * It stands back when the application already has an {@link AgentHarness} bean (for example the one of
 * {@code jllm-web-spring-starter}); {@code jllm.harness.enabled=false} turns it off.
 */
@AutoConfiguration(afterName = {"org.kendar.llm.web.spring.JllmWebAutoConfiguration",
        "org.kendar.llm.web.sql.spring.JllmSqlAutoConfiguration",
        "org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration"})
@ConditionalOnProperty(name = "jllm.harness.enabled", havingValue = "true", matchIfMissing = true)
@EnableConfigurationProperties(HarnessProperties.class)
public class JllmHarnessAutoConfiguration {

    /** Providers that run without an API key. */
    private static final Set<String> KEYLESS = Set.of("llamacpp", "ollama");

    /**
     * The model client. A missing key stops the start here, naming the property and the environment variable (never a
     * value), instead of failing at the first user message.
     */
    @Bean
    @ConditionalOnMissingBean(ModelClient.class)
    public ModelClient jllmModelClient(HarnessProperties p, ObjectProvider<ObjectMapper> mapper) {
        String provider = p.provider() == null ? "" : p.provider().trim().toLowerCase(Locale.ROOT);
        if (provider.isEmpty()) provider = "anthropic";
        if (!KEYLESS.contains(provider) && blank(p.apiKey()) && blank(ProviderNames.envKey(provider))) {
            throw new IllegalStateException("No API key for provider '" + provider + "': set the environment variable "
                    + provider.toUpperCase(Locale.ROOT) + "_API_KEY (or jllm.harness.api-key)");
        }
        return ModelClientFactory.create(provider, p.apiKey(), p.baseUrl(), p.model(), p.maxTokens(),
                mapper.getIfAvailable(ObjectMapper::new));
    }

    @Bean
    @ConditionalOnMissingBean(HarnessPricing.class)
    public HarnessPricing jllmHarnessPricing(HarnessProperties p) {
        var pr = p.pricing();
        return new HarnessPricing(pr.input(), pr.output(), pr.cacheRead(), pr.cacheWrite());
    }

    /** Closed with the context: stops the MCP processes and the sandbox containers. */
    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(AgentHarness.class)
    public AgentHarness agentHarness(HarnessProperties p, ModelClient modelClient, HarnessPricing pricing,
                                     ObjectProvider<ObjectMapper> mapper,
                                     ObjectProvider<HarnessTool> tools,
                                     ObjectProvider<HarnessPlugin> plugins,
                                     ObjectProvider<HarnessMetrics> metrics,
                                     ObjectProvider<ToolApprovalPolicy> approval,
                                     ObjectProvider<ChatSessionStore> sessionStore,
                                     ObjectProvider<SubAgentRunLog> subAgentRunLog,
                                     ObjectProvider<StateStore> stateStore,
                                     ObjectProvider<SandboxExecutor> sandbox,
                                     ObjectProvider<CredentialResolver> credentials,
                                     ObjectProvider<TokenStore> tokenStore,
                                     ObjectProvider<UserPolicyResolver> userPolicies,
                                     ObjectProvider<HarnessPrincipalDirectory> principals,
                                     ObjectProvider<HarnessHookRegistration> hooks) {
        HarnessConfig config = HarnessConfig.defaults();
        if (p.maxTurns() > 0) config = config.withMaxTurns(p.maxTurns());
        AgentHarnessBuilder b = new AgentHarnessBuilder()
                .modelClient(modelClient)
                .objectMapper(mapper.getIfAvailable(ObjectMapper::new))
                .config(config)
                .pricing(pricing)
                .unattended(p.unattended())
                .tools(tools.orderedStream().toList())
                .approvalPolicy(approval.getIfAvailable(ToolApprovalPolicy::byKind))
                .metrics(metrics.getIfAvailable(HarnessMetrics::noop));
        if (!p.standardTools()) b.withoutStandardTools();
        if (!blank(p.systemPrompt())) b.systemPrompt(p.systemPrompt());
        if (p.settingsFile() != null) b.settings(p.settingsFile());
        plugins.orderedStream().forEach(b::plugin);
        var sessions = sessionStore.getIfAvailable();
        if (sessions != null) b.sessionStore(sessions);
        var runLog = subAgentRunLog.getIfAvailable();
        if (runLog != null) b.subAgentRunLog(runLog);
        var state = stateStore.getIfAvailable();
        if (state != null) b.stateStore(state);
        var box = sandbox.getIfAvailable();
        if (box != null) b.sandbox(box);
        var cred = credentials.getIfAvailable();
        if (cred != null) b.credentialResolver(cred);
        var tokens = tokenStore.getIfAvailable();
        if (tokens != null) b.tokenStore(tokens);
        var policies = userPolicies.getIfAvailable();
        if (policies != null) b.userPolicyResolver(policies);
        var directory = principals.getIfAvailable();
        if (directory != null) b.principalDirectory(directory);
        hooks.orderedStream().forEach(h -> b.hook(h.event(), h.hook()));
        return b.build();
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}
