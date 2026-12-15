package com.cayleywcs.monitor;

import com.cayleywcs.auth.AuthService;
import com.cayleywcs.auth.AuthService.SessionGrant;
import com.cayleywcs.auth.SessionUnavailableException;
import com.cayleywcs.common.support.CryptoSupport;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;

/** One-use grants for /ws/monitor. Redis stores a ticket digest and login binding, never a JWT. */
@Component
public class MonitorWsTickets {
    static final String RESOURCE = "/ws/monitor";
    private static final String PREFIX = "cayleywcs:{monitor:v1}:";
    private static final int MAX_PENDING = 2048;
    private static final ObjectMapper JSON = new ObjectMapper();
    // One hash slot. Guard the original outstanding-ticket cap across all issuing nodes.
    private static final DefaultRedisScript<Long> ISSUE = new DefaultRedisScript<>("""
            local now = redis.call('TIME')
            local ms = now[1] * 1000 + math.floor(now[2] / 1000)
            redis.call('ZREMRANGEBYSCORE', KEYS[2], '-inf', ms)
            if redis.call('ZCARD', KEYS[2]) >= tonumber(ARGV[3]) then return 0 end
            if not redis.call('SET', KEYS[1], ARGV[1], 'PX', ARGV[2], 'NX') then return -1 end
            redis.call('ZADD', KEYS[2], ms + tonumber(ARGV[2]), KEYS[1])
            redis.call('PEXPIRE', KEYS[2], 30000)
            return 1
            """, Long.class);
    private static final DefaultRedisScript<String> CONSUME = new DefaultRedisScript<>("""
            local value = redis.call('GETDEL', KEYS[1])
            redis.call('ZREM', KEYS[2], KEYS[1])
            return value
            """, String.class);

    private final SecureRandom random = new SecureRandom();
    private final ObjectProvider<StringRedisTemplate> redis;
    private final AuthService auth;
    private final long ttlMillis;

    public MonitorWsTickets(ObjectProvider<StringRedisTemplate> redis, AuthService auth,
            @Value("${cayleywcs.monitor.ticket-ttl-ms:30000}") long ttlMillis) {
        if (ttlMillis < 1000 || ttlMillis > 30000) throw new IllegalArgumentException("Invalid monitor ticket TTL");
        this.redis = redis;
        this.auth = auth;
        this.ttlMillis = ttlMillis;
    }

    Ticket issue(SessionGrant grant) {
        long now = System.currentTimeMillis();
        long expires = Math.min(now + ttlMillis, grant.expiresAtMillis());
        if (expires <= now) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String value = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        String digest = CryptoSupport.sha256Hex(value);
        Long result;
        try {
            String payload = JSON.writeValueAsString(new Pending(RESOURCE, digest, grant, expires));
            result = redis.getObject().execute(ISSUE, keys(digest), payload,
                    Long.toString(expires - now), Integer.toString(MAX_PENDING));
        } catch (RuntimeException | JsonProcessingException ex) {
            throw new SessionUnavailableException();
        }
        if (Long.valueOf(0).equals(result)) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS);
        if (!Long.valueOf(1).equals(result)) throw new SessionUnavailableException();
        return new Ticket(value, expires);
    }

    SessionGrant consume(String value) {
        if (value == null || !value.matches("[A-Za-z0-9_-]{43}")) return null;
        String digest = CryptoSupport.sha256Hex(value);
        Pending pending;
        try {
            String payload = redis.getObject().execute(CONSUME, keys(digest));
            if (payload == null) return null;
            pending = JSON.readValue(payload, Pending.class);
        } catch (RuntimeException | JsonProcessingException ex) {
            throw new SessionUnavailableException();
        }
        if (pending == null || !RESOURCE.equals(pending.resource()) || !digest.equals(pending.digest())
                || pending.expiresAtMillis() <= System.currentTimeMillis() || !auth.accepts(pending.grant())
                || pending.expiresAtMillis() <= System.currentTimeMillis()) return null;
        return pending.grant();
    }

    private List<String> keys(String digest) {
        return List.of(PREFIX + "ticket:" + digest, PREFIX + "pending");
    }

    public record Ticket(String ticket, long expiresAtMillis) { }
    private record Pending(String resource, String digest, SessionGrant grant, long expiresAtMillis) { }
}
