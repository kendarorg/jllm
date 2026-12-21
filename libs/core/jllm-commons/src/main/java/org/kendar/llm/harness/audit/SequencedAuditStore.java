package org.kendar.llm.harness.audit;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * An {@link AuditStore} whose records carry a sequence number ({@code seq}, ascending in chain order, never reused)
 * and that keeps a delivery cursor per named consumer (a SIEM sink): the last {@code seq} it delivered. A shipper reads
 * the records after its cursor, delivers them and moves the cursor with {@link #advanceCursor}; the cursor is stored
 * with the records, so delivery resumes after a restart and several servers can share it. Retention never removes a
 * record a cursor has not passed.
 */
public interface SequencedAuditStore extends AuditStore {

    /** A record and its place in the chain. */
    record SequencedRecord(long seq, AuditRecord record) {
    }

    /**
     * The delivery state of a consumer.
     *
     * @param sink      the consumer name
     * @param seq       the last {@code seq} delivered
     * @param updatedAt when the cursor last moved (or was created)
     */
    record Cursor(String sink, long seq, Instant updatedAt) {
    }

    /** Up to {@code limit} records with a {@code seq} above {@code seq}, ascending. */
    List<SequencedRecord> readAfter(long seq, int limit);

    /** The {@code seq} of the newest record; 0 when the store is empty. */
    long lastSeq();

    /** The cursor of {@code sink}, if it was created. */
    Optional<Cursor> cursor(String sink);

    /**
     * Creates the cursor of {@code sink} at {@code seq} when it does not exist; an existing cursor (also one another
     * server created meanwhile) is left as it is.
     */
    void initCursor(String sink, long seq);

    /**
     * Moves the cursor of {@code sink} from {@code expected} to {@code to} (compare and set).
     *
     * @return false when the cursor is no longer at {@code expected} (another server moved it) or does not exist
     */
    boolean advanceCursor(String sink, long expected, long to);

    /** Every cursor, by sink name. */
    List<Cursor> cursors();
}
