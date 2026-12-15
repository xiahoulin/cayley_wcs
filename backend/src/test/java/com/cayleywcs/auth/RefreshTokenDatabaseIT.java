package com.cayleywcs.auth;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.cayleywcs.common.exception.GlobalExceptionHandler;
import com.cayleywcs.config.MybatisPlusConfig;
import com.cayleywcs.system.mapper.UserMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** Explicit -Dtest=RefreshTokenDatabaseIT only. No application startup, schedulers or device adapters. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RefreshTokenDatabaseIT {
    private static final String DATABASE = "wcs_auth_test";
    private final String signingKey = UUID.randomUUID().toString();
    private JdbcTemplate db;
    private Node a, b;
    private LoginRequest credentials;

    private record Settings(int pgPort, int redisPort, String user, String database,
                            String password, String redisPassword, String redisRunId) {
        void check() {
            assertEquals(DATABASE, user);
            assertEquals(DATABASE, database);
            assertTrue(pgPort > 10000 && pgPort <= 65535 && redisPort > 10000 && redisPort <= 65535);
            assertNotEquals(pgPort, redisPort);
            assertTrue(password != null && password.length() >= 32);
            assertTrue(redisPassword != null && redisPassword.length() >= 32 && !password.equals(redisPassword));
            assertTrue(redisRunId != null && redisRunId.matches("[0-9a-f]{40}"));
        }

        DriverManagerDataSource source(String name) {
            return new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:" + pgPort + "/" + name,
                    DATABASE, password);
        }
    }

    @BeforeAll void start() throws Exception {
        var file = Objects.requireNonNull(System.getenv("CAYLEYWCS_AUTH_IT_FILE"),
                "Requires disposable loopback PostgreSQL and Redis via CAYLEYWCS_AUTH_IT_FILE");
        var settings = new ObjectMapper().readValue(Path.of(file).toFile(), Settings.class);
        settings.check();
        var root = new JdbcTemplate(settings.source(DATABASE));
        assertTrue(Boolean.TRUE.equals(root.queryForObject(
                "select current_user = ? and current_database() = ?", Boolean.class, DATABASE, DATABASE)));
        String fresh = "wcs_auth_it_" + UUID.randomUUID().toString().replace("-", "");
        root.execute("create database " + fresh);
        db = new JdbcTemplate(settings.source(fresh));
        var flyway = Flyway.configure().dataSource(db.getDataSource()).locations("classpath:db/migration").load();
        assertTrue(flyway.migrate().migrationsExecuted > 0);
        assertEquals(0, flyway.migrate().migrationsExecuted);
        a = new Node(settings, fresh);
        b = new Node(settings, fresh);
    }

    @AfterAll void close() {
        if (a != null) a.connection.destroy();
        if (b != null) b.connection.destroy();
    }

    @BeforeEach void account() {
        String name = UUID.randomUUID().toString();
        credentials = new LoginRequest(name, UUID.randomUUID().toString());
        db.update("insert into wcs_userrole (role_name, tenant_id) values (?, 5)", name);
        db.update("""
                insert into wcs_user (user_name, user_num, user_role, tenant_id, auth_string)
                values (?, ?, ?, 5, ?)
                """, name, name, name, PasswordService.encodeNew(credentials.password()));
    }

    private final class Node {
        final JwtService jwt = new JwtService(signingKey);
        final LettuceConnectionFactory connection;
        final StringRedisTemplate redis;
        final RefreshTokenStore store;
        final AuthService auth;
        volatile CyclicBarrier beforeScript;

        Node(Settings settings, String database) throws Exception {
            var config = new MybatisConfiguration();
            config.addMapper(UserMapper.class);
            var factory = new MybatisSqlSessionFactoryBean();
            factory.setConfiguration(config);
            factory.setDataSource(settings.source(database));
            factory.setPlugins(new MybatisPlusConfig().mybatisPlusInterceptor());
            var users = new SqlSessionTemplate(factory.getObject()).getMapper(UserMapper.class);

            var endpoint = new RedisStandaloneConfiguration("127.0.0.1", settings.redisPort());
            endpoint.setPassword(settings.redisPassword());
            connection = new LettuceConnectionFactory(endpoint);
            connection.afterPropertiesSet();
            try {
                redis = new StringRedisTemplate(connection) {
                    @Override public <T> T execute(RedisScript<T> script, List<String> keys, Object... args) {
                        // Both JVM-side reads must finish before either real Redis script executes.
                        var barrier = beforeScript;
                        if (barrier != null) {
                            try {
                                barrier.await(5, TimeUnit.SECONDS);
                            } catch (Exception e) {
                                throw new AssertionError("CAS contender did not arrive", e);
                            }
                        }
                        return super.execute(script, keys, args);
                    }
                };
                String actual = redis.execute((RedisCallback<String>) c ->
                        c.serverCommands().info("server").getProperty("run_id"));
                assertTrue(settings.redisRunId().equals(actual), "Unexpected Redis instance");
                var beans = new StaticListableBeanFactory();
                beans.addBean("redis", redis);
                store = new RefreshTokenStore(beans.getBeanProvider(StringRedisTemplate.class));
                auth = new AuthService(users, new PasswordService(), jwt, store, 15, 1440,
                        null, LoginPolicy.standalone(), null, PasswordAttemptFixture.isolated());
            } catch (RuntimeException | Error ex) {
                connection.destroy();
                throw ex;
            }
        }

        LoginResponse login() {
            return auth.login(credentials).orElseThrow();
        }

        void rejects(LoginResponse pair) {
            assertTrue(auth.authenticate(pair.accessToken()).isEmpty());
            assertTrue(auth.refreshToken(request(pair)).isEmpty());
        }
    }

    private RefreshTokenRequest request(LoginResponse pair) {
        return new RefreshTokenRequest(pair.accessToken(), pair.refreshToken());
    }

    private String key(LoginResponse pair) {
        var session = a.jwt.parseSession(pair.accessToken()).orElseThrow();
        return "cayleywcs:session:v2:5:" + pair.userId() + ":" + session.sid();
    }

    @Test void sharedSessionsRespectLogoutDeletionAndRedisExpiry() throws Exception {
        var first = a.login();
        var second = b.login();
        String raw = b.redis.opsForValue().get(key(first));
        assertNotNull(raw);
        assertFalse(raw.contains(first.refreshToken()) || raw.contains(credentials.password()));
        assertTrue(b.auth.refreshToken(new RefreshTokenRequest(first.accessToken(), second.refreshToken())).isEmpty());
        var renewed = b.auth.refreshToken(request(first)).orElseThrow();
        assertTrue(a.auth.authenticate(renewed).isPresent());
        assertTrue(b.auth.logout(renewed));
        a.rejects(first);
        assertTrue(a.auth.authenticate(second.accessToken()).isPresent());
        assertTrue(a.redis.delete(key(second)));
        b.rejects(second);

        var third = a.login();
        var key = key(third);
        assertTrue(b.redis.expire(key, Duration.ofMillis(150)));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        while (a.redis.hasKey(key) && System.nanoTime() < deadline) Thread.sleep(20);
        assertFalse(a.redis.hasKey(key));
        a.rejects(third);
        b.rejects(third);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void disablingThenReenablingAccountOrRoleInvalidatesEvenUnobservedSessions(boolean role) {
        var live = a.login();
        var idle = b.login();
        String update = role ? "update wcs_userrole set is_valid = ? where id = ?"
                : "update wcs_user set is_valid = ? where id = ?";
        long id = role ? live.userroleId() : live.userId();
        assertEquals(1, db.update(update, false, id));
        assertTrue(b.auth.login(credentials).isEmpty());
        b.rejects(live);
        assertEquals(1, db.update(update, true, id));
        assertTrue(a.auth.refreshToken(request(idle)).isEmpty());
        b.rejects(idle);
        a.rejects(live);
        assertTrue(a.auth.authenticate(b.login().accessToken()).isPresent());
    }

    @Test void changingPasswordRevokesPreviousSession() {
        var first = a.login();
        var next = new LoginRequest(credentials.userName(), UUID.randomUUID().toString());
        assertEquals(1, db.update("update wcs_user set auth_string = ? where id = ?",
                PasswordService.encodeNew(next.password()), first.userId()));
        b.rejects(first);
        assertTrue(a.auth.login(credentials).isEmpty());
        assertTrue(b.auth.login(next).isPresent());
    }

    @Test void realRedisCasAdmitsExactlyOneWriterAndKeepsOriginalDeadline() throws Exception {
        var pair = a.login();
        var access = a.jwt.parseSession(pair.accessToken()).orElseThrow();
        var current = a.store.read(access.user(), access.sid()).orElseThrow();
        String left = a.jwt.generateRefreshToken(), right = b.jwt.generateRefreshToken();
        assertTrue(a.redis.expire(key(pair), Duration.ofSeconds(45)));
        long remaining = a.redis.getExpire(key(pair), TimeUnit.MILLISECONDS);
        a.beforeScript = b.beforeScript = new CyclicBarrier(2);
        boolean won;
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> a.store.rotate(access.user(), access.sid(), current.identityTag(),
                    pair.refreshToken(), left));
            var second = pool.submit(() -> b.store.rotate(access.user(), access.sid(), current.identityTag(),
                    pair.refreshToken(), right));
            won = first.get(10, TimeUnit.SECONDS);
            assertNotEquals(won, second.get(10, TimeUnit.SECONDS));
        } finally {
            a.beforeScript = b.beforeScript = null;
        }
        var after = b.store.read(access.user(), access.sid()).orElseThrow();
        long ttl = b.redis.getExpire(key(pair), TimeUnit.MILLISECONDS);
        assertTrue(ttl > 0 && ttl <= remaining);
        assertEquals(current.expiresAt(), after.expiresAt());
        assertEquals(2, after.generation());
        assertTrue(after.matches(won ? left : right));
        assertFalse(after.matches(won ? right : left));
        assertFalse(a.store.rotate(access.user(), access.sid(), current.identityTag(), pair.refreshToken(), left));
        assertTrue(b.auth.refreshToken(request(pair)).isEmpty());
        assertTrue(a.auth.refreshToken(new RefreshTokenRequest(pair.accessToken(), won ? left : right)).isEmpty());
    }

    @Test void lostConnectionAndRedisCommandErrorsNeverUseInProcessState() {
        var first = a.login();
        a.connection.stop();
        try {
            var ex = assertThrows(SessionUnavailableException.class, () -> a.auth.authenticate(first.accessToken()));
            var response = new GlobalExceptionHandler().handleSessionUnavailable(ex);
            assertEquals(503, response.getStatusCode().value());
            assertEquals("3", response.getHeaders().getFirst("Retry-After"));
            assertThrows(SessionUnavailableException.class, () -> a.auth.refreshToken(request(first)));
            assertThrows(SessionUnavailableException.class, () -> a.auth.logout(first.accessToken()));
            assertThrows(SessionUnavailableException.class, a::login);
            assertTrue(b.auth.authenticate(first.accessToken()).isPresent());
        } finally {
            a.connection.start();
        }
        assertTrue(a.auth.authenticate(first.accessToken()).isPresent());
        // A real WRONGTYPE response exercises the driver path, distinct from a local connection failure.
        String key = key(first);
        assertTrue(b.redis.delete(key));
        b.redis.opsForList().rightPush(key, "it");
        try {
            assertThrows(SessionUnavailableException.class, () -> a.auth.refreshToken(request(first)));
            assertThrows(SessionUnavailableException.class, () -> b.auth.authenticate(first.accessToken()));
        } finally {
            b.redis.delete(key);
        }
        a.rejects(first);
    }
}
