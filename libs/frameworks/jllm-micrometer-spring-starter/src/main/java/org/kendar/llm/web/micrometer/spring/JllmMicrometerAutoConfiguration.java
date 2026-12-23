package org.kendar.llm.web.micrometer.spring;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Metrics;
import org.kendar.llm.harness.HarnessMetrics;
import org.kendar.llm.micrometer.MicrometerPlugin;
import org.kendar.llm.micrometer.MicrometerSandboxMetrics;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;

/**
 * With this starter on the class path the harness of the web application gets the {@link MicrometerPlugin}: timers
 * and counters for model calls, tool calls and agent runs, recorded in the application's {@link MeterRegistry} bean
 * (Spring Boot Actuator's composite registry), else in {@link Metrics#globalRegistry}. {@code jllm.micrometer.enabled=false}
 * turns it off. The plugin is a {@code HarnessPlugin} bean, which {@code jllm-web-spring-starter} installs; do not also
 * list a plugin with the id {@code micrometer} in the plugin directory.
 */
@AutoConfiguration(afterName = "org.springframework.boot.actuate.autoconfigure.metrics.CompositeMeterRegistryAutoConfiguration")
@ConditionalOnClass({MeterRegistry.class, MicrometerPlugin.class})
@ConditionalOnProperty(name = "jllm.micrometer.enabled", havingValue = "true", matchIfMissing = true)
public class JllmMicrometerAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean(MicrometerPlugin.class)
    public MicrometerPlugin jllmMicrometerPlugin(ObjectProvider<MeterRegistry> registry) {
        return new MicrometerPlugin(registry.getIfUnique(() -> Metrics.globalRegistry));
    }

    /** The sandbox counters and container gauge; an application {@link HarnessMetrics} bean replaces it. */
    @Bean
    @ConditionalOnMissingBean(HarnessMetrics.class)
    public MicrometerSandboxMetrics jllmSandboxMetrics(ObjectProvider<MeterRegistry> registry) {
        return new MicrometerSandboxMetrics(registry.getIfUnique(() -> Metrics.globalRegistry));
    }
}
