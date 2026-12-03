package org.kendar.llm.web.commons;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * When each user was last seen (the last authenticated request), for the admin list of active users. In memory and per
 * node: a restart forgets it. Bounded by the number of users; {@link #forget} drops a deleted one.
 */
public final class UserActivity {

    private final Map<String, Instant> seen = new ConcurrentHashMap<>();
    private final java.time.Clock clock;

    public UserActivity(java.time.Clock clock) {
        this.clock = clock;
    }

    public UserActivity() {
        this(java.time.Clock.systemUTC());
    }

    /** An authenticated request of the user. */
    public void touch(String userId) {
        if (userId != null) seen.put(userId, clock.instant());
    }

    public Optional<Instant> lastSeen(String userId) {
        return Optional.ofNullable(seen.get(userId));
    }

    public void forget(String userId) {
        seen.remove(userId);
    }
}
