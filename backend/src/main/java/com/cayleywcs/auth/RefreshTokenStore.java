package com.cayleywcs.auth;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

/** One Redis key per login. No in-process authorization state or recovery from a cache miss. */
@Component
public class RefreshTokenStore {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final DefaultRedisScript<Long> ROTATE = new DefaultRedisScript<>("""
            local previous = redis.call('GET', KEYS[1])
            if previous ~= ARGV[1] or redis.call('PTTL', KEYS[1]) <= 0 then return 0 end
            redis.call('SET', KEYS[1], ARGV[2], 'XX', 'KEEPTTL')
            return 1
            """, Long.class);
    private final ObjectProvider<StringRedisTemplate> provider;

    public RefreshTokenStore(ObjectProvider<StringRedisTemplate> provider) {
        this.provider = provider;
    }

    record Session(long tenantId, long userId, String sid, String identityTag, String digest,
                   long createdAt, long expiresAt, long generation) {
        boolean matches(String token) {
            return token != null && token.matches("[A-Za-z0-9_-]{64}") && equal(digest, hash(token));
        }
    }

    private String key(JwtUser user, String sid) {
        return "cayleywcs:session:v2:" + user.tenantId() + ":" + user.userId() + ":" + sid;
    }

    void create(JwtUser user, String sid, String identityTag, String refresh, int minutes) {
        long now = System.currentTimeMillis();
        Duration ttl = Duration.ofMinutes(minutes);
        var session = new Session(user.tenantId(), user.userId(), sid, identityTag, hash(refresh),
                now, now + ttl.toMillis(), 1);
        try {
            if (!Boolean.TRUE.equals(redis().opsForValue().setIfAbsent(key(user, sid), JSON.writeValueAsString(session), ttl))) {
                throw new SessionUnavailableException();
            }
        } catch (RuntimeException | JsonProcessingException ex) {
            throw new SessionUnavailableException();
        }
    }

    Optional<Session> read(JwtUser user, String sid) {
        if (sid == null) return Optional.empty();
        try {
            String value = redis().opsForValue().get(key(user, sid));
            if (value == null) return Optional.empty();
            var session = JSON.readValue(value, Session.class);
            if (!sid.equals(session.sid()) || session.tenantId() != user.tenantId()
                    || session.userId() != user.userId() || session.expiresAt() <= System.currentTimeMillis()
                    || session.createdAt() <= 0 || session.generation() < 1 || session.identityTag() == null
                    || session.digest() == null || session.digest().length() != 64) return Optional.empty();
            return Optional.of(session);
        } catch (RuntimeException | JsonProcessingException ex) {
            throw new SessionUnavailableException();
        }
    }

    // Reserved for the versioned client protocol. The legacy refresh endpoint must not rotate.
    boolean rotate(JwtUser user, String sid, String identityTag, String previous, String replacement) {
        if (replacement == null || !replacement.matches("[A-Za-z0-9_-]{64}") || replacement.equals(previous)) return false;
        Session session = read(user, sid).orElse(null);
        if (session == null || !session.matches(previous) || !equal(session.identityTag(), identityTag)) return false;
        var next = new Session(user.tenantId(), user.userId(), sid, identityTag, hash(replacement),
                session.createdAt(), session.expiresAt(), session.generation() + 1);
        try {
            Long result = redis().execute(ROTATE, List.of(key(user, sid)),
                    JSON.writeValueAsString(session), JSON.writeValueAsString(next));
            if (result == null) throw new SessionUnavailableException();
            return result == 1L;
        } catch (RuntimeException | JsonProcessingException ex) {
            throw new SessionUnavailableException();
        }
    }

    void revoke(JwtUser user, String sid) {
        try {
            if (redis().delete(key(user, sid)) == null) throw new SessionUnavailableException();
        } catch (RuntimeException ex) {
            throw new SessionUnavailableException();
        }
    }

    private StringRedisTemplate redis() {
        StringRedisTemplate template = provider.getIfAvailable();
        if (template == null) throw new SessionUnavailableException();
        return template;
    }

    private static boolean equal(String left, String right) {
        return right != null && MessageDigest.isEqual(left.getBytes(StandardCharsets.UTF_8),
                right.getBytes(StandardCharsets.UTF_8));
    }

    private static String hash(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
