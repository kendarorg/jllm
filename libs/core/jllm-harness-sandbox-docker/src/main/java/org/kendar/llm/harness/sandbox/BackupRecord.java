package org.kendar.llm.harness.sandbox;

/**
 * What is kept of a container that was backed up and removed, besides its workspace snapshots: the committed image
 * (installed packages and other container state) and when both expire.
 *
 * @param image      {@code docker commit} image (keeps installed packages); null when none was made
 * @param snapshot   id of the workspace snapshot taken with the backup (in the snapshot store, owner
 *                   {@link WorkspaceBackups#storageKey}); null when none
 * @param dockerHost docker host the image lives on ({@code default} for the main one)
 * @param createdAt  epoch millis
 * @param expiresAt  epoch millis after which the image and, when the owner was not used since, the snapshots are
 *                   deleted; 0 = never
 * @param userId     owner user, so dropping the user drops the backup; null when unknown
 */
public record BackupRecord(String image, String snapshot, String dockerHost, long createdAt, long expiresAt,
                           String userId) {
}
