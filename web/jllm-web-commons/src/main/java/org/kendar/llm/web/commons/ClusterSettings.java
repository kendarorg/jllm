package org.kendar.llm.web.commons;

import org.kendar.llm.cluster.Cluster;
import org.kendar.llm.cluster.ClusterUnavailableException;
import org.kendar.llm.cluster.Subscription;
import org.kendar.llm.harness.settings.SettingsSink;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Settings changes reach every node: a change stored on one node is signalled ({@value #SIGNAL}), and every other node
 * reloads its sink, which fires its own {@code onChange} listeners (kill switches, maintenance, running providers).
 * A reload caused by a signal is not signalled again. The signal is a hint: when it is lost (backend down) the poll of
 * {@code jllm.maintenance.poll-seconds} still reloads.
 */
public final class ClusterSettings implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(ClusterSettings.class);
    /** The signal of a stored settings change. */
    public static final String SIGNAL = "settings.changed";
    private static final ThreadLocal<Boolean> FROM_SIGNAL = ThreadLocal.withInitial(() -> false);

    private final Subscription subscription;

    private ClusterSettings(Subscription subscription) {
        this.subscription = subscription;
    }

    /** Nothing bound (no settings sink). */
    public static ClusterSettings none() {
        return new ClusterSettings(() -> { });
    }

    /** Signals the changes of {@code sink} and reloads it on the changes of other nodes. */
    public static ClusterSettings bind(SettingsSink sink, Cluster cluster) {
        sink.onChange(sections -> {
            if (FROM_SIGNAL.get()) return;
            try {
                cluster.signals().publish(SIGNAL, "");
            } catch (ClusterUnavailableException e) {
                log.warn("Settings change not signalled to the other nodes (their poll picks it up): {}", e.getMessage());
            }
        });
        Subscription s = cluster.signals().subscribe(SIGNAL, signal -> {
            if (cluster.nodeId().equals(signal.origin())) return;
            FROM_SIGNAL.set(true);
            try {
                sink.reload();
            } finally {
                FROM_SIGNAL.remove();
            }
        });
        return new ClusterSettings(s);
    }

    @Override
    public void close() {
        subscription.close();
    }
}
