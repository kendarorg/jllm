package org.kendar.llm.cluster.memory;

import org.kendar.llm.cluster.ClusterEvents;
import org.kendar.llm.cluster.Subscription;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * {@link ClusterEvents} in this process. Listeners are called on the appending thread; ids are {@code <n>-0}, ordered
 * per stream. An expired stream is dropped at its next use.
 */
public final class MemoryClusterEvents implements ClusterEvents {

    private static final Logger log = LoggerFactory.getLogger(MemoryClusterEvents.class);

    private static final class Stream {
        final ArrayDeque<Event> events = new ArrayDeque<>();
        final List<Consumer<Event>> listeners = new CopyOnWriteArrayList<>();
        long seq;
        long expires = Long.MAX_VALUE;
    }

    private final Map<String, Stream> streams = new ConcurrentHashMap<>();
    private final Clock clock;

    public MemoryClusterEvents(Clock clock) {
        this.clock = clock;
    }

    /** The number of an id; -1 for null or an unknown shape (then everything kept is after it). */
    static long seqOf(String id) {
        if (id == null) return -1;
        int dash = id.indexOf('-');
        try {
            return Long.parseLong(dash < 0 ? id : id.substring(0, dash));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private Stream stream(String name) {
        Stream s = streams.computeIfAbsent(name, k -> new Stream());
        synchronized (s) {
            if (s.expires <= clock.millis()) {
                s.events.clear();
                s.expires = Long.MAX_VALUE;
            }
        }
        return s;
    }

    @Override
    public String append(String stream, String payload, Duration retention) {
        long life = MemoryExpiringStore.millis(retention);
        Stream s = stream(stream);
        Event e;
        synchronized (s) {
            e = new Event((++s.seq) + "-0", payload);
            s.events.addLast(e);
            while (s.events.size() > MAX_LENGTH) s.events.removeFirst();
            s.expires = clock.millis() + life;
            for (Consumer<Event> l : s.listeners) deliver(l, e, stream);
        }
        return e.id();
    }

    @Override
    public List<Event> read(String stream, String afterId, int max) {
        Stream s = streams.get(stream);
        if (s == null) return List.of();
        s = stream(stream);
        long after = seqOf(afterId);
        List<Event> out = new ArrayList<>();
        synchronized (s) {
            for (Event e : s.events) {
                if (out.size() >= max) break;
                if (seqOf(e.id()) > after) out.add(e);
            }
        }
        return out;
    }

    @Override
    public Optional<Event> last(String stream) {
        if (!streams.containsKey(stream)) return Optional.empty();
        Stream s = stream(stream);
        synchronized (s) {
            return Optional.ofNullable(s.events.peekLast());
        }
    }

    @Override
    public Subscription subscribe(String stream, String afterId, Consumer<Event> listener) {
        Stream s = stream(stream);
        synchronized (s) {
            if (afterId != null) {
                long after = seqOf(afterId);
                for (Event e : s.events) if (seqOf(e.id()) > after) deliver(listener, e, stream);
            }
            s.listeners.add(listener);
        }
        return () -> s.listeners.remove(listener);
    }

    @Override
    public boolean delete(String stream) {
        Stream s = streams.remove(stream);
        return s != null && !s.events.isEmpty();
    }

    private static void deliver(Consumer<Event> l, Event e, String stream) {
        try {
            l.accept(e);
        } catch (RuntimeException ex) { // boundary: one listener must not stop the others nor the append
            log.warn("Listener of event stream {} failed: {}", stream, ex.toString());
        }
    }
}
