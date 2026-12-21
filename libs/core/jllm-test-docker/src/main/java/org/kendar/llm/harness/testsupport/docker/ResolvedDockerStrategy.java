package org.kendar.llm.harness.testsupport.docker;

import org.testcontainers.dockerclient.DockerClientProviderStrategy;
import org.testcontainers.dockerclient.EnvironmentAndSystemPropertyClientProviderStrategy;
import org.testcontainers.dockerclient.InvalidConfigurationException;
import org.testcontainers.dockerclient.TransportConfig;

import java.net.URI;

/**
 * Testcontainers strategy for the endpoint {@link DockerEndpoints#resolve()} found, registered through
 * {@code META-INF/services} and ranked above every built-in strategy, so Testcontainers talks to the daemon the
 * other tests use. Needs Testcontainers on the class path (an optional dependency of this module).
 */
public final class ResolvedDockerStrategy extends DockerClientProviderStrategy {

    public static final int PRIORITY = EnvironmentAndSystemPropertyClientProviderStrategy.PRIORITY + 10;

    @Override
    public TransportConfig getTransportConfig() throws InvalidConfigurationException {
        DockerEndpoints.Endpoint e = DockerEndpoints.resolve()
                .orElseThrow(() -> new InvalidConfigurationException("No docker daemon answers: " + DockerEndpoints.describe()));
        return TransportConfig.builder().dockerHost(URI.create(e.uri())).build();
    }

    @Override
    protected boolean isApplicable() {
        return DockerEndpoints.resolve().isPresent();
    }

    /** Not remembered in {@code ~/.testcontainers.properties}: the daemon may be gone next time. */
    @Override
    protected boolean isPersistable() {
        return false;
    }

    @Override
    public String getDescription() {
        return "resolved docker endpoint " + DockerEndpoints.resolve().map(DockerEndpoints.Endpoint::uri).orElse("(none)");
    }

    @Override
    protected int getPriority() {
        return PRIORITY;
    }
}
