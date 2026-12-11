package com.jindal.portal.security;

import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * Slows down password guessing. Failed sign-ins are counted per (address + employee code) and per address;
 * once a counter reaches its limit, sign-in from that address (for that code, or for any code) is refused
 * until the window that started with the first failure has passed. A successful sign-in clears the
 * address + code counter.
 *
 * <p>Keyed on the address as well as the code so that a stranger cannot lock a real employee out of their
 * own account from another machine.
 *
 * <p>shortcut: counters live in memory, so they reset when Tomcat restarts and are not shared between
 * servers; move them to the database if the portal ever runs on more than one Tomcat.
 * shortcut: the address is {@code request.getRemoteAddr()}; if Tomcat is ever put behind a reverse proxy,
 * add Tomcat's RemoteIpValve, otherwise every user shares the proxy's address and its limit.
 */
public final class LoginThrottle {
    private static final int MAX_TRACKED = 100_000;

    private final int maxPerAccount;
    private final int maxPerAddress;
    private final long windowMillis;
    private final LongSupplier clock;
    private final ConcurrentHashMap<String, Window> failures = new ConcurrentHashMap<>();

    private static final class Window {
        final long start;
        final int count;

        Window(long start, int count) {
            this.start = start;
            this.count = count;
        }
    }

    public LoginThrottle(int maxPerAccount, int maxPerAddress, long windowMillis, LongSupplier clock) {
        this.maxPerAccount = maxPerAccount;
        this.maxPerAddress = maxPerAddress;
        this.windowMillis = windowMillis;
        this.clock = clock;
    }

    /** Seconds until this sign-in may be tried again; 0 when it is allowed now. */
    public long retryAfterSeconds(String address, String account) {
        long now = clock.getAsLong();
        long waitMillis = Math.max(wait(address, maxPerAddress, now), wait(accountKey(address, account), maxPerAccount, now));
        return (waitMillis + 999) / 1000;
    }

    public void failed(String address, String account) {
        long now = clock.getAsLong();
        if (failures.size() > MAX_TRACKED) {
            failures.values().removeIf(w -> now - w.start >= windowMillis);
        }
        bump(address, now);
        bump(accountKey(address, account), now);
    }

    public void succeeded(String address, String account) {
        failures.remove(accountKey(address, account));
    }

    private long wait(String key, int max, long now) {
        Window w = failures.get(key);
        if (w == null || w.count < max) return 0;
        return Math.max(0, w.start + windowMillis - now);
    }

    private void bump(String key, long now) {
        failures.compute(key, (k, w) -> w == null || now - w.start >= windowMillis ? new Window(now, 1) : new Window(w.start, w.count + 1));
    }

    // emp_code is compared case-insensitively by MySQL, so "ABC" and "abc" must share one counter.
    private static String accountKey(String address, String account) {
        return address + '|' + account.toLowerCase(Locale.ROOT);
    }
}
