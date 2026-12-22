package org.kendar.llm.snapshot;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Objects;

/**
 * The snapshot store in force with its policy, shared by the sandbox and the web: the store can be replaced at run
 * time (an administrator chose another backend), the links stay.
 */
public final class Snapshots {

    /** What the sandbox does with snapshots. */
    public record Policy(boolean perStep, SnapshotRetention retention) {
        public static final Policy DEFAULT = new Policy(true, SnapshotRetention.DEFAULT);

        public Policy {
            Objects.requireNonNull(retention);
        }
    }

    private static final Logger log = LoggerFactory.getLogger(Snapshots.class);

    private volatile WorkspaceSnapshotStore store;
    private volatile Policy policy;
    private final SnapshotLinks links;

    public Snapshots(WorkspaceSnapshotStore store, Policy policy, SnapshotLinks links) {
        this.store = Objects.requireNonNull(store);
        this.policy = policy == null ? Policy.DEFAULT : policy;
        this.links = links == null ? SnapshotLinks.memory() : links;
    }

    public WorkspaceSnapshotStore store() {
        return store;
    }

    public Policy policy() {
        return policy;
    }

    public SnapshotLinks links() {
        return links;
    }

    /** Puts another store and policy in force; the former store is closed. */
    public synchronized void replace(WorkspaceSnapshotStore next, Policy nextPolicy) {
        WorkspaceSnapshotStore old = store;
        store = Objects.requireNonNull(next);
        policy = nextPolicy == null ? Policy.DEFAULT : nextPolicy;
        if (old != next) {
            try {
                old.close();
            } catch (RuntimeException e) { // boundary: the new store is in force anyway
                log.warn("Closing the former snapshot store failed: {}", e.toString());
            }
        }
    }

    /** One pass of the retention over the store in force; the links of deleted snapshots go too. */
    public List<Snapshot> applyRetention(long nowMillis) throws java.io.IOException {
        List<Snapshot> gone = store.applyRetention(policy.retention(), nowMillis);
        for (Snapshot s : gone) links.deleteSnapshot(s.owner(), s.id());
        return gone;
    }
}
