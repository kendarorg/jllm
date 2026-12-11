package org.kendar.llm.snapshot;

/**
 * One stored workspace.
 *
 * @param owner     {@code chat/<id>} or {@code user/<id>}
 * @param id        opaque id, unique per owner
 * @param createdAt epoch millis
 * @param size      bytes of the workspace (the files, uncompressed); 0 when the store does not know
 * @param added     bytes the save added to the store (what was not stored yet, after compression); 0 when unknown
 */
public record Snapshot(String owner, String id, long createdAt, long size, long added) {
}
