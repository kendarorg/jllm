package org.kendar.llm.workflows;

import org.kendar.llm.cluster.Cluster;
import org.kendar.llm.cluster.ClusterUnavailableException;
import org.kendar.llm.harness.plugin.ServiceRegistry;

import java.time.Duration;

/**
 * {@link RunNodes} over the host's {@link Cluster}, looked up at each call (the host may publish it after the plugin is
 * installed); without one, a single process.
 */
final class ClusterRunNodes implements RunNodes {
    private final ServiceRegistry services;

    ClusterRunNodes(ServiceRegistry services) {
        this.services = services;
    }

    private Cluster cluster() {
        return services.lookup(Cluster.class).orElse(null);
    }

    @Override
    public String nodeId() {
        Cluster c = cluster();
        return c == null ? SINGLE.nodeId() : c.nodeId();
    }

    @Override
    public boolean alive(String node) {
        Cluster c = cluster();
        if (c == null) return SINGLE.alive(node);
        if (!c.shared()) return false; // one node: any other node id is a former name of this process
        try {
            return c.alive(node);
        } catch (ClusterUnavailableException e) { // boundary: unsure, so the run is left to its node
            return true;
        }
    }

    @Override
    public boolean runAsLeader(String job, Duration hold, Runnable task) {
        Cluster c = cluster();
        return c == null ? SINGLE.runAsLeader(job, hold, task) : c.runAsLeader(job, hold, task);
    }
}
