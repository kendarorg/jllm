package org.kendar.llm.web.otel.spring;

import io.opentelemetry.api.OpenTelemetry;
import org.kendar.llm.otel.OtelPlugin;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;

/**
 * With this starter on the class path the harness of the web application gets the {@link OtelPlugin}: spans per agent,
 * model call and tool call, written to the application's {@link OpenTelemetry} bean, else to
 * {@code GlobalOpenTelemetry} (set by the OpenTelemetry Java agent or an SDK registered globally; without any SDK the
 * spans are no-ops). {@code jllm.otel.enabled=false} turns it off. The plugin is a {@code HarnessPlugin} bean, which
 * {@code jllm-web-spring-starter} installs; do not also list a plugin with the id {@code otel} in the plugin directory.
 */
@AutoConfiguration
@ConditionalOnClass({OpenTelemetry.class, OtelPlugin.class})
@ConditionalOnProperty(name = "jllm.otel.enabled", havingValue = "true", matchIfMissing = true)
public class JllmOtelAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean(OtelPlugin.class)
    public OtelPlugin jllmOtelPlugin(ObjectProvider<OpenTelemetry> openTelemetry) {
        return new OtelPlugin(openTelemetry.getIfUnique());
    }
}
