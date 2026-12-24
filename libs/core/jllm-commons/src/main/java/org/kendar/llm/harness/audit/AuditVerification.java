package org.kendar.llm.harness.audit;

/**
 * The outcome of checking the hash chain of a store.
 *
 * @param ok         true when every record links to the one before it and every anchor matches the record it names
 * @param checked    records read
 * @param brokenAt   where the chain breaks (record id, or file and line), null when ok
 * @param message    what is wrong, null when ok
 * @param lastAnchor the head named by the newest {@link AuditHead#ANCHOR} record that matched it, null when none was
 *                   checked (no anchor, or the record it names was purged)
 */
public record AuditVerification(boolean ok, long checked, String brokenAt, String message, AuditHead lastAnchor) {

    public static AuditVerification valid(long checked, AuditHead lastAnchor) {
        return new AuditVerification(true, checked, null, null, lastAnchor);
    }

    public static AuditVerification broken(long checked, String brokenAt, String message, AuditHead lastAnchor) {
        return new AuditVerification(false, checked, brokenAt, message, lastAnchor);
    }
}
