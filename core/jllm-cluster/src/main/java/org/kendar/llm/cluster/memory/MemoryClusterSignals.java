package org.kendar.llm.cluster.memory;

import org.kendar.llm.cluster.ClusterSignals;
import org.kendar.llm.cluster.Subscription;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/** {@link ClusterSignals} in this process: a signal reaches the listeners of this node, on the publishing thread. */
public final class MemoryClusterSignals implements ClusterSignals {

    private static final Logger log = LoggerFactory.getLogger(MemoryClusterSignals.class);

    private final String nodeId;
    private final Map<String, List<Consumer<Signal>>> listeners = new ConcurrentHashMap<>();

    public MemoryClusterSignals(String nodeId) {
        this.nodeId = nodeId;
    }

    @Override
    public void publish(String topic, String payload) {
        Signal s = new Signal(topic, nodeId, payload);
        for (Consumer<Signal> l : listeners.getOrDefault(topic, List.of())) deliver(l, s);
    }

    /** Hands a signal to one listener; a failure is logged. Also used by the shared backends. */
    public static void deliver(Consumer<Signal> listener, Signal s) {
        try {
            listener.accept(s);
        } catch (RuntimeException e) { // boundary: one listener must not stop the others
            log.warn("Listener of cluster signal {} failed: {}", s.topic(), e.toString());
        }
    }

    @Override
    public Subscription subscribe(String topic, Consumer<Signal> listener) {
        List<Consumer<Signal>> list = listeners.computeIfAbsent(topic, k -> new CopyOnWriteArrayList<>());
        list.add(listener);
        return () -> list.remove(listener);
    }
}
