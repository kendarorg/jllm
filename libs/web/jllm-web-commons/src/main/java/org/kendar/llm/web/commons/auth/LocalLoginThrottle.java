package org.kendar.llm.web.commons.auth;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The {@link LoginThrottle} of one node (the single-node default): the attempts of a key expire when its window has
 * passed.
 *
 * <p>In memory, and bounded: at most {@link #MAX_ENTRIES} keys; when full, the expired ones go first, then the oldest
 * unlocked ones. A lock is never evicted to make room: when every key is locked, an attempt for a new key is refused
 * (for as long as the earliest lock lasts) rather than letting a flood of keys wash a lock out. A restart clears every
 * lock.
 */
public final class LocalLoginThrottle implements LoginThrottle {

    public static final int MAX_ENTRIES = 10_000;

    private record State(int attempts, Instant windowEnds, Instant lockedUntil) {
    }

    private final Map<String, State> states = new LinkedHashMap<>();
    private final Clock clock;
    private final int maxEntries;

    public LocalLoginThrottle() {
        this(Clock.systemUTC());
    }

    public LocalLoginThrottle(Clock clock) {
        this(clock, MAX_ENTRIES);
    }

    /** @param maxEntries the most keys kept (at least 1) */
    public LocalLoginThrottle(Clock clock, int maxEntries) {
        this.clock = clock;
        this.maxEntries = Math.max(1, maxEntries);
    }

    @Override
    public synchronized long begin(String key) {
        Instant now = clock.instant();
        State s = states.get(key);
        if (s != null && s.lockedUntil() != null) {
            if (now.isBefore(s.lockedUntil())) return seconds(now, s.lockedUntil());
            states.remove(key);
            s = null;
        }
        if (s != null && !now.isBefore(s.windowEnds())) s = null; // the window of the earlier attempts is over
        if (s != null && s.attempts() >= LoginThrottle.max(key)) {
            // exhausted and not locked yet: attempts in flight use them up; refuse until one of them reports
            return 1;
        }
        State next = s == null ? new State(1, now.plus(LoginThrottle.window(key)), null)
                : new State(s.attempts() + 1, s.windowEnds(), null);
        return put(key, next, now);
    }

    @Override
    public synchronized void failure(String key) {
        State s = states.get(key);
        if (s == null || s.attempts() < LoginThrottle.max(key)) return;
        states.put(key, new State(s.attempts(), s.windowEnds(), clock.instant().plus(LoginThrottle.window(key))));
    }

    @Override
    public synchronized void success(String key) {
        if (key.startsWith(USER_PREFIX)) states.remove(key);
    }

    @Override
    public synchronized long lockedFor(String key) {
        State s = states.get(key);
        if (s == null || s.lockedUntil() == null) return 0;
        Instant now = clock.instant();
        if (!now.isBefore(s.lockedUntil())) {
            states.remove(key);
            return 0;
        }
        return seconds(now, s.lockedUntil());
    }

    @Override
    public synchronized long lockedForUser(String id) {
        String prefix = LoginThrottle.userKey(id, "");
        long max = 0;
        for (String k : List.copyOf(states.keySet())) {
            if (k.startsWith(prefix)) max = Math.max(max, lockedFor(k));
        }
        return max;
    }

    @Override
    public synchronized boolean resetUser(String id) {
        String prefix = LoginThrottle.userKey(id, "");
        return states.keySet().removeIf(k -> k.startsWith(prefix));
    }

    @Override
    public synchronized boolean reset(String key) {
        return states.remove(key) != null;
    }

    /** Number of keys kept. */
    public synchronized int size() {
        return states.size();
    }

    private static long seconds(Instant now, Instant until) {
        return Math.max(1, Duration.between(now, until).toSeconds());
    }

    /** @return 0 when stored; else the seconds until a lock ends and a slot frees (the table is full of locks) */
    private long put(String key, State s, Instant now) {
        boolean known = states.containsKey(key);
        states.remove(key); // re-inserted last: the oldest keys are first
        if (!known && states.size() >= maxEntries) {
            for (Iterator<State> it = states.values().iterator(); it.hasNext(); ) {
                State e = it.next();
                Instant end = e.lockedUntil() != null ? e.lockedUntil() : e.windowEnds();
                if (!now.isBefore(end)) it.remove();
            }
            for (Iterator<State> it = states.values().iterator(); it.hasNext() && states.size() >= maxEntries; ) {
                if (it.next().lockedUntil() == null) it.remove(); // never a lock
            }
            if (states.size() >= maxEntries) {
                Instant first = states.values().stream().map(State::lockedUntil).min(Instant::compareTo).orElse(now);
                return seconds(now, first);
            }
        }
        states.put(key, s);
        return 0;
    }
}
