package com.cayleywcs.monitor;

import com.cayleywcs.auth.*;
import com.cayleywcs.system.mapper.UserMapper;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;

import static org.junit.jupiter.api.Assertions.*;

/** Offline-only directory and Redis script model. Login, JWT, grant binding and session checks are real. */
@TestConfiguration(proxyBeanMethods = false)
class MonitorSecurityFixture {
    static final LoginRequest LOGIN = new LoginRequest("monitor", "unit-test");
    final LoginUserRow user = new LoginUserRow();
    final MemoryRedis redis = new MemoryRedis();
    volatile boolean disabled;
    volatile CountDownLatch stalled;

    MonitorSecurityFixture() {
        user.setUserId(12L);
        user.setTenantId(1L);
        user.setUserroleId(1L);
        user.setUserRole("admin");
        user.setUserName(LOGIN.userName());
        user.setUserNum("m12");
        user.setAuthString(LOGIN.password());
        user.setUserRevision("1");
        user.setRoleRevision("1");
    }

    @Bean @Primary MemoryRedis testTicketRedis() {
        return redis;
    }

    @Bean @Primary AuthService testMonitorAuth(JwtService jwt) {
        return authAt(jwt, LoginPolicy.standalone());
    }

    AuthService authAt(JwtService jwt, LoginPolicy policy) {
        var mapper = (UserMapper) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{UserMapper.class}, (proxy, method, args) -> {
                    if (method.getName().equals("findLoginUser")) return disabled ? null : user;
                    if (method.getName().equals("findActiveUser")) {
                        var gate = stalled;
                        if (gate != null) gate.await();
                        return disabled ? null : user;
                    }
                    throw new AssertionError(method.getName());
                });
        return new AuthService(mapper, new PasswordService(), jwt, new RefreshTokenStore(provider()),
                15, 1440, null, policy, null, PasswordAttemptFixture.isolated());
    }

    org.springframework.beans.factory.ObjectProvider<StringRedisTemplate> provider() {
        var beans = new StaticListableBeanFactory();
        beans.addBean("redis", redis);
        return beans.getBeanProvider(StringRedisTemplate.class);
    }

    @SuppressWarnings("unchecked")
    static final class MemoryRedis extends StringRedisTemplate {
        final ConcurrentHashMap<String, String> data = new ConcurrentHashMap<>();
        volatile boolean down;
        volatile boolean full;

        @Override public void afterPropertiesSet() { }

        void check() {
            if (down) throw new RedisConnectionFailureException("offline");
        }

        @Override public ValueOperations<String, String> opsForValue() {
            return (ValueOperations<String, String>) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[]{ValueOperations.class}, (proxy, method, args) -> {
                        check();
                        return switch (method.getName()) {
                            case "setIfAbsent" -> data.putIfAbsent((String) args[0], (String) args[1]) == null;
                            case "get" -> data.get(args[0]);
                            default -> throw new AssertionError(method.getName());
                        };
                    });
        }

        @Override public Boolean delete(String key) {
            check();
            return data.remove(key) != null;
        }

        @Override public <T> T execute(RedisScript<T> script, List<String> keys, Object... args) {
            check();
            assertEquals(2, keys.size());
            assertEquals("cayleywcs:{monitor:v1}:pending", keys.getLast());
            if (args.length == 0) {
                assertTrue(script.getScriptAsString().contains("GETDEL"));
                return (T) data.remove(keys.getFirst());
            }
            assertTrue(script.getScriptAsString().contains("ZREMRANGEBYSCORE"));
            assertEquals("2048", args[2]);
            long ttl = Long.parseLong((String) args[1]);
            assertTrue(ttl > 0 && ttl <= 30_000);
            if (full) return (T) Long.valueOf(0);
            return (T) Long.valueOf(data.putIfAbsent(keys.getFirst(), (String) args[0]) == null ? 1 : -1);
        }
    }
}
