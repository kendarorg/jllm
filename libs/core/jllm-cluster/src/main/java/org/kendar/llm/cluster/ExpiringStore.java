package org.kendar.llm.cluster;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * Keys with a value and a time to live, shared by every node of the cluster: login handshakes, task status, locks of
 * sign-in. Values are strings (the caller serializes). A key past its time to live is gone. Every call may throw
 * {@link ClusterUnavailableException} when the backend cannot be reached.
 */
public interface ExpiringStore {

    /** Stores the value, replacing any, for {@code ttl} (at least one millisecond). */
    void put(String key, String value, Duration ttl);

    /** Stores the value only when the key does not exist. @return whether it was stored */
    boolean putIfAbsent(String key, String value, Duration ttl);

    Optional<String> get(String key);

    /** Reads and removes the key in one atomic step: of several concurrent callers only one gets the value. */
    Optional<String> take(String key);

    /** @return whether the key existed */
    boolean remove(String key);

    /** Time left of the key; empty when it does not exist. */
    Optional<Duration> ttl(String key);

    /** Up to {@code max} keys starting with {@code prefix}, in no particular order. */
    List<String> keys(String prefix, int max);

    /** Removes every key starting with {@code prefix}. @return how many were removed */
    int removePrefix(String prefix);
}
