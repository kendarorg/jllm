package org.kendar.llm.cluster.memory;

import org.kendar.llm.cluster.LeaseLock;

import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/** {@link LeaseLock} in this process: every lease is held by an owner of this node. */
public final class MemoryLeaseLock implements LeaseLock {

    private record Lease(String owner, long expires) {
    }

    private final Map<String, Lease> leases = new HashMap<>();
    private final Clock clock;

    public MemoryLeaseLock(Clock clock) {
        this.clock = clock;
    }

    private Lease live(String name, long now) {
        Lease l = leases.get(name);
        if (l != null && l.expires() <= now) {
            leases.remove(name);
            return null;
        }
        return l;
    }

    @Override
    public synchronized boolean acquire(String name, String owner, Duration ttl) {
        long now = clock.millis();
        long life = MemoryExpiringStore.millis(ttl);
        Lease l = live(name, now);
        if (l != null && !l.owner().equals(owner)) return false;
        leases.put(name, new Lease(owner, now + life));
        return true;
    }

    @Override
    public synchronized boolean renew(String name, String owner, Duration ttl) {
        long now = clock.millis();
        long life = MemoryExpiringStore.millis(ttl);
        Lease l = live(name, now);
        if (l == null || !l.owner().equals(owner)) return false;
        leases.put(name, new Lease(owner, now + life));
        return true;
    }

    @Override
    public synchronized boolean release(String name, String owner) {
        Lease l = live(name, clock.millis());
        if (l == null || !l.owner().equals(owner)) return false;
        leases.remove(name);
        return true;
    }

    @Override
    public synchronized Optional<String> owner(String name) {
        Lease l = live(name, clock.millis());
        return l == null ? Optional.empty() : Optional.of(l.owner());
    }
}
