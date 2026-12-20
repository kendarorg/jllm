package org.kendar.llm.cluster;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * Append-only event streams readable from any node, with catch-up from the last id a reader saw: the live feed of a
 * run. A stream keeps at most {@link #MAX_LENGTH} events and disappears {@code retention} after its last append. Ids
 * are opaque, ordered within a stream. Every call may throw {@link ClusterUnavailableException}.
 */
public interface ClusterEvents {

    /** The most events a stream keeps; older ones are dropped. */
    int MAX_LENGTH = 10_000;

    /** One event of a stream. */
    record Event(String id, String payload) {
    }

    /** Appends an event. @return its id */
    String append(String stream, String payload, Duration retention);

    /** Up to {@code max} events after {@code afterId} (null = from the oldest kept), oldest first. */
    List<Event> read(String stream, String afterId, int max);

    /** The newest event kept; empty when the stream does not exist. */
    Optional<Event> last(String stream);

    /**
     * Delivers the events after {@code afterId} (null = only new ones) and every later one, in order, on a thread of the
     * implementation, until the subscription is closed.
     */
    Subscription subscribe(String stream, String afterId, Consumer<Event> listener);

    /** Removes the stream. @return whether it existed */
    boolean delete(String stream);
}
