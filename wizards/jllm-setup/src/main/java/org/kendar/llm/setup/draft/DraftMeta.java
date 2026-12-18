package org.kendar.llm.setup.draft;

/**
 * @param savedAt        when the draft last changed
 * @param appliedVersion the {@code savedAt} of the draft the last apply wrote; null when never applied
 */
public record DraftMeta(String source, String origin, String savedAt, String appliedVersion) {

    /** Whether the last apply wrote the draft as it is now. */
    public boolean applied() {
        return appliedVersion != null && appliedVersion.equals(savedAt);
    }
}
