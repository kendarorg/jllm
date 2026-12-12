package org.kendar.llm.snapshot;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The link between snapshots and conversation steps: SQL on the web ({@code SqlSnapshotLinks}), in memory otherwise
 * ({@link #memory()}).
 */
public interface SnapshotLinks {

    void record(SnapshotLink link);

    /** The links of a chat, the newest first. */
    List<SnapshotLink> ofChat(String chatId);

    /** Forgets the links of a chat (the chat was deleted). */
    void deleteChat(String chatId);

    /** Forgets the links to the snapshots of an owner (they were deleted). */
    void deleteOwner(String owner);

    /** Forgets the link of one snapshot (retention deleted it). */
    void deleteSnapshot(String owner, String snapshotId);

    /** Links kept in this process only (one node, file store, tests). */
    static SnapshotLinks memory() {
        return new SnapshotLinks() {
            private final List<SnapshotLink> all = new CopyOnWriteArrayList<>();

            @Override
            public void record(SnapshotLink link) {
                all.add(link);
            }

            @Override
            public List<SnapshotLink> ofChat(String chatId) {
                List<SnapshotLink> out = new ArrayList<>();
                for (SnapshotLink l : all) if (l.chatId().equals(chatId)) out.add(l);
                out.sort(Comparator.comparingLong(SnapshotLink::createdAt).thenComparingLong(SnapshotLink::step).reversed());
                return out;
            }

            @Override
            public void deleteChat(String chatId) {
                all.removeIf(l -> l.chatId().equals(chatId));
            }

            @Override
            public void deleteOwner(String owner) {
                all.removeIf(l -> l.owner().equals(owner));
            }

            @Override
            public void deleteSnapshot(String owner, String snapshotId) {
                all.removeIf(l -> l.owner().equals(owner) && l.snapshotId().equals(snapshotId));
            }
        };
    }
}
