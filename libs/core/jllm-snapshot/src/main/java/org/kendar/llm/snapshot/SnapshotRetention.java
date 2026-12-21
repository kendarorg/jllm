package org.kendar.llm.snapshot;

import java.util.ArrayList;
import java.util.List;

/**
 * How long snapshots are kept, per owner. The newest snapshot of an owner is always kept: it is what the next
 * container starts from. A snapshot goes when it is beyond the {@code keepLast} newest or older than
 * {@code maxAgeDays}.
 *
 * @param keepLast   the newest snapshots kept per owner (at least 1; 0 = no count limit)
 * @param maxAgeDays snapshots older than this many days go (0 = no age limit)
 */
public record SnapshotRetention(int keepLast, int maxAgeDays) {

    /** The default: the 50 newest per owner, for 30 days. */
    public static final SnapshotRetention DEFAULT = new SnapshotRetention(50, 30);

    public SnapshotRetention {
        if (keepLast < 0 || maxAgeDays < 0) throw new IllegalArgumentException("Negative snapshot retention");
    }

    /** The snapshots of one owner (any order) that the retention deletes at {@code nowMillis}. */
    public List<Snapshot> expired(List<Snapshot> snapshots, long nowMillis) {
        List<Snapshot> sorted = new ArrayList<>(snapshots);
        sorted.sort((a, b) -> a.createdAt() != b.createdAt() ? Long.compare(b.createdAt(), a.createdAt())
                : b.id().compareTo(a.id()));
        List<Snapshot> out = new ArrayList<>();
        for (int i = 1; i < sorted.size(); i++) { // index 0, the newest, always stays
            Snapshot s = sorted.get(i);
            boolean tooMany = keepLast > 0 && i >= keepLast;
            boolean tooOld = maxAgeDays > 0 && nowMillis - s.createdAt() > maxAgeDays * 86_400_000L;
            if (tooMany || tooOld) out.add(s);
        }
        return out;
    }
}
