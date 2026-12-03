package org.kendar.llm.harness.llm;

/**
 * Keeps one LiteLLM virtual key per JLLM user, with the limits of the user's role. The caller stores the returned key
 * as the user's credential of the LiteLLM provider ({@code provider:<name>} token) and passes it back on later calls.
 * Calls block on the proxy and throw {@link LiteLlmAdminClient.AdminException}; the message never holds a key.
 */
public interface LiteLlmKeyProvisioner {

    /**
     * @param key     the virtual key; secret
     * @param created false when an existing key was only updated
     */
    record Provisioned(String key, boolean created) {
        /** Never shows the key. */
        @Override
        public String toString() {
            return "Provisioned[key=<redacted>, created=" + created + "]";
        }
    }

    /** Makes the key of the user (alias = user id), replacing one that already exists: idempotent. */
    Provisioned create(String userId, String role, LiteLlmLimits limits);

    /** Applies the limits to the key; a limit that is not set is removed. */
    void update(String userId, String key, LiteLlmLimits limits);

    /** Deletes the key of the user (by alias); no key is fine. */
    void delete(String userId);

    /**
     * Brings the user's key to the limits: no key yet ({@code existingKey} null) or one the proxy no longer knows
     * gives a new key, else the existing one is updated.
     */
    Provisioned sync(String userId, String role, String existingKey, LiteLlmLimits limits);
}
