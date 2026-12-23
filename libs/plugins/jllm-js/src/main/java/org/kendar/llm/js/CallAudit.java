package org.kendar.llm.js;

/**
 * One audited script call. Arguments are never part of it.
 *
 * @param detail the refusal or failure message; null when allowed
 */
public record CallAudit(String runId, int callNumber, String tool, CallDecision decision, String detail) {
}
