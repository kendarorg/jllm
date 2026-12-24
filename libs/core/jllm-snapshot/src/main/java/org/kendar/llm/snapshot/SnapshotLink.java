package org.kendar.llm.snapshot;

/**
 * Which conversation step a snapshot belongs to (kept in SQL, table {@code workspace_snapshots}).
 *
 * @param chatId     the chat whose step it is
 * @param step       the number of messages of the chat when the snapshot was taken (the log position it matches)
 * @param reason     {@code step} (after a round of tool calls that may have changed files), {@code run-end},
 *                   {@code backup} (the container was backed up and removed, or by hand)
 * @param owner      the snapshot's owner key ({@code chat/<id>} or {@code user/<id>})
 * @param snapshotId the snapshot's id in the store
 * @param backend    the store that holds it ({@code local}, {@code s3}, {@code restic})
 * @param createdAt  epoch millis
 * @param size       bytes of the workspace
 * @param added      bytes the snapshot added to the store
 * @param durationMs how long taking it took (download from the container and save)
 */
public record SnapshotLink(String chatId, long step, String reason, String owner, String snapshotId, String backend,
                           long createdAt, long size, long added, long durationMs) {
}
