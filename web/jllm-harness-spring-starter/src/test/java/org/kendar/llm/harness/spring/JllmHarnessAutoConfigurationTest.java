package org.kendar.llm.harness.spring;

import org.junit.jupiter.api.Test;
import org.kendar.llm.harness.AgentHarness;
import org.kendar.llm.harness.HarnessMetrics;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.kendar.llm.harness.auth.HarnessPrincipal;
import org.kendar.llm.harness.auth.UserPolicy;
import org.kendar.llm.harness.auth.UserPolicyResolver;
import org.kendar.llm.harness.hooks.HookEvent;
import org.kendar.llm.harness.hooks.HookResult;
import org.kendar.llm.harness.llm.ModelResponse;
import org.kendar.llm.harness.llm.Usage;
import org.kendar.llm.harness.run.RunRequest;
import org.kendar.llm.harness.run.RunStatus;
import org.kendar.llm.harness.llm.AnthropicSettings;
import org.kendar.llm.harness.llm.LlmSettings;
import org.kendar.llm.harness.llm.ModelClient;
import org.kendar.llm.harness.llm.ProviderNames;
import org.kendar.llm.harness.tools.HarnessTool;
import org.kendar.llm.harness.tools.SimpleTool;
import org.kendar.llm.harness.tools.ToolKind;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.mock;

class JllmHarnessAutoConfigurationTest {

    private static final String SECRET = "sk-test-SECRET-1234567890";

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(JllmHarnessAutoConfiguration.class));

    private ApplicationContextRunner withModel() {
        return runner.withBean(ModelClient.class, () -> mock(ModelClient.class));
    }

    @Test
    void defaultsGiveAHarnessAndClosePropertiesBinding() {
        withModel().run(c -> {
            assertNull(c.getStartupFailure());
            assertEquals(1, c.getBeansOfType(AgentHarness.class).size());
            HarnessProperties p = c.getBean(HarnessProperties.class);
            assertTrue(p.enabled());
            assertEquals("anthropic", p.provider());
            assertEquals(8192, p.maxTokens());
            assertFalse(p.unattended(), "safe default: approvals are asked");
            assertTrue(p.standardTools());
            assertNull(p.apiKey());
        });
    }

    @Test
    void propertiesBind() {
        withModel().withPropertyValues("jllm.harness.provider=ollama", "jllm.harness.model=m1",
                "jllm.harness.max-turns=7", "jllm.harness.unattended=true", "jllm.harness.standard-tools=false",
                "jllm.harness.system-prompt=Be brief", "jllm.harness.pricing.input=3.5").run(c -> {
            assertNull(c.getStartupFailure());
            HarnessProperties p = c.getBean(HarnessProperties.class);
            assertEquals("ollama", p.provider());
            assertEquals(7, p.maxTurns());
            assertTrue(p.unattended());
            assertFalse(p.standardTools());
            assertEquals(3.5, p.pricing().input());
        });
    }

    @Test
    void toolBeansAreRegistered() {
        withModel().withPropertyValues("jllm.harness.standard-tools=false")
                .withBean("echo", HarnessTool.class, () -> new SimpleTool("echo_tool", "Echo", SimpleTool.schema("a", "A"),
                        "Test", ToolKind.READ_ONLY, (ctx, in) -> "x"))
                .run(c -> {
                    assertNull(c.getStartupFailure());
                    assertNotNull(c.getBean(AgentHarness.class).tools().get("echo_tool"));
                });
    }

    @Test
    void metricsBeanIsUsedAndOwnBeansWin() {
        AgentHarness own = mock(AgentHarness.class);
        withModel().withBean(HarnessMetrics.class, HarnessMetrics::noop)
                .withBean("mine", AgentHarness.class, () -> own)
                .run(c -> {
                    assertNull(c.getStartupFailure());
                    assertSame(own, c.getBean(AgentHarness.class), "an own AgentHarness replaces the default");
                });
    }

    @Test
    void disabledGivesNothing() {
        withModel().withPropertyValues("jllm.harness.enabled=false").run(c -> {
            assertNull(c.getStartupFailure());
            assertEquals(0, c.getBeansOfType(AgentHarness.class).size());
            assertEquals(0, c.getBeansOfType(HarnessProperties.class).size());
        });
    }

    @Test
    void keyedProviderWithoutKeyFailsAtStartWithoutLeaking() {
        assumeTrue(ProviderNames.envKey("anthropic") == null, "ANTHROPIC_API_KEY is set in this environment");
        runner.run(c -> {
            Throwable f = c.getStartupFailure();
            assertNotNull(f);
            String all = chain(f);
            assertTrue(all.contains("ANTHROPIC_API_KEY"), all);
        });
    }

    @Test
    void keylessProviderStartsWithoutKey() {
        runner.withPropertyValues("jllm.harness.provider=ollama").run(c -> {
            assertNull(c.getStartupFailure());
            assertNotNull(c.getBean(ModelClient.class));
            assertNotNull(c.getBean(AgentHarness.class));
        });
    }

    @Test
    void unknownProviderFailsAtStart() {
        runner.withPropertyValues("jllm.harness.provider=nope", "jllm.harness.api-key=" + SECRET).run(c -> {
            Throwable f = c.getStartupFailure();
            assertNotNull(f);
            assertFalse(chain(f).contains(SECRET), "the key must not appear in the failure");
        });
    }

    @Test
    void invalidLimitsFailAtStart() {
        withModel().withPropertyValues("jllm.harness.max-turns=-1").run(c -> assertNotNull(c.getStartupFailure()));
        withModel().withPropertyValues("jllm.harness.max-tokens=0").run(c -> assertNotNull(c.getStartupFailure()));
    }

    @Test
    void apiKeyIsRedactedEverywhereItCouldBePrinted() {
        runner.withPropertyValues("jllm.harness.provider=openai", "jllm.harness.api-key=" + SECRET).run(c -> {
            assertNull(c.getStartupFailure());
            HarnessProperties p = c.getBean(HarnessProperties.class);
            assertEquals(SECRET, p.apiKey());
            assertFalse(p.toString().contains(SECRET));
            assertTrue(p.toString().contains("<redacted>"));
            assertFalse(c.getBean(ModelClient.class).toString().contains(SECRET));
        });
        assertFalse(new LlmSettings("openai", "u", SECRET, "m", 1, 1, 1, true, false, false).toString().contains(SECRET));
        assertFalse(AnthropicSettings.defaults(SECRET).toString().contains(SECRET));
    }

    private static String chain(Throwable t) {
        StringBuilder sb = new StringBuilder();
        for (; t != null; t = t.getCause()) sb.append(t).append('\n');
        return sb.toString();
    }

    /** A model that answers every request with the text "hi". */
    private static ModelClient sayingHi() {
        return new ModelClient() {
            @Override
            public ModelResponse complete(org.kendar.llm.harness.llm.ModelRequest request) {
                var content = JsonNodeFactory.instance.arrayNode();
                content.addObject().put("type", "text").put("text", "hi");
                return new ModelResponse(content, "end_turn", new Usage(1, 1, 0, 0));
            }

            @Override
            public String simpleComplete(String system, String user, int maxTokens) {
                return "hi";
            }
        };
    }

    @Test
    void hookRegistrationBeansRunOnTheirEventInOrderAndABareHookIsNotRegistered() {
        var seen = new CopyOnWriteArrayList<String>();
        runner.withBean(ModelClient.class, JllmHarnessAutoConfigurationTest::sayingHi)
                .withPropertyValues("jllm.harness.standard-tools=false")
                .withBean("first", HarnessHookRegistration.class, () -> new HarnessHookRegistration(HookEvent.PRE_AGENT,
                        ctx -> {
                            seen.add("first");
                            return HookResult.allow();
                        }))
                .withBean("second", HarnessHookRegistration.class, () -> new HarnessHookRegistration(HookEvent.PRE_AGENT,
                        ctx -> {
                            seen.add("second");
                            return HookResult.allow();
                        }))
                .withBean("onOtherEvent", HarnessHookRegistration.class, () -> new HarnessHookRegistration(
                        HookEvent.POST_TOOL, ctx -> {
                            seen.add("other");
                            return HookResult.allow();
                        }))
                .withBean("bare", org.kendar.llm.harness.hooks.Hook.class, () -> ctx -> {
                    seen.add("bare");
                    return HookResult.allow();
                })
                .run(c -> {
                    assertNull(c.getStartupFailure());
                    var r = c.getBean(AgentHarness.class).execute(RunRequest.of("ann", null, "go", null,
                            Duration.ofSeconds(30)));
                    assertEquals(RunStatus.OK, r.status());
                    assertEquals(java.util.List.of("first", "second"), seen);
                });
    }

    @Test
    void thePrincipalDirectoryBeanResolvesTheUserOfARun() {
        var roles = new CopyOnWriteArrayList<Set<String>>();
        UserPolicyResolver policies = principal -> {
            roles.add(principal.roles());
            return UserPolicy.ALL;
        };
        runner.withBean(ModelClient.class, JllmHarnessAutoConfigurationTest::sayingHi)
                .withPropertyValues("jllm.harness.standard-tools=false")
                .withBean(UserPolicyResolver.class, () -> policies)
                .withBean(HarnessPrincipalDirectory.class, () -> id -> new HarnessPrincipal(id, Set.of("analyst"), Map.of()))
                .run(c -> {
                    assertNull(c.getStartupFailure());
                    var r = c.getBean(AgentHarness.class).execute(RunRequest.of("ann", null, "go", null,
                            Duration.ofSeconds(30)));
                    assertEquals(RunStatus.OK, r.status());
                    assertTrue(roles.stream().anyMatch(rs -> rs.contains("analyst")), roles.toString());
                });
    }
}
