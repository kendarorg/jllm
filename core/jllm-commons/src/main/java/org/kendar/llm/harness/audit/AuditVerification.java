package org.kendar.llm.harness.audit;

/**
 * The outcome of checking the hash chain of a store.
 *
 * @param ok      true when every record links to the one before it
 * @param checked records read
 * @param brokenAt where the chain breaks (record id, or file and line), null when ok
 * @param message what is wrong, null when ok
 */
public record AuditVerification(boolean ok, long checked, String brokenAt, String message) {

    public static AuditVerification valid(long checked) {
        return new AuditVerification(true, checked, null, null);
    }

    public static AuditVerification broken(long checked, String brokenAt, String message) {
        return new AuditVerification(false, checked, brokenAt, message);
    }
}
