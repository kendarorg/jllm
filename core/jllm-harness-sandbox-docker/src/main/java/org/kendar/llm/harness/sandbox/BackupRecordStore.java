package org.kendar.llm.harness.sandbox;

import java.util.Optional;
import java.util.Set;

/**
 * Where the {@link BackupRecord} of an owner is kept: the chat in {@code chat} scope, the user in {@code user} scope
 * (keys are {@code chat/<id>} and {@code user/<id>}). The default is {@link FileBackupRecordStore}; a web with a
 * database plugs its own.
 */
public interface BackupRecordStore {

    /** A record that exists but cannot be read: never the same as no record. */
    final class CorruptRecordException extends java.io.UncheckedIOException {
        public CorruptRecordException(String ownerKey, java.io.IOException cause) {
            super("The backup record of " + ownerKey + " is unreadable: " + cause.getMessage(), cause);
        }
    }

    /**
     * @return empty when the owner has no record
     * @throws CorruptRecordException when there is one that cannot be read
     */
    Optional<BackupRecord> get(String ownerKey);

    void put(String ownerKey, BackupRecord record);

    void clear(String ownerKey);

    /** Every owner that has a record. */
    Set<String> keys();
}
