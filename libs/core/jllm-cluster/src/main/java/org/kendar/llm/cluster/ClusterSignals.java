package org.kendar.llm.cluster;

import java.util.function.Consumer;

/**
 * Small broadcast messages to every node, the sender included: settings changed, a kill switch moved, a login callback
 * for the node that waits for it. Delivery is at most once and only to nodes listening at the time: a signal is a hint
 * to re-read what is stored, never the only copy of a state. {@link #publish} may throw
 * {@link ClusterUnavailableException}.
 */
public interface ClusterSignals {

    /**
     * @param topic   what happened
     * @param origin  the node id of the sender
     * @param payload small text (the caller serializes)
     */
    record Signal(String topic, String origin, String payload) {
    }

    void publish(String topic, String payload);

    /** Listens to one topic until the subscription is closed. A failing listener is logged and does not stop others. */
    Subscription subscribe(String topic, Consumer<Signal> listener);
}
