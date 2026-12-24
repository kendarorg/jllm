package org.kendar.llm.web.commons.auth;

import java.time.Duration;

/**
 * Attempts per key, with a lock. Keys starting with {@code id:} (a login id and the address it came from, see
 * {@link #userKey}) have the user policy: {@value #USER_MAX_FAILURES} failed sign-ins lock that login for that address
 * for {@link #USER_LOCK}, so knowing a login does not let a stranger lock its owner out (an administrator can unlock
 * a login everywhere with {@link #resetUser}). Every other key (a remote address) has the address policy:
 * {@value #ADDRESS_MAX_ATTEMPTS} attempts in {@link #ADDRESS_LOCK} lock the address for that long.
 * <p>
 * {@link #begin} checks and counts in one atomic step, before the password is checked, so parallel guesses cannot
 * slip past the limit between a check and a later count; {@link #failure} locks the key when its attempts are used
 * up, {@link #success} forgets a login. The count of an address is never refunded by a success, so valid sign-ins of
 * an attacker's own account do not buy extra guesses.
 * <p>
 * {@link LocalLoginThrottle} keeps the state of one node; {@link SharedLoginThrottle} keeps it in the cluster, so a
 * lock holds on every node, and fails closed when the cluster backend is down.
 */
public interface LoginThrottle {

    int USER_MAX_FAILURES = 3;
    Duration USER_LOCK = Duration.ofMinutes(30);
    int ADDRESS_MAX_ATTEMPTS = 100;
    Duration ADDRESS_LOCK = Duration.ofMinutes(10);
    /** Prefix of the key of a login id. */
    String USER_PREFIX = "id:";

    /**
     * Admits an attempt and counts it, atomically.
     *
     * @return the seconds the key is locked (the attempt is refused and not counted); 0 when it was admitted
     */
    long begin(String key);

    /** The attempt of {@link #begin} was wrong: when the attempts of the key are used up, it is locked. */
    void failure(String key);

    /** The attempt was right: a login id starts again; an address keeps its count. */
    void success(String key);

    /** Seconds the key is still locked; 0 when it is not. Counts nothing. */
    long lockedFor(String key);

    /** Longest remaining lock of a login over every address; 0 when none. Counts nothing. */
    long lockedForUser(String id);

    /** Forgets every key of a login, whatever the address (the administrator's unlock). @return whether any existed */
    boolean resetUser(String id);

    /** Forgets a key, locked or not. @return whether it had a state */
    boolean reset(String key);

    /**
     * The key of a login id seen from an address: the lock is per login <em>and</em> address, so a stranger who knows
     * a login (administrator, say) can only lock it for their own address, never for its owner. A null address is
     * the signed-in caller (password change): only the account holder can reach it.
     */
    static String userKey(String id, String address) {
        String safe = id == null ? "" : id.replace('\u0000', ' ');
        if (safe.length() > 128) safe = safe.substring(0, 128);
        return USER_PREFIX + safe + '\u0000' + (address == null ? "-" : address);
    }

    /** The most failures (user key) or attempts (address key) of a key. */
    static int max(String key) {
        return key.startsWith(USER_PREFIX) ? USER_MAX_FAILURES : ADDRESS_MAX_ATTEMPTS;
    }

    /** The window of the attempts of a key, and the length of its lock. */
    static Duration window(String key) {
        return key.startsWith(USER_PREFIX) ? USER_LOCK : ADDRESS_LOCK;
    }
}
