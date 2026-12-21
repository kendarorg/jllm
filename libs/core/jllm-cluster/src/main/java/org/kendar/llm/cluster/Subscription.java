package org.kendar.llm.cluster;

/** A listener registration of {@link ClusterSignals} or {@link ClusterEvents}; closing it stops the deliveries. */
public interface Subscription extends AutoCloseable {

    /** Idempotent; never throws. */
    @Override
    void close();
}
