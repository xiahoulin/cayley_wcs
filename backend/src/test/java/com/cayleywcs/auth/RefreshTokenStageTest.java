package com.cayleywcs.auth;

import com.cayleywcs.common.exception.GlobalExceptionHandler;
import com.cayleywcs.system.mapper.UserMapper;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.io.TempDir;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;

import static org.junit.jupiter.api.Assertions.*;

/** No external service. Two independent nodes share just this model of Redis and the directory. */
class RefreshTokenStageTest {
    private static final String PASSWORD = "unit-test";
    private final SharedRedis redis = new SharedRedis();
    private static final String SECRET = "isolated-signing-key-for-wcs-unit-tests";
    private final JwtService jwt = new JwtService(SECRET);
    private final LoginUserRow user = new LoginUserRow();
    private boolean disabled;

    RefreshTokenStageTest() {
        user.setTenantId(5L);
        user.setUserId(17L);
        user.setUserroleId(2L);
        user.setUserNum("A17");
        user.setUserName("tester");
        user.setUserRole("admin");
        user.setAuthString(PASSWORD);
        user.setUserRevision("18");
        user.setRoleRevision("42");
    }

    private RefreshTokenStore store() {
        return new RefreshTokenStore(new StaticListableBeanFactory(Map.of("redis",redis))
                .getBeanProvider(StringRedisTemplate.class));
    }

    private AuthService node() { return node(jwt); }

    private AuthService node(JwtService signing) {
        UserMapper directory = (UserMapper) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{UserMapper.class}, (proxy,m,args) -> switch (m.getName()) {
                    case "findLoginUser" -> disabled || !args[0].equals(user.getUserName()) ? null : user;
                    case "findActiveUser" -> disabled || !args[0].equals(user.getTenantId())
                            || !args[1].equals(user.getUserId()) ? null : user;
                    default -> throw new AssertionError(m.getName());
                });
        return new AuthService(directory,new PasswordService(),signing,store(),120,1440,
                null, LoginPolicy.standalone(), null, PasswordAttemptFixture.isolated());
    }

    private LoginResponse login(AuthService node) {
        return node.login(new LoginRequest("tester",PASSWORD)).orElseThrow();
    }

    private RefreshTokenRequest request(LoginResponse pair) {
        return new RefreshTokenRequest(pair.accessToken(),pair.refreshToken());
    }

    @AfterEach void clear() { SecurityContextHolder.clearContext(); }

    @Test void rollingSwitchRespectsRevocationAndCapsMonitorGrants(@TempDir Path dir) throws Exception {
        WcsTestKeys.create(dir);
        long until = Instant.now().getEpochSecond() + 90;
        var publishingKeys = BusinessJwtKeys.load("wcs", "PUBLISH", dir.toString(), "", 0);
        var publishing = node(new JwtService(SECRET, publishingKeys));
        var rollingJwt = new JwtService(SECRET, WcsTestKeys.rsa(dir, until));
        var rolling = node(rollingJwt);
        var strict = node(new JwtService(SECRET, WcsTestKeys.rsa(dir, 0)));
        var initial = login(publishing);
        String hs = initial.accessToken();
        var oldGrant = publishing.grant(hs).orElseThrow();
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        String oldWire = json.writeValueAsString(oldGrant);
        assertFalse(oldWire.contains("rsaSigned"));
        assertTrue(rolling.accepts(json.readValue(oldWire, AuthService.SessionGrant.class)));
        assertFalse(strict.accepts(oldGrant));
        assertTrue(jwt.parse(hs).isPresent());
        assertTrue(strict.authenticate(hs).isEmpty());
        assertTrue(strict.refreshToken(request(initial)).isEmpty());
        assertEquals(until * 1000L, rolling.grant(hs).orElseThrow().expiresAtMillis());

        String switched = rolling.refreshToken(request(initial)).orElseThrow();
        var claims = publishingKeys.verify(switched, Instant.now().getEpochSecond(), false);
        assertNotNull(claims);
        assertEquals("17", claims.get("sub"));
        assertEquals(17, claims.get("user_id"));
        assertEquals(5, claims.get("tenant_id"));
        assertEquals(2, claims.get("userrole_id"));
        assertEquals(oldGrant.sid(), claims.get("sid"));
        assertTrue(jwt.parse(switched).isEmpty());
        assertEquals(user.identity(), publishing.authenticate(switched).orElseThrow());
        var current = rolling.grant(switched).orElseThrow();
        assertTrue(current.rsaSigned());
        assertTrue(current.expiresAtMillis() > until * 1000L);
        assertTrue(strict.accepts(json.readValue(json.writeValueAsBytes(current), AuthService.SessionGrant.class)));
        assertTrue(strict.refreshToken(new RefreshTokenRequest(switched, initial.refreshToken())).isPresent());
        assertFalse(node().accepts(current));
        user.setRoleRevision("43");
        assertFalse(strict.accepts(current));
        assertTrue(rolling.authenticate(hs).isEmpty());
        assertTrue(publishing.authenticate(switched).isEmpty());
    }

    @Test @SuppressWarnings("deprecation")
    void oldSidlessAccessRequiresBothCompatibilityWindowsAndNeverGrantsRefresh(@TempDir Path dir) throws Exception {
        WcsTestKeys.create(dir);
        long now = Instant.now().getEpochSecond();
        var allowed = new JwtService(SECRET, WcsTestKeys.rsa(dir, now + 60));
        var closed = new JwtService(SECRET, WcsTestKeys.rsa(dir, now - 1));
        for (var service : List.of(jwt, allowed, closed)) {
            org.springframework.test.util.ReflectionTestUtils.setField(service, "legacyAccessUntil", now + 120);
        }
        String legacy = jwt.generateToken(user.identity(), 3);
        assertEquals((now + 60) * 1000L, allowed.parseSession(legacy).orElseThrow().expiresAtMillis());
        assertTrue(closed.parse(legacy).isEmpty());
        assertThrows(IllegalStateException.class, () -> allowed.generateToken(user.identity(), 3));
        assertTrue(node(allowed).grant(legacy).isEmpty());
        assertTrue(node(allowed).refreshToken(new RefreshTokenRequest(legacy, login(node()).refreshToken())).isEmpty());
        org.springframework.test.util.ReflectionTestUtils.setField(allowed, "legacyAccessUntil", 0L);
        assertTrue(allowed.parse(legacy).isEmpty());
    }

    @Test void aSignedBusinessTokenAloneCannotCreateALoginOrChangeSessionFamily(@TempDir Path dir) throws Exception {
        WcsTestKeys.create(dir);
        var keys = WcsTestKeys.rsa(dir, Instant.now().getEpochSecond() + 60);
        var signer = new JwtService(SECRET, keys);
        var service = node(signer);
        String orphan = signer.issue(user.identity(), 10, jwt.generateRefreshToken());
        assertTrue(signer.parse(orphan).isPresent());
        assertTrue(service.authenticate(orphan).isEmpty());
        var pair = login(service);
        String browser = signer.issueBrowser(user.identity(), "b2." + "w".repeat(43));
        assertTrue(service.refreshToken(new RefreshTokenRequest(browser, pair.refreshToken())).isEmpty());
        assertTrue(service.authenticate(browser).isEmpty());
        long now = Instant.now().getEpochSecond();
        var body = new java.util.HashMap<String, Object>(keys.verify(pair.accessToken(), now, false));
        for (String field : List.of("user_num", "user_name", "user_role")) {
            var invalid = new java.util.HashMap<>(body);
            invalid.remove(field);
            assertTrue(signer.parse(keys.sign(invalid)).isEmpty());
        }
        body.put("sid", "not-a-wcs-session");
        assertTrue(signer.parse(keys.sign(body)).isEmpty());
        assertTrue(service.authenticate(pair.refreshToken()).isEmpty());
        assertTrue(service.authenticate("a".repeat(43)).isEmpty());
        assertTrue(service.logout(pair.accessToken()));
        assertTrue(service.authenticate(pair.accessToken()).isEmpty());
        assertThrows(IllegalStateException.class, () -> new JwtService("change-me", keys));
    }

    @Test void sessionsAreIndependentAndLegacyResponseDoesNotRotate() {
        var a = node();
        var b = node();
        assertTrue(a.login(new LoginRequest("tester","wrong")).isEmpty());
        var first = login(a);
        var second = login(b);
        var sid = jwt.parseSession(first.accessToken()).orElseThrow().sid();
        assertNotNull(sid);
        assertNotEquals(sid,jwt.parseSession(second.accessToken()).orElseThrow().sid());
        assertTrue(redis.data.containsKey("cayleywcs:session:v2:5:17:" + sid));
        assertFalse(redis.data.toString().contains(first.refreshToken()));
        assertFalse(redis.data.toString().contains(PASSWORD));
        assertTrue(a.refreshToken(new RefreshTokenRequest(first.accessToken(),second.refreshToken())).isEmpty());
        assertTrue(a.refreshToken(new RefreshTokenRequest(first.accessToken(),null)).isEmpty());
        var reply = new AuthController(b).refreshToken(request(first));
        assertTrue(reply.success());
        String renewed = reply.data();
        assertEquals(sid,jwt.parseSession(renewed).orElseThrow().sid());
        assertTrue(a.refreshToken(new RefreshTokenRequest(renewed,first.refreshToken())).isPresent());
        assertTrue(new AuthController(b).logout("Bearer " + renewed).success());
        assertTrue(a.authenticate(first.accessToken()).isEmpty());
        assertTrue(a.refreshToken(request(first)).isEmpty());
        assertTrue(node().refreshToken(new RefreshTokenRequest(renewed,first.refreshToken())).isEmpty());
        assertTrue(node().refreshToken(request(second)).isPresent());
    }

    @Test void sharedStateMissMismatchAndFailureNeverRecoverAnOldCopy() {
        var a=node();
        var b=node();
        var pair=login(a);
        var key=redis.data.keySet().iterator().next();
        var state=redis.data.remove(key);
        assertTrue(a.refreshToken(request(pair)).isEmpty());
        assertTrue(b.authenticate(pair.accessToken()).isEmpty());
        var other=login(b);
        redis.data.put(key,redis.data.values().iterator().next());
        assertTrue(a.refreshToken(request(pair)).isEmpty());
        redis.data.put(key,state);
        redis.down=true;
        assertThrows(SessionUnavailableException.class, () -> login(a));
        assertThrows(SessionUnavailableException.class, () -> b.logout(other.accessToken()));
        var failure=assertThrows(SessionUnavailableException.class, () -> a.refreshToken(request(pair)));
        var response=new GlobalExceptionHandler().handleSessionUnavailable(failure);
        assertEquals(503,response.getStatusCode().value());
        assertEquals("3",response.getHeaders().getFirst("Retry-After"));
        assertFalse(response.getBody().errorMessage().contains("offline"));
    }

    @Test void expiryAndAccountChangesCannotAuthorizeRefresh() {
        var a=node();
        var pair=login(a);
        var sid=jwt.parseSession(pair.accessToken()).orElseThrow().sid();
        for (String access : List.of(jwt.issue(user.identity(),-1,sid),
                jwt.issue(user.identity(),0,sid),pair.accessToken()+".",pair.accessToken()+"x")) {
            assertTrue(a.refreshToken(new RefreshTokenRequest(access,pair.refreshToken())).isEmpty());
        }
        assertTrue(store().read(new JwtUser(17L,"A17","tester","admin",6L,2L),sid).isEmpty());
        disabled=true;
        assertTrue(a.refreshToken(request(pair)).isEmpty());
        disabled=false;
        assertTrue(node().authenticate(pair.accessToken()).isEmpty());
        var changedRole=login(a);
        user.setRoleRevision("43");
        assertTrue(node().authenticate(changedRole.accessToken()).isEmpty());
        var changedPassword=login(a);
        user.setAuthString("other");
        assertTrue(node().refreshToken(request(changedPassword)).isEmpty());
        user.setAuthString(PASSWORD);
        assertTrue(a.refreshToken(request(changedPassword)).isEmpty());
        var changedUser=login(a);
        user.setUserRevision("19");
        assertTrue(node().refreshToken(request(changedUser)).isEmpty());
    }

    @Test @SuppressWarnings("deprecation") void legacyWindowNeverGrantsRefreshOrBypassesRevocation() {
        var node=node();
        var pair=login(node);
        assertThrows(IllegalStateException.class,() -> jwt.generateToken(user.identity(),2));
        org.springframework.test.util.ReflectionTestUtils.setField(jwt,"legacyAccessUntil",
                java.time.Instant.now().plusSeconds(60).getEpochSecond());
        String legacy=jwt.generateToken(user.identity(),2);
        assertTrue(node.authenticate(legacy).isPresent());
        assertTrue(node.refreshToken(new RefreshTokenRequest(legacy,pair.refreshToken())).isEmpty());
        node.logout(pair.accessToken());
        assertTrue(node.authenticate(pair.accessToken()).isEmpty());
        org.springframework.test.util.ReflectionTestUtils.setField(jwt,"legacyAccessUntil",0L);
        assertTrue(node.authenticate(legacy).isEmpty());
    }

    @Test void missingRedisBeanCannotFallBackToLocalState() {
        var missing=new RefreshTokenStore(new StaticListableBeanFactory().getBeanProvider(StringRedisTemplate.class));
        String sid=jwt.generateRefreshToken();
        assertThrows(SessionUnavailableException.class,() ->
                missing.create(user.identity(),sid,jwt.identityTag(user),jwt.generateRefreshToken(),1440));
        assertThrows(SessionUnavailableException.class,() -> missing.read(user.identity(),sid));
    }

    @Test void protectedRequestsFailClosedOnLogoutAndDependencyFailure() throws Exception {
        var a=node();
        var pair=login(a);
        var filter=new JwtAuthenticationFilter(node());
        var req=new MockHttpServletRequest("POST","/program/list");
        req.addHeader("Authorization","Bearer "+pair.accessToken());
        filter.doFilter(req,new MockHttpServletResponse(),(r,s) ->
                assertEquals(user.identity(),SecurityContextHolder.getContext().getAuthentication().getPrincipal()));
        SecurityContextHolder.clearContext();
        redis.down=true;
        var response=new MockHttpServletResponse();
        filter.doFilter(req,response,(r,s) -> fail("must not pass through"));
        assertEquals(503,response.getStatus());
        redis.down=false;
        a.logout(pair.accessToken());
        filter.doFilter(req,new MockHttpServletResponse(),(r,s) ->
                assertNull(SecurityContextHolder.getContext().getAuthentication()));
    }

    @Test void atomicRotationHasOneWinnerAndPreservesTheSessionDeadline() throws Exception {
        var a=node();
        var pair=login(a);
        var sid=jwt.parseSession(pair.accessToken()).orElseThrow().sid();
        var initial=store().read(user.identity(),sid).orElseThrow();
        var x=jwt.generateRefreshToken();
        var y=jwt.generateRefreshToken();
        redis.race=new CyclicBarrier(2);
        String winner;
        try (var workers=Executors.newFixedThreadPool(2)) {
            var first=workers.submit(() -> store().rotate(user.identity(),sid,jwt.identityTag(user),pair.refreshToken(),x));
            var second=workers.submit(() -> store().rotate(user.identity(),sid,jwt.identityTag(user),pair.refreshToken(),y));
            assertNotEquals(first.get(10,TimeUnit.SECONDS),second.get(10,TimeUnit.SECONDS));
            winner=first.get() ? x : y;
        }
        redis.race=null;
        assertFalse(store().rotate(user.identity(),sid,jwt.identityTag(user),pair.refreshToken(),jwt.generateRefreshToken()));
        assertTrue(a.refreshToken(request(pair)).isEmpty());
        var next=jwt.generateRefreshToken();
        assertTrue(store().rotate(user.identity(),sid,jwt.identityTag(user),winner,next));
        var latest=store().read(user.identity(),sid).orElseThrow();
        assertEquals(3,latest.generation());
        assertEquals(initial.expiresAt(),latest.expiresAt());
        assertEquals(initial.createdAt(),latest.createdAt());
        assertTrue(latest.matches(next));
        assertTrue(a.refreshToken(new RefreshTokenRequest(pair.accessToken(),next)).isEmpty());
        assertFalse(latest.matches(winner));
        assertTrue(node().logout(pair.accessToken()));
        assertFalse(store().rotate(user.identity(),sid,jwt.identityTag(user),next,x));
    }

    /** Emulates the conditional write, not a live Redis/script integration test. */
    @SuppressWarnings("unchecked")
    static final class SharedRedis extends StringRedisTemplate {
        final ConcurrentHashMap<String,String> data=new ConcurrentHashMap<>();
        volatile CyclicBarrier race;
        volatile boolean down;
        void check() {
            if (down) throw new RedisConnectionFailureException("offline");
        }
        @Override public ValueOperations<String,String> opsForValue() {
            return (ValueOperations<String,String>)Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{ValueOperations.class},(proxy,m,args) -> {
                    check();
                    if (m.getName().equals("setIfAbsent")) {
                        assertEquals(Duration.ofMinutes(1440),args[2]);
                        return data.putIfAbsent((String)args[0],(String)args[1]) == null;
                    }
                    if (m.getName().equals("get")) return data.get(args[0]);
                    throw new AssertionError(m.getName());
                });
        }
        @Override public Boolean delete(String key) {
            check();
            return data.remove(key)!=null;
        }
        @Override public <T> T execute(RedisScript<T> script, List<String> keys, Object... args) {
            check();
            assertTrue(script.getScriptAsString().contains("KEEPTTL"));
            assertTrue(script.getScriptAsString().contains("ARGV[1]"));
            if (race!=null) {
                try { race.await(5,TimeUnit.SECONDS); }
                catch (Exception ex) { throw new AssertionError(ex); }
            }
            return (T)Long.valueOf(data.replace(keys.getFirst(),(String)args[0],(String)args[1]) ? 1 : 0);
        }
    }
}
