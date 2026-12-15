package com.cayleywcs.auth;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** Test-only one-window model. The production verifier still owns key derivation and password checks. */
public final class PasswordAttemptFixture {
    final Map<String, Set<String>> reservations = new HashMap<>();
    boolean unavailable;
    boolean releaseFailed;

    public static PasswordAttempts isolated() {
        return new PasswordAttemptFixture().limiter();
    }

    PasswordAttempts limiter() {
        return new PasswordAttempts((script, key, nonce) -> {
            synchronized (reservations) {
                if (unavailable) throw new IllegalStateException("fixture offline");
                Set<String> entries = reservations.computeIfAbsent(key, ignored -> new HashSet<>());
                if (script.getScriptAsString().contains("'ZREM',")) {
                    return !releaseFailed && entries.remove(nonce) ? 1L : 0L;
                }
                if (entries.size() >= 5) return 23L;
                return entries.add(nonce) ? 0L : -1L;
            }
        });
    }
}
