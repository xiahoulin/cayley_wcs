package com.cayleywcs.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

/** Count failed and in-flight local password checks across replicas and login protocols. */
@Component
public class PasswordAttempts {
    private static final String PREFIX = "cayley:wcs:login-attempts:v1:";
    // Redis time avoids disagreement between nodes. A denied request must not extend the window.
    private static final DefaultRedisScript<Long> RESERVE = new DefaultRedisScript<>("""
        local t = redis.call('TIME')
        local now = t[1] * 1000 + math.floor(t[2] / 1000)
        redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', now - 60000)
        if redis.call('ZCARD', KEYS[1]) >= 5 then
            local first = redis.call('ZRANGE', KEYS[1], 0, 0, 'WITHSCORES')
            return math.ceil((tonumber(first[2]) + 60000 - now) / 1000)
        end
        if redis.call('ZADD', KEYS[1], 'NX', now, ARGV[1]) ~= 1 then return -1 end
        redis.call('PEXPIRE', KEYS[1], 60000)
        return 0
        """, Long.class);
    private static final DefaultRedisScript<Long> RELEASE = new DefaultRedisScript<>("""
        return redis.call('ZREM', KEYS[1], ARGV[1])
        """, Long.class);

    @FunctionalInterface
    interface Executor {
        Long run(DefaultRedisScript<Long> script, String key, String nonce);
    }

    private final Executor executor;

    @Autowired
    public PasswordAttempts(ObjectProvider<StringRedisTemplate> provider) {
        this((script,key,id) -> {
            StringRedisTemplate client = provider.getIfAvailable();
            return client == null ? null : client.execute(script, List.of(key), id);
        });
    }

    PasswordAttempts(Executor executor) {
        this.executor = executor;
    }

    /** No account, credentials or backend exception may appear in an error response. */
    public static final class Rejected extends RuntimeException {
        private final int seconds;

        public Rejected(int retryAfterSeconds) {
            super(retryAfterSeconds > 0 ? "login_rate_limited" : "login_rate_unavailable");
            this.seconds = retryAfterSeconds;
        }

        public int retryAfterSeconds() { return seconds; }
        public int status() { return seconds > 0 ? 429 : 503; }
    }

    public boolean verify(String scope, Long tenant, Long userId, String login, BooleanSupplier matches) {
        String key = key(scope, tenant, userId, login);
        String nonce = UUID.randomUUID().toString();
        long delay = execute(RESERVE, key, nonce);
        if (delay < 0 || delay > 60) throw new Rejected(0);
        if (delay > 0) throw new Rejected((int) delay);
        if (!matches.getAsBoolean()) return false;
        // A concurrent failure is another attempt. Never clear the whole key on success.
        if (execute(RELEASE, key, nonce) != 1L) throw new Rejected(0);
        return true;
    }

    private long execute(DefaultRedisScript<Long> script, String key, String nonce) {
        Long result;
        try {
            result = executor.run(script, key, nonce);
        } catch (RuntimeException unavailable) {
            throw new Rejected(0);
        }
        if (result == null) throw new Rejected(0);
        return result;
    }

    static String key(String scope, Long tenant, Long userId, String login) {
        boolean platform = "platform".equals(scope);
        if (!platform && !"business".equals(scope)) throw new Rejected(0);
        String prefix = PREFIX + scope + ":";
        if (tenant == null && userId == null) {
            // Bound unknown-name cardinality without sharing a bucket with any resolved account.
            String text = login == null ? "" : login.substring(0, Math.min(login.length(), 256));
            String normalized = Normalizer.normalize(text, Normalizer.Form.NFKC).strip().toLowerCase(Locale.ROOT);
            return prefix + "unknown:" + digest(normalized).substring(0, 4);
        }
        if (tenant == null || userId == null || userId <= 0 || (platform ? tenant != 0 : tenant <= 0))
            throw new Rejected(0);
        return prefix + "account:" + digest(tenant + ":" + userId);
    }

    private static String digest(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
