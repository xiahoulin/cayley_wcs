package com.cayleywcs.auth;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class PasswordAttemptsTest {
    @Test
    void accountIsStableAcrossAliasesButIsolatedByTenantAndScope() {
        String key = PasswordAttempts.key("business", 1L, 2L, "fixture-name");
        assertTrue(key.matches("cayley:wcs:login-attempts:v1:business:account:[0-9a-f]{64}"));
        assertEquals(key, PasswordAttempts.key("business", 1L, 2L, "fixture-number"));
        assertNotEquals(key, PasswordAttempts.key("business", 3L, 2L, "fixture-name"));
        assertNotEquals(key, PasswordAttempts.key("business", 1L, 3L, "fixture-name"));
        assertNotEquals(key, PasswordAttempts.key("platform", 0L, 2L, "fixture-name"));
        String unknown = PasswordAttempts.key("business", null, null, "  Ａlice  ");
        assertTrue(unknown.matches("cayley:wcs:login-attempts:v1:business:unknown:[0-9a-f]{4}"));
        assertEquals(unknown, PasswordAttempts.key("business", null, null, "alice"));
        assertNotEquals(unknown, PasswordAttempts.key("platform", null, null, "alice"));
        assertThrows(PasswordAttempts.Rejected.class, () -> PasswordAttempts.key("business", 0L, 2L, "x"));
        assertThrows(PasswordAttempts.Rejected.class, () -> PasswordAttempts.key("business", 1L, null, "x"));
        assertThrows(PasswordAttempts.Rejected.class, () -> PasswordAttempts.key("platform", 1L, 2L, "x"));
        assertThrows(PasswordAttempts.Rejected.class, () -> PasswordAttempts.key("other", 1L, 2L, "x"));
    }

    @Test
    void onlyReleaseTheSuccessfulReservation() {
        List<String> reserved = new ArrayList<>();
        List<String> released = new ArrayList<>();
        PasswordAttempts guard = new PasswordAttempts((script, key, nonce) -> {
            if (script.getScriptAsString().contains("'ZREM',")) {
                released.add(nonce);
                return 1L;
            }
            reserved.add(nonce);
            return 0L;
        });
        assertTrue(guard.verify("business", 1L, 2L, "name", () -> {
            assertEquals(1, reserved.size());
            assertFalse(guard.verify("business", 1L, 2L, "number", () -> false));
            return true;
        }));
        assertEquals(2, reserved.size());
        assertNotEquals(reserved.get(0), reserved.get(1));
        assertEquals(List.of(reserved.get(0)), released);
    }

    @Test
    void limitCheckedBeforePassword() {
        for (long seconds : new long[]{1, 14, 60}) {
            PasswordAttempts guard = new PasswordAttempts((script, key, nonce) -> seconds);
            var rejected = assertThrows(PasswordAttempts.Rejected.class,
                    () -> guard.verify("business", 1L, 2L, "user", () -> fail("checked while limited")));
            assertEquals(429, rejected.status());
            assertEquals(seconds, rejected.retryAfterSeconds());
            assertEquals("login_rate_limited", rejected.getMessage());
        }
    }

    @Test
    void rejectIfCounterOrReleaseIsUnavailable() {
        for (Long value : new Long[]{null, -1L, 61L}) {
            unavailable(new PasswordAttempts((script, key, nonce) -> value), false);
        }
        unavailable(new PasswordAttempts((script, key, nonce) -> {
            throw new IllegalStateException("internal details");
        }), false);
        for (Long value : new Long[]{null, 0L, 2L}) {
            unavailable(new PasswordAttempts((script, key, nonce) ->
                    script.getScriptAsString().contains("'ZREM',") ? value : Long.valueOf(0)), true);
        }
    }

    private static void unavailable(PasswordAttempts guard, boolean allowCheck) {
        var rejected = assertThrows(PasswordAttempts.Rejected.class,
                () -> guard.verify("business", 1L, 2L, "user", () -> {
                    assertTrue(allowCheck);
                    return true;
                }));
        assertEquals(503, rejected.status());
        assertEquals(0, rejected.retryAfterSeconds());
        assertEquals("login_rate_unavailable", rejected.getMessage());
        assertNull(rejected.getCause());
    }
}
