package org.kendar.llm.web.backup;

import java.util.List;
import java.util.Map;

/**
 * {@code manifest.json}, written last: what the archive holds and a SHA-256 per entry (checked before a restore).
 *
 * @param formatVersion {@link Archive#FORMAT}
 * @param storeKind     {@code file} or {@code sql}: an archive restores only into the same kind
 * @param sections      the sections present ({@code settings}, {@code roles}, {@code users}, {@code skills},
 *                      {@code plugin-storage}, and when asked {@code secrets}, {@code chats}, {@code files})
 * @param counts        items per section
 * @param filesBytes    uncompressed size of the {@code files/} section (0 without it)
 * @param sha256        entry name to hex digest, every entry but this one
 */
public record BackupManifest(int formatVersion, String createdAt, String createdBy, String appVersion, String storeKind,
                             List<String> sections, Map<String, Integer> counts, long filesBytes,
                             Map<String, String> sha256) {
}
