package org.kendar.llm.harness.audit;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;

/**
 * One audit event, as stored. {@code at} is kept to the millisecond, so every store gives back the same value.
 *
 * @param id     unique id (UUID v7)
 * @param at     when it happened
 * @param actor  who did it: a user id, {@code system}, {@code idp}, or null when not known
 * @param action a dotted name: {@code role.save}, {@code auth.signin}, {@code tool.call}, ...
 * @param target what it is about (user, role, tool, container), or null
 * @param detail short free text, never a secret, or null
 * @param node   the server that recorded it, or null
 * @param chatId the chat it belongs to, or null
 */
public record AuditRecord(String id, Instant at, String actor, String action, String target, String detail,
                          String node, String chatId) {

    public AuditRecord {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(action, "action");
        at = Objects.requireNonNull(at, "at").truncatedTo(ChronoUnit.MILLIS);
    }

    /** The same record with another actor. */
    public AuditRecord withActor(String actor) {
        return new AuditRecord(id, at, actor, action, target, detail, node, chatId);
    }
}
