package com.quizarena.security.tls;

import java.net.InetSocketAddress;
import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/** Bounded per-client and username failed-login throttling for the shared TLS listener. */
final class LoginAttemptLimiter {
    static final int MAX_FAILURES = 5;
    static final int MAX_IP_FAILURES = 25;
    static final Duration WINDOW = Duration.ofMinutes(1);
    static final Duration BLOCK = Duration.ofSeconds(30);
    private static final int MAX_KEYS = 10_000;

    private record Key(String remote, String username) { }
    private static final class Attempts {
        long windowStarted;
        int failures;
        long blockedUntil;
    }

    private final Clock clock;
    private final Map<Key, Attempts> attempts = new HashMap<>();
    private final Map<String, Attempts> perIpAttempts = new HashMap<>();

    LoginAttemptLimiter() { this(Clock.systemUTC()); }
    LoginAttemptLimiter(Clock clock) { this.clock = clock; }

    synchronized boolean allow(TlsSessionContext session, String username) {
        long now = clock.millis();
        String remote = remoteHost(session);
        if (!allowEntry(perIpAttempts, remote, now)) return false;
        return allowEntry(attempts, new Key(remote, normalized(username)), now);
    }

    synchronized void failed(TlsSessionContext session, String username) {
        long now = clock.millis();
        String remote = remoteHost(session);
        recordFailure(perIpAttempts, remote, MAX_IP_FAILURES, now);
        recordFailure(attempts, new Key(remote, normalized(username)), MAX_FAILURES, now);
    }

    synchronized void succeeded(TlsSessionContext session, String username) {
        attempts.remove(new Key(remoteHost(session), normalized(username)));
    }

    private static <K> boolean allowEntry(Map<K, Attempts> table, K key, long now) {
        Attempts value = table.get(key);
        if (value == null) return true;
        if (value.blockedUntil > now) return false;
        if (now - value.windowStarted >= WINDOW.toMillis()) table.remove(key);
        return true;
    }

    private static <K> void recordFailure(Map<K, Attempts> table, K key, int threshold, long now) {
        if (!table.containsKey(key) && table.size() >= MAX_KEYS) {
            pruneExpired(table, now);
            if (table.size() >= MAX_KEYS) {
                // Prefer evicting non-blocked entries so attackers cannot evict active lockouts.
                table.entrySet().stream()
                        .filter(entry -> entry.getValue().blockedUntil <= now)
                        .min((left, right) -> Long.compare(left.getValue().windowStarted,
                                right.getValue().windowStarted))
                        .ifPresent(oldest -> table.remove(oldest.getKey()));
            }
            if (table.size() >= MAX_KEYS) {
                return; // Keep active lockouts intact when table is saturated.
            }
        }
        Attempts value = table.computeIfAbsent(key, ignored -> new Attempts());
        if (value.windowStarted == 0 || now - value.windowStarted >= WINDOW.toMillis()) {
            value.windowStarted = now;
            value.failures = 0;
        }
        if (++value.failures >= threshold) value.blockedUntil = now + BLOCK.toMillis();
    }

    private static <K> void pruneExpired(Map<K, Attempts> table, long now) {
        table.entrySet().removeIf(entry -> {
            Attempts value = entry.getValue();
            return value.blockedUntil <= now && now - value.windowStarted >= WINDOW.toMillis();
        });
    }

    private static String normalized(String username) {
        return username.strip().toLowerCase(Locale.ROOT);
    }

    private static String remoteHost(TlsSessionContext session) {
        return session.remoteAddress() instanceof InetSocketAddress address
                ? address.getAddress() == null ? address.getHostString() : address.getAddress().getHostAddress()
                : String.valueOf(session.remoteAddress());
    }
}
