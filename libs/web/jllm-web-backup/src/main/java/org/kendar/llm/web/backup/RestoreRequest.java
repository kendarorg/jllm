package org.kendar.llm.web.backup;

import java.util.Set;

/**
 * What a restore does.
 *
 * @param mode             {@code replace} (default: the archive is the truth, what it does not hold is removed) or
 *                         {@code merge} (add and overwrite, no deletes)
 * @param leaveMaintenance leave the maintenance mode after a successful restore (never after a failure)
 * @param passphrase       opens {@code secrets.enc} (needed when the archive has secrets and they are not skipped) and an
 *                         encrypted archive (always needed then)
 * @param skip             sections of the archive not to restore ({@code chats}, {@code files}, {@code secrets}, ...)
 */
public record RestoreRequest(String mode, boolean leaveMaintenance, char[] passphrase, Set<String> skip) {

    public static RestoreRequest replace() {
        return new RestoreRequest("replace", true, null, Set.of());
    }

    Section.Mode sectionMode() {
        return "merge".equalsIgnoreCase(mode) ? Section.Mode.MERGE : Section.Mode.REPLACE;
    }

    boolean skips(String section) {
        return skip != null && (skip.contains(section) || (section.equals("chat-state") && skip.contains("chats")));
    }
}
