package org.kendar.llm.harness.sandbox;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** {@link SandboxLeaseStore} in this JVM: the single-node default, and the fake of the tests. */
public final class InMemorySandboxLeaseStore implements SandboxLeaseStore {

    private final Map<String, Lease> rows = new ConcurrentHashMap<>();

    @Override
    public boolean tryAcquire(String key, String container, String dockerHost, String nodeId, long now, long leaseMillis) {
        Lease l = rows.compute(key, (k, old) -> {
            if (old != null && !old.nodeId().equals(nodeId) && old.leaseUntil() >= now) return old;
            return new Lease(k, container, dockerHost, nodeId, old == null ? now : old.lastUsed(), now + leaseMillis);
        });
        return l.nodeId().equals(nodeId);
    }

    @Override
    public boolean renew(String key, String nodeId, long now, long leaseMillis) {
        boolean[] ok = {false};
        rows.computeIfPresent(key, (k, old) -> {
            if (!old.nodeId().equals(nodeId)) return old;
            ok[0] = true;
            return new Lease(k, old.container(), old.dockerHost(), nodeId, old.lastUsed(), now + leaseMillis);
        });
        return ok[0];
    }

    @Override
    public void touch(String key, long lastUsed) {
        rows.computeIfPresent(key, (k, o) -> new Lease(k, o.container(), o.dockerHost(), o.nodeId(),
                Math.max(o.lastUsed(), lastUsed), o.leaseUntil()));
    }

    @Override
    public void release(String key) {
        rows.remove(key);
    }

    @Override
    public Optional<Lease> get(String key) {
        return Optional.ofNullable(rows.get(key));
    }
}
