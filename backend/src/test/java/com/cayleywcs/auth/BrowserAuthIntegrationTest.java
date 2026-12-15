package com.cayleywcs.auth;

import com.cayleywcs.common.exception.GlobalExceptionHandler;
import com.cayleywcs.config.SecurityConfig;
import com.cayleywcs.monitor.MonitorWsTicketController;
import com.cayleywcs.monitor.MonitorWsTickets;
import com.cayleywcs.openapi.ApplicationTokenFilter;
import com.cayleywcs.program.ProgramController;
import com.cayleywcs.program.ProgramService;
import com.cayleywcs.system.mapper.UserMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.Filter;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.MapPropertySource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockServletContext;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/** Real Spring MVC, Security, JWT and browser session code. No network, database or device access. */
class BrowserAuthIntegrationTest {
    private static final String ORIGIN = "https://wcs.verify.invalid";
    private static final String LOGIN = "/auth/v2/login";
    private static final String REFRESH = "/auth/v2/refresh";
    private static final String LOGOUT = "/auth/v2/logout";
    private static final String USER = "{\"user_name\":\"tester\",\"password\":\"unit-only\"}";
    private static final ObjectMapper JSON = new ObjectMapper();

    @TestConfiguration(proxyBeanMethods = false)
    @EnableWebMvc
    @EnableWebSecurity
    @Import({SecurityConfig.class, JwtAuthenticationFilter.class, AuthController.class, BrowserAuthController.class,
            BrowserActivity.class, GlobalExceptionHandler.class, MonitorWsTicketController.class, ProgramController.class})
    static class App { }

    private static final class Memory implements BrowserSessions.Store {
        final Map<String, String> rows = new ConcurrentHashMap<>();
        boolean down;
        private void check() { if (down) throw new IllegalStateException("storage diagnostics"); }
        public String get(String key) { check(); return rows.get(key); }
        public void delete(String key) { check(); rows.remove(key); }
        public boolean swap(String key, String old, String next, long deadline) {
            check();
            return old.isEmpty() ? rows.putIfAbsent(key, next) == null : rows.replace(key, old, next);
        }
    }

    private final Memory storage = new Memory();
    private final LoginUserRow user = new LoginUserRow();
    private JwtService jwt;

    JwtService signingService() { return new JwtService(UUID.randomUUID().toString()); }
    private final AnnotationConfigWebApplicationContext ctx = new AnnotationConfigWebApplicationContext();
    private final Map<String, Cookie> cookies = new HashMap<>();
    private long epoch = Instant.now().getEpochSecond();
    private String sessionId;
    private boolean disabled, databaseDown;
    private int saves;
    private Runnable afterSave = () -> {};
    private AuthService auth;
    private MockMvc mvc;

    @BeforeEach void setup() {
        jwt = signingService();
        user.setUserId(17L);
        user.setTenantId(5L);
        user.setUserNum("t17");
        user.setUserName("tester");
        user.setUserRole("admin");
        user.setUserroleId(2L);
        user.setAuthString("unit-only");
        user.setRoleRevision("v1");
        user.setUserRevision("v1");
        var clock = new Clock() {
            @Override public ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(ZoneId zone) { throw new UnsupportedOperationException(); }
            @Override public Instant instant() { return Instant.ofEpochSecond(epoch); }
        };
        var browser = new BrowserSessions(storage, clock, ORIGIN);
        var directory = (UserMapper) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{UserMapper.class}, (proxy, method, args) -> {
                    if (databaseDown) throw new DataAccessResourceFailureException("private directory error");
                    if (disabled) return null;
                    return switch (method.getName()) {
                        case "findLoginUser" -> user.getUserName().equals(args[0]) ? user : null;
                        case "findActiveUser" -> user.getTenantId().equals(args[0])
                                && user.getUserId().equals(args[1]) ? user : null;
                        default -> throw new AssertionError(method.getName());
                    };
                });
        var programs = (ProgramService) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{ProgramService.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "list", "runs" -> List.of();
                    case "detail" -> Map.of("state", "running");
                    case "save" -> {
                        saves++;
                        afterSave.run();
                        yield Map.of("id", "saved");
                    }
                    case "exportProject" -> {
                        if (!"owned".equals(args[0])) throw new IllegalArgumentException("unknown program");
                        yield Map.of("name", "owned");
                    }
                    default -> throw new AssertionError(method.getName());
                });
        // There is deliberately no classic Redis provider: a browser session must never need it.
        var noClassic = new StaticListableBeanFactory().getBeanProvider(StringRedisTemplate.class);
        auth = new AuthService(directory, new PasswordService(), jwt, new RefreshTokenStore(noClassic),
                120, 1440, browser, LoginPolicy.standalone(), null, PasswordAttemptFixture.isolated());
        var beans = new StaticListableBeanFactory();
        beans.addBean("tickets", new StringRedisTemplate() {
            @Override @SuppressWarnings("unchecked")
            public <T> T execute(RedisScript<T> script, List<String> keys, Object... args) {
                assertTrue(keys.getFirst().startsWith("cayleywcs:{monitor:v1}:ticket:"));
                assertFalse(((String) args[0]).contains("unit-only"));
                return (T) Long.valueOf(1);
            }
        });
        var tickets = new MonitorWsTickets(beans.getBeanProvider(StringRedisTemplate.class), auth, 30000);
        ctx.setServletContext(new MockServletContext());
        ctx.getEnvironment().getPropertySources().addFirst(new MapPropertySource("browser-test", Map.of(
                "CAYLEYWCS_BROWSER_ORIGIN", ORIGIN,
                "cayleywcs.security.allowed-origin-patterns", ORIGIN + ",https://other.verify.invalid")));
        ctx.addBeanFactoryPostProcessor(factory -> {
            factory.registerSingleton("browser", browser);
            factory.registerSingleton("auth", auth);
            factory.registerSingleton("applicationFilter", new ApplicationTokenFilter(null));
            factory.registerSingleton("programs", programs);
            factory.registerSingleton("tickets", tickets);
        });
        ctx.register(App.class);
        ctx.refresh();
        mvc = MockMvcBuilders.webAppContextSetup(ctx)
                .addFilters(ctx.getBean("springSecurityFilterChain", Filter.class)).build();
    }

    @AfterEach void close() { ctx.close(); }

    private static String nonce() { return UUID.randomUUID().toString().replace("-", ""); }

    private MockHttpServletRequestBuilder request(String path, String body, String id) {
        var req = post(path).contentType("application/json").content(body)
                .header("Origin", ORIGIN).header("X-Session-Request", id);
        if (!LOGIN.equals(path) && sessionId != null) req.header("X-Session-Sid", sessionId);
        if (!cookies.isEmpty()) req.cookie(cookies.values().toArray(Cookie[]::new));
        return req;
    }

    private MockHttpServletRequestBuilder app(String path, String token, String body) {
        return post(path).contentType("application/json").content(body).header("Authorization", "Bearer " + token);
    }

    private MockHttpServletRequestBuilder manual(String path, String token, String body) {
        return app(path, token, body).header("Origin", ORIGIN).header("X-Session-Activity", "user");
    }

    private JsonNode send(MockHttpServletRequestBuilder req, int status) throws Exception {
        MockHttpServletResponse res = mvc.perform(req).andReturn().getResponse();
        assertEquals(status, res.getStatus());
        if (status == 503) assertEquals("3", res.getHeader("Retry-After"));
        for (var line : res.getHeaders("Set-Cookie")) {
            assertTrue(line.contains("Secure") && line.contains("HttpOnly") && line.contains("SameSite=Strict"));
            String[] pair = line.split(";", 2)[0].split("=", 2);
            if (pair[1].isEmpty()) cookies.remove(pair[0]);
            else cookies.put(pair[0], new Cookie(pair[0], pair[1]));
        }
        var text = res.getContentAsString(StandardCharsets.UTF_8);
        assertFalse(text.contains("diagnostics") || text.contains("private directory") || text.contains("unit-only"));
        var result = JSON.readTree(text);
        if (status != 200) {
            assertEquals(status, result.path("code").asInt());
            assertTrue(result.path("data").isNull());
        }
        return result;
    }

    private String login() throws Exception {
        var result = send(request(LOGIN, USER, nonce()), 200);
        var data = result.path("data");
        assertTrue(result.path("isSuccess").asBoolean());
        assertEquals(15, data.path("expire").asInt());
        assertEquals(2, data.path("session_version").asInt());
        assertEquals(1, data.path("generation").asLong());
        assertEquals("tester", data.path("user_name").asText());
        assertEquals(17, data.path("user_id").asLong());
        assertFalse(data.has("refresh_token") || data.has("auth_string"));
        assertEquals(Set.of("__Host-wcs-device", "__Host-wcs-refresh"), cookies.keySet());
        String access = data.path("access_token").asText();
        sessionId = jwt.parseSession(access).orElseThrow().sid();
        return access;
    }

    @Test void browserAccessRotationRetryAndClassicLogout() throws Exception {
        String first = login();
        var parsed = jwt.parseSession(first).orElseThrow();
        assertTrue(BrowserSessions.isBrowser(parsed.sid()));
        var payload = JSON.readTree(Base64.getUrlDecoder().decode(first.split("[.]")[1]));
        assertEquals(900, payload.get("exp").asLong() - payload.get("iat").asLong());
        assertTrue(send(app("/program/list", first, "{}"), 200).path("isSuccess").asBoolean());
        var grant = auth.grant(first).orElseThrow();
        assertTrue(auth.accepts(grant));
        assertEquals(43, send(app("/monitor/ws-ticket", first, "{}"), 200).at("/data/ticket").asText().length());
        assertTrue(auth.refreshToken(new RefreshTokenRequest(first, cookies.get("__Host-wcs-refresh").getValue())).isEmpty());

        var previous = new HashMap<>(cookies);
        String request = nonce();
        epoch += 16 * 60;
        var refreshed = send(request(REFRESH, "{}", request), 200).path("data");
        String next = refreshed.path("access_token").asText();
        assertFalse(first.equals(next));
        assertTrue(parsed.sid().equals(jwt.parseSession(next).orElseThrow().sid()));
        assertEquals(2, refreshed.path("generation").asLong());
        cookies.putAll(previous);
        send(request(REFRESH, "{}", nonce()), 409);
        assertTrue(next.equals(send(request(REFRESH, "{}", request), 200).at("/data/access_token").asText()));
        assertTrue(send(app("/logout", next, "{}"), 200).path("data").asBoolean());
        assertFalse(auth.accepts(grant));
        send(app("/monitor/ws-ticket", first, "{}"), 401);
        send(request(REFRESH, "{}", nonce()), 401);
    }

    @Test void aBrowserBearerDoesNotAuthenticateApplicationCalls() throws Exception {
        String browser = login();
        for (String path : List.of("/system/token", "/open/task/query")) {
            var response = mvc.perform(app(path, browser, "{}")).andReturn().getResponse();
            assertEquals(200, response.getStatus());
            var body = JSON.readTree(response.getContentAsByteArray());
            assertEquals(100004, body.path("errcode").asInt());
            assertTrue(body.path("data").isNull());
        }
        send(app("/program/list", "x".repeat(43), "{}"), 401);
    }

    @Test void cookieCannotRefreshOrEndADifferentBrowserLogin() throws Exception {
        String earlier = login();
        String prior = sessionId;
        String current = login();
        assertFalse(prior.equals(sessionId));
        for (String path : List.of(REFRESH, LOGOUT)) {
            send(request(path, "{}", nonce()).with(req -> {
                req.removeHeader("X-Session-Sid");
                return req;
            }), 401);
            send(request(path, "{}", nonce()).header("X-Session-Sid", sessionId), 401);
            send(request(path, "{}", nonce()).with(req -> {
                req.removeHeader("X-Session-Sid");
                req.addHeader("X-Session-Sid", prior);
                return req;
            }), 401);
        }
        assertTrue(auth.authenticate(earlier).isPresent());
        assertTrue(auth.authenticate(current).isPresent());
        assertEquals(2, send(request(REFRESH, "{}", nonce()), 200).at("/data/generation").asInt());
        assertTrue(send(request(LOGOUT, "{}", nonce()), 200).path("data").asBoolean());
        assertTrue(auth.authenticate(earlier).isPresent());
        assertTrue(auth.authenticate(current).isEmpty());
    }

    @Test void onlySuccessfulInteractiveExportCountsAsActivity() throws Exception {
        String access = login();
        long started = epoch;
        epoch += 86400;
        send(app("/program/list", access, "{}"), 200);
        send(app("/monitor/ws-ticket", access, "{}"), 200);
        send(app("/program/export", access, "{\"programId\":\"owned\"}"), 200);
        assertFalse(send(manual("/program/export", access, "{\"programId\":\"unknown\"}"), 200)
                .path("isSuccess").asBoolean());
        var renewed = send(request(REFRESH, "{}", nonce()), 200).path("data");
        assertEquals(started + 7 * 86400, renewed.path("idle_expires_at").asLong());
        assertTrue(send(manual("/program/export", renewed.path("access_token").asText(),
                "{\"programId\":\"owned\"}"), 200).path("isSuccess").asBoolean());
        var after = send(request(REFRESH, "{}", nonce()), 200).path("data");
        assertEquals(epoch + 7 * 86400, after.path("idle_expires_at").asLong());
        assertEquals(started + 30 * 86400, after.path("absolute_expires_at").asLong());
        assertTrue(send(request(LOGOUT, "{}", nonce()), 200).path("data").asBoolean());
        assertTrue(cookies.isEmpty());
        send(app("/program/list", access, "{}"), 401);
    }

    @Test void passiveRequestsAndAmbiguousHintsDoNotExtendIdleEvenWithAValidBearer() throws Exception {
        String access = login();
        long started = epoch;
        epoch += 86400;
        for (String path : List.of("/program/runs", "/program/detail", "/monitor/ws-ticket"))
            send(manual(path, access, "{}"), 200);
        send(app("/program/list", access, "{}").header("Origin", ORIGIN), 200);
        send(app("/program/list", access, "{}").header("X-Session-Activity", "user"), 200);
        send(app("/program/list", access, "{}").header("X-Session-Activity", "user")
                .header("Origin", "https://other.verify.invalid"), 200);
        send(manual("/program/list", access, "{}").header("X-Session-Activity", "user"), 200);
        send(manual("/program/list", access, "{}").header("Origin", ORIGIN), 200);
        send(manual("/program/list", access, "{}").queryParam("activity", "user"), 200);
        var unchanged = send(request(REFRESH, "{}", nonce()), 200).path("data");
        assertEquals(started + 7 * 86400, unchanged.path("idle_expires_at").asLong());
        epoch = started + 7 * 86400;
        send(manual("/program/save", access, "{}"), 401);
        assertEquals(0, saves);
    }

    @Test void manualReadAndWriteExtendOnlyTheCurrentLogin() throws Exception {
        var earlier = login();
        long started = epoch;
        var access = login();
        epoch += 86400;
        assertTrue(send(manual("/program/list", access, "{}"), 200).at("/data").isArray());
        assertEquals(epoch + 7 * 86400, send(request(REFRESH, "{}", nonce()), 200).at("/data/idle_expires_at").asLong());
        epoch += 86400;
        assertEquals("saved", send(manual("/program/save", access, "{}"), 200).at("/data/id").asText());
        assertEquals(epoch + 7 * 86400, send(request(REFRESH, "{}", nonce()), 200).at("/data/idle_expires_at").asLong());
        assertEquals(1, saves);
        epoch = started + 7 * 86400;
        send(manual("/program/list", earlier, "{}"), 401);
        send(app("/program/list", access, "{}"), 200);
    }

    @Test void roleChangeDuringWriteRevokesSessionAndCannotReplayCommittedWork() throws Exception {
        String access = login();
        afterSave = () -> user.setRoleRevision("changed");
        epoch += 60;
        assertTrue(send(manual("/program/save", access, "{}"), 200).path("isSuccess").asBoolean());
        assertTrue(storage.rows.isEmpty());
        user.setRoleRevision("v1");
        send(manual("/program/save", access, "{}"), 401);
        send(request(REFRESH, "{}", nonce()), 401);
        assertEquals(1, saves);
    }

    @Test void activityStorageFailureAfterCommitPreservesTheResultButNotTheIdleExtension() throws Exception {
        String access = login();
        long started = epoch;
        epoch += 60;
        afterSave = () -> storage.down = true;
        assertEquals("saved", send(manual("/program/save", access, "{}"), 200).at("/data/id").asText());
        send(manual("/program/save", access, "{}"), 503);
        storage.down = false;
        assertEquals(started + 7 * 86400, send(request(REFRESH, "{}", nonce()), 200).at("/data/idle_expires_at").asLong());
        assertEquals(1, saves);
    }

    @Test void inactivityAndMissingSessionInvalidateAccessAndTicketGrants() throws Exception {
        String first = login();
        var live = auth.grant(first).orElseThrow();
        epoch += 7 * 86400;
        send(app("/program/list", first, "{}"), 401);
        assertFalse(auth.accepts(live));
        send(request(REFRESH, "{}", nonce()), 401);
        String second = login();
        storage.rows.clear();
        send(app("/monitor/ws-ticket", second, "{}"), 401);
        send(request(REFRESH, "{}", nonce()), 401);
    }

    @Test void rejectsMalformedAndMixedRequestsBeforeIssuance() throws Exception {
        for (String invalid : List.of("{}", "[]", USER + "{}", USER.replace("}", ",\"token\":\"x\"}"),
                USER.replace("}", ",\"user_name\":\"x\"}"))) {
            send(request(LOGIN, invalid, nonce()), 400);
        }
        send(request(LOGIN, USER.replace("unit-only", "wrong"), nonce()), 401);
        send(request(LOGIN, USER, nonce()).header("Authorization", "Bearer malformed"), 400);
        send(request(LOGIN, USER, nonce()).header("Origin", ORIGIN), 403);
        send(request(LOGIN, USER, nonce()).queryParam("sid", "invalid"), 400);
        send(request(REFRESH, "{\"refresh_token\":\"x\"}", nonce()), 400);
        send(request(LOGOUT, "{\"device\":\"x\"}", nonce()), 400);
        send(request("/auth/v2/other", "{}", nonce()).with(r -> {r.removeHeader("Origin");return r;}), 401);
        assertTrue(cookies.isEmpty() && storage.rows.isEmpty());
    }

    @Test void authorizationChangesAndFailuresNeverFallBackToOldProtocol() throws Exception {
        String token = login();
        storage.down = true;
        send(app("/program/list", token, "{}"), 503);
        send(request(REFRESH, "{}", nonce()), 503);
        storage.down = false;
        databaseDown = true;
        send(request(LOGIN, USER, nonce()), 503);
        send(request(REFRESH, "{}", nonce()), 503);
        send(app("/monitor/ws-ticket", token, "{}"), 503);
        databaseDown = false;
        user.setRoleRevision("v2");
        send(app("/program/list", token, "{}"), 401);
        assertTrue(storage.rows.isEmpty());
        token = login();
        disabled = true;
        send(request(REFRESH, "{}", nonce()), 401);
        disabled = false;
        send(app("/program/list", token, "{}"), 401);
        token = login();
        user.setAuthString("rotated");
        send(request(REFRESH, "{}", nonce()), 401);
        send(app("/program/list", token, "{}"), 401);
    }
}
