package org.kendar.llm.web;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

import java.util.Map;

/**
 * Serves the OpenAPI description at {@link #PATH} (JSON) and {@code PATH.yaml}, under {@code /api} so the gate holds
 * it to signed-in users like the rest of the API. Springdoc's own default ({@code /v3/api-docs}) is outside
 * {@code /api}, hence open to anybody. Lowest precedence: {@code springdoc.api-docs.path} and
 * {@code springdoc.api-docs.enabled} set anywhere else win.
 */
public class OpenApiDefaults implements EnvironmentPostProcessor, Ordered {

    public static final String PATH = "/api/openapi";

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        environment.getPropertySources().addLast(new MapPropertySource("jllmOpenApiDefaults",
                Map.of("springdoc.api-docs.path", PATH)));
    }

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }
}
