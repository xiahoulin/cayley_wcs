package com.cayleywcs.auth;

import com.cayleywcs.common.exception.GlobalExceptionHandler;
import com.cayleywcs.config.SecurityConfig;
import com.cayleywcs.openapi.ApplicationTokenFilter;
import com.cayleywcs.system.mapper.UserMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.Filter;
import jakarta.servlet.http.Cookie;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockServletContext;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/** Actual MVC, WCS auth, signed tokens, browser sessions and V3/V4 DDL. No IdP, device, network or real directory. */
class SsoAccessIntegrationTest {
    private static final String ORIGIN = "https://wcs.verify.invalid";
    private static final String ISSUER = "https://identity.verify.invalid/realms/wcs";
    private static final String LOCAL_LOGIN = "{\"user_name\":\"admin\",\"password\":\"unit\"}";
    private static final String SSO = "/auth/sso/";
    private static final String HINT = "unit.only-token.opaque";
    private static final ObjectMapper JSON = new ObjectMapper();
    private final JwtService jwt = new JwtService(UUID.randomUUID().toString());
    private final UserMapper users = mock(UserMapper.class);
    private final PasswordAttemptFixture attempts = new PasswordAttemptFixture();
    private final OidcLogin oidc = mock(OidcLogin.class);
    private final LoginUserRow admin = account(11, "admin");
    private final LoginUserRow worker = account(29, "operator");
    private final Memory shared = new Memory();
    private final BrowserSessions browser = new BrowserSessions(shared, Clock.systemUTC(), ORIGIN);
    private final RefreshTokenStageTest.SharedRedis redis = new RefreshTokenStageTest.SharedRedis();
    private final Map<String, Cookie> cookies = new HashMap<>();
    private JdbcTemplate jdbc;
    private java.sql.Connection schemaConnection;
    private AnnotationConfigWebApplicationContext context;
    private SsoMemberships memberships;
    private AuthService auth;
    private MockMvc mvc;
    private int version;

    @TestConfiguration(proxyBeanMethods = false)
    @EnableWebMvc
    @EnableWebSecurity
    @EnableTransactionManagement
    @Import({SecurityConfig.class, JwtAuthenticationFilter.class, AuthController.class, BrowserAuthController.class,
            SsoController.class, SsoMemberships.class, LoginPolicyLedger.class, GlobalExceptionHandler.class})
    static class App {
        @Bean LoginPolicy policy(MockEnvironment config, LoginPolicyLedger ledger) {
            return new LoginPolicy(config, ledger);
        }

        @Bean AuthService auth(UserMapper users, JwtService jwt, RefreshTokenStore store,
                               BrowserSessions browser, LoginPolicy policy, SsoMemberships memberships,
                               PasswordAttempts attempts) {
            return new AuthService(users, new PasswordService(), jwt, store, 120, 1440, browser, policy, memberships,
                    attempts);
        }
    }

    private static final class Memory implements BrowserSessions.Store {
        final Map<String, String> rows = new ConcurrentHashMap<>();
        boolean outage;
        long until;
        public String get(String key) {
            if (outage && key.contains(":oidc:revoked:")) throw new IllegalStateException("unavailable");
            return rows.get(key);
        }
        public boolean swap(String key, String prior, String value, long deadline) {
            if (key.contains(":oidc:revoked:")) {
                if (outage) throw new IllegalStateException("unavailable");
                until = deadline;
            }
            return prior.isEmpty() ? rows.putIfAbsent(key, value) == null : rows.replace(key, prior, value);
        }
        public void delete(String key) { rows.remove(key); }
    }

    private static LoginUserRow account(long id, String role) {
        var row = new LoginUserRow();
        row.setTenantId(4L);
        row.setUserId(id);
        row.setUserNum("n" + id);
        row.setUserName(role);
        row.setUserRole(role);
        row.setUserroleId(id);
        row.setAuthString("unit");
        row.setRoleRevision("v1");
        row.setUserRevision("v1");
        return row;
    }

    @BeforeEach void setup() throws Exception {
        var data = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID()
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        jdbc = new JdbcTemplate(data);
        jdbc.execute("create table wcs_user (id bigint primary key, tenant_id bigint, user_role varchar, is_valid boolean)");
        jdbc.execute("create table wcs_userrole (tenant_id bigint, role_name varchar, is_valid boolean)");
        jdbc.update("insert into wcs_user values (11,4,'admin',true),(29,4,'operator',true),"
                + "(30,4,'admin',false),(31,5,'admin',true),(32,4,'archived',true)");
        jdbc.update("insert into wcs_userrole values (4,'admin',true),(4,'operator',true),(5,'admin',true),(4,'archived',false)");
        // H2 retains the creating session in IN-list check constraints until the DB closes.
        schemaConnection = data.getConnection();
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V3__wcs_sso_members.sql"),
                new ClassPathResource("db/migration/V4__wcs_login_policy.sql")).populate(schemaConnection);
        when(users.findLoginUser("admin")).thenReturn(admin);
        when(users.findActiveUser(4, 11)).thenReturn(admin);
        when(users.findActiveUser(4, 29)).thenReturn(worker);
        when(oidc.start(any())).thenReturn(Map.of("authorization_url", ISSUER + "/auth"));
        when(oidc.complete(any(), any())).thenReturn(identity("sub-one"));
        node("HYBRID", "wcs");
    }

    private MockEnvironment settings(String mode, String client, int number) {
        var env = new MockEnvironment();
        Map.of("AUTH_MODE", mode, "KEYCLOAK_ISSUER_URI", ISSUER, "AUTH_POLICY_VERSION", Integer.toString(number),
                "CAYLEYWCS_BROWSER_ORIGIN", ORIGIN, "KEYCLOAK_REDIRECT_URI", ORIGIN + "/callback",
                "KEYCLOAK_CLIENT_ID", client, "KEYCLOAK_TENANT_ID", "4").forEach(env::setProperty);
        return env;
    }

    private void node(String mode, String client) {
        if (context != null) context.close();
        var config = settings(mode, client, ++version);
        var store = new RefreshTokenStore(new StaticListableBeanFactory(Map.of("redis", redis))
                .getBeanProvider(StringRedisTemplate.class));
        context = new AnnotationConfigWebApplicationContext();
        context.setServletContext(new MockServletContext());
        context.addBeanFactoryPostProcessor(factory -> {
            factory.registerSingleton("config", config);
            factory.registerSingleton("users", users);
            factory.registerSingleton("attempts", attempts.limiter());
            factory.registerSingleton("jwt", jwt);
            factory.registerSingleton("store", store);
            factory.registerSingleton("jdbc", jdbc);
            factory.registerSingleton("transactionManager", new DataSourceTransactionManager(jdbc.getDataSource()));
            factory.registerSingleton("browser", browser);
            factory.registerSingleton("oidc", oidc);
            factory.registerSingleton("applicationFilter", new ApplicationTokenFilter(null));
        });
        context.register(App.class);
        context.refresh();
        auth = context.getBean(AuthService.class);
        memberships = context.getBean(SsoMemberships.class);
        assertTrue(org.springframework.aop.support.AopUtils.isAopProxy(memberships));
        mvc = MockMvcBuilders.webAppContextSetup(context)
                .addFilters(context.getBean("springSecurityFilterChain", Filter.class)).build();
    }

    @AfterEach void close() throws Exception {
        if (context != null) context.close();
        if (schemaConnection != null) schemaConnection.close();
        if (jdbc != null) jdbc.execute("shutdown");
    }

    private static OidcLogin.Identity identity(String subject) {
        return new OidcLogin.Identity(ISSUER, subject, "issuer-session", "admin", 4L,HINT);
    }

    private static MockHttpServletRequestBuilder json(String path, String data) {
        return post(path).contentType("application/json").content(data);
    }

    private MockHttpServletRequestBuilder web(String path, String sid) {
        var request = json(path, "/auth/v2/login".equals(path) ? LOCAL_LOGIN : "{}")
                .header("Origin", ORIGIN).header("X-Session-Request", UUID.randomUUID().toString().replace("-", ""));
        if (sid != null) request.header("X-Session-Sid", sid);
        if (!cookies.isEmpty()) request.cookie(cookies.values().toArray(Cookie[]::new));
        return request;
    }

    private JsonNode reply(MockHttpServletRequestBuilder request, int status) throws Exception {
        MockHttpServletResponse res = mvc.perform(request).andReturn().getResponse();
        assertEquals(status, res.getStatus());
        for (String cookie : res.getHeaders("Set-Cookie")) {
            String[] pair = cookie.split(";", 2)[0].split("=", 2);
            cookies.put(pair[0], new Cookie(pair[0], pair[1]));
        }
        var body = JSON.readTree(res.getContentAsByteArray());
        assertFalse(body.toString().contains("issuer-session"));
        assertFalse(body.toString().contains(HINT));
        if (status >= 400) assertEquals(status, body.path("code").asInt());
        return body.path("data");
    }

    private JsonNode manage(String action, String token, String command, int status) throws Exception {
        return reply(json(SSO + action, command).header("Authorization", "Bearer " + token), status);
    }

    private LoginResponse local() {
        return auth.login(new LoginRequest("admin", "unit")).orElseThrow();
    }

    private MockHttpServletRequestBuilder password(boolean v2, String name, String secret) throws Exception {
        String body = JSON.writeValueAsString(Map.of("user_name", name, "password", secret));
        return v2 ? web("/auth/v2/login", null).content(body) : json("/login", body);
    }

    private void wrongPassword(boolean v2, String name) throws Exception {
        var response = mvc.perform(password(v2, name, "wrong")).andReturn().getResponse();
        assertEquals(v2 ? 401 : 200, response.getStatus());
        var body = JSON.readTree(response.getContentAsByteArray());
        assertFalse(body.get("isSuccess").asBoolean());
        assertEquals(v2 ? 401 : 400, body.get("code").asInt());
        assertEquals(v2 ? "session_invalid" : "login_failed", body.get("errorMessage").asText());
        assertTrue(body.get("data").isNull());
        assertNull(response.getHeader("Set-Cookie"));
    }

    private void rejectedPassword(boolean v2, String name, int status) throws Exception {
        var response = mvc.perform(password(v2, name, "unit")).andReturn().getResponse();
        assertEquals(status, response.getStatus());
        assertEquals("no-store", response.getHeader("Cache-Control"));
        assertEquals(status == 429 ? "23" : null, response.getHeader("Retry-After"));
        assertNull(response.getHeader("Set-Cookie"));
        var body = JSON.readTree(response.getContentAsByteArray());
        assertEquals(4, body.size());
        assertFalse(body.get("isSuccess").asBoolean());
        assertEquals(status, body.get("code").asInt());
        assertEquals(status == 429 ? "login_rate_limited" : "login_rate_unavailable",
                body.get("errorMessage").asText());
        assertTrue(body.get("data").isNull());
    }

    @Test void namesAndNumbersShareOneLimitAcrossPasswordProtocols() throws Exception {
        when(users.findLoginUser("n11")).thenReturn(admin);
        for (int index = 0; index < 5; index++) {
            wrongPassword(index % 2 == 0, index % 2 == 0 ? "n11" : "admin");
        }
        String key = PasswordAttempts.key("business", 4L, 11L, "admin");
        assertEquals(Set.of(key), attempts.reservations.keySet());
        assertEquals(5, attempts.reservations.get(key).size());
        rejectedPassword(false, "n11", 429);
        rejectedPassword(true, "admin", 429);
        assertTrue(redis.data.isEmpty());
        assertTrue(shared.rows.isEmpty());
        when(users.findLoginUser("operator")).thenReturn(worker);
        reply(password(true, "operator", "unit"), 200);
        assertEquals(5, attempts.reservations.get(key).size());
    }

    @Test void unknownLoginsAreCountedWithoutChargingResolvedAccounts() throws Exception {
        for (int index = 0; index < 5; index++) wrongPassword(index % 2 == 0, "missing");
        rejectedPassword(false, "MISSING", 429);
        rejectedPassword(true, "missing", 429);
        assertEquals(Set.of(PasswordAttempts.key("business", null, null, "missing")), attempts.reservations.keySet());
        wrongPassword(false, "admin");
        reply(password(true, "admin", "unit"), 200);
        assertEquals(1, attempts.reservations.get(PasswordAttempts.key("business", 4L, 11L, "admin")).size());
    }

    @Test void failedReservationOrReleaseNeverCreatesCredentials() throws Exception {
        attempts.unavailable = true;
        rejectedPassword(false, "admin", 503);
        rejectedPassword(true, "admin", 503);
        attempts.unavailable = false;
        attempts.releaseFailed = true;
        rejectedPassword(false, "admin", 503);
        rejectedPassword(true, "admin", 503);
        assertTrue(redis.data.isEmpty());
        assertTrue(shared.rows.isEmpty());
    }

    @Test void disabledPasswordModeRejectsBeforeLookupOrReservation() throws Exception {
        node("SSO_ONLY", "wcs");
        attempts.unavailable = true;
        reply(password(false, "admin", "unit"), 403);
        reply(password(true, "admin", "unit"), 403);
        verify(users, never()).findLoginUser(any());
        assertTrue(attempts.reservations.isEmpty());
    }

    private String approved(String token) throws Exception {
        var pending = reply(web(SSO + "complete", null), 200);
        assertEquals(JSON.readTree("{\"status\":\"PENDING\"}"), pending);
        assertTrue(cookies.isEmpty());
        var list = manage("members", token, "{}", 200);
        assertEquals(1, list.size());
        var member = list.get(0);
        assertTrue(member.path("user_id").isNull());
        assertEquals("admin", member.path("username").asText());
        long id = member.path("id").asLong();
        String command = "{\"id\":" + id + ",\"version\":1,\"user_id\":29}";
        var bound = manage("bind", token, command, 200);
        assertEquals("BOUND", bound.path("status").asText());
        assertEquals(29, bound.path("user_id").asLong());
        assertEquals(2, bound.path("version").asLong());
        manage("bind", token, command, 409);
        var login = reply(web(SSO + "complete", null), 200);
        assertEquals(29, login.path("user_id").asLong());
        assertEquals("operator", login.path("user_role").asText());
        assertEquals(2, cookies.size());
        return login.path("access_token").asText();
    }

    private static MockHttpServletRequestBuilder event(String payload) {
        return post(SSO+"backchannel-logout").contentType("application/x-www-form-urlencoded;charset=UTF-8")
                .content(payload);
    }

    private void callback(MockHttpServletRequestBuilder request, int expected) throws Exception {
        var result = mvc.perform(request).andReturn().getResponse();
        assertEquals(expected, result.getStatus());
        assertEquals("no-store", result.getHeader("Cache-Control"));
        assertEquals(0, result.getContentAsByteArray().length);
    }

    @Test void backchannelAcceptsOnlyTheExactSignedFormAndNoBrowserCredentials() throws Exception {
        String path = SSO + "backchannel-logout";
        assertEquals(401, mvc.perform(get(path)).andReturn().getResponse().getStatus());
        reply(json(path + "/", "{}"), 401);
        callback(json(path, "{}"), 400);
        callback(event("logout_token=one").queryParam("token", "x"), 400);
        callback(event("logout_token=one").header("Origin", ORIGIN), 400);
        callback(event("logout_token=one").header("Authorization", "Bearer junk"), 400);
        for (String value:List.of("", "logout_token=", "token=one", "logout_token=one&extra=other",
                "logout_token=one&logout_token=two")) callback(event(value), 400);
        verify(oidc, never()).logoutSession(any());
        var verifier = new OidcLogin(context.getBean(LoginPolicy.class), null, null, Clock.systemUTC());
        var bad = assertThrows(OidcLogin.Failure.class, () -> verifier.logoutSession("invalid"));
        when(oidc.logoutSession("invalid")).thenThrow(bad);
        callback(event("logout_token=invalid"), 400);
        node("LOCAL","wcs");
        callback(event("logout_token=disabled"), 404);
        verify(oidc, never()).logoutSession("disabled");
    }

    @Test void globalLogoutRequiresCurrentCookiesAndNeverAcceptsBearerOrLocalLogin() throws Exception {
        var local = local();
        String access = approved(local.accessToken());
        String sid = auth.grant(access).orElseThrow().sid();
        String path = SSO+"logout";
        reply(json(path, "{}"), 403);
        reply(web(path, sid).header("Authorization", "Bearer " + access), 400);
        reply(web(path, sid).content("{\"redirect_uri\":\"https://bad.invalid\"}"), 400);
        reply(web(path, "b2."+"x".repeat(43)), 401);
        var prior = web(path, sid);
        reply(web("/auth/v2/refresh", sid), 200);
        reply(prior, 401);
        var device = cookies.get(BrowserSessions.DEVICE);
        cookies.put(BrowserSessions.DEVICE,new Cookie(BrowserSessions.DEVICE,"a".repeat(43)));
        reply(web(path, sid), 401);
        cookies.put(BrowserSessions.DEVICE,device);
        worker.setRoleRevision("v2");
        reply(web(path,sid),401);
        worker.setRoleRevision("v1");
        assertTrue(auth.authenticate(access).isPresent());
        reply(web("/auth/v2/logout", sid), 200);
        assertEquals("SSO", reply(web(SSO+"complete", null), 200).path("auth_source").asText());
        var password = reply(web("/auth/v2/login", null), 200);
        assertFalse(password.has("auth_source"));
        String passwordAccess = password.path("access_token").asText();
        String localSid = auth.grant(passwordAccess).orElseThrow().sid();
        var original = Map.copyOf(cookies);
        reply(web(path,localSid), 403);
        assertEquals(original,cookies);
        assertTrue(auth.authenticate(passwordAccess).isPresent());
        verify(oidc,never()).endSession(any());
    }

    @Test void encryptedGrantSurvivesRotationAndOnlyMatchingSignedCallbackIsEvidence() throws Exception {
        var local = local();
        String access = approved(local.accessToken());
        var old = auth.grant(access).orElseThrow();
        String second = reply(web(SSO+"complete", null), 200).path("access_token").asText();
        String sid = auth.grant(second).orElseThrow().sid();
        assertFalse(shared.rows.toString().contains(HINT));
        String key = "wcs:browser:v2:"+sid;
        String encrypted = JSON.readTree(shared.rows.get(key)).path("logout").asText();
        assertFalse(encrypted.isBlank());
        var renewed = reply(web("/auth/v2/refresh",sid), 200);
        assertEquals(encrypted, JSON.readTree(shared.rows.get(key)).path("logout").asText());
        when(oidc.logoutSession("verified")).thenReturn("issuer-session");
        doAnswer(call -> {
            assertEquals(HINT, call.getArgument(0,String.class));
            assertTrue(auth.authenticate(access).isEmpty());
            callback(event("logout_token=verified"), 200);
            return null;
        }).when(oidc).endSession(any());
        var result = reply(web(SSO+"logout",sid),200);
        assertEquals(JSON.readTree("{\"status\":\"NOTIFIED\"}"),result);
        verify(oidc).endSession(HINT);
        assertTrue(cookies.values().stream().allMatch(c -> c.getValue().isEmpty()));
        assertFalse(shared.rows.containsKey(key));
        assertTrue(auth.authenticate(renewed.path("access_token").asText()).isEmpty());
        assertFalse(auth.accepts(old));
        assertTrue(auth.authenticate(local.accessToken()).isPresent());
    }

    @Test void lostBackchannelCannotProduceSuccessOrReviveLocalGroup() throws Exception {
        String access = approved(local().accessToken());
        var grant = auth.grant(access).orElseThrow();
        doAnswer(call -> {
            browser.revokeSso(ISSUER, "unrelated");
            return null;
        }).when(oidc).endSession(any());
        assertEquals("LOCAL_ONLY",reply(web(SSO+"logout",grant.sid()),200).path("status").asText());
        verify(oidc).endSession(HINT);
        assertFalse(auth.accepts(grant));
        assertTrue(cookies.values().stream().allMatch(c -> c.getValue().isEmpty()));
        reply(web(SSO+"complete",null),401);
        when(oidc.logoutSession("late")).thenReturn("issuer-session");
        callback(event("logout_token=late"), 200);
    }

    @Test void legacyAndTamperedSealsOnlyPerformLocalRevocation() throws Exception {
        String first = approved(local().accessToken());
        String sid = auth.grant(first).orElseThrow().sid();
        String key = "wcs:browser:v2:"+sid;
        var old = (com.fasterxml.jackson.databind.node.ObjectNode) JSON.readTree(shared.rows.get(key));
        String captured = old.remove("logout").asText();
        shared.rows.put(key,JSON.writeValueAsString(old));
        assertTrue(auth.authenticate(first).isPresent());
        reply(web("/auth/v2/refresh",sid),200);
        assertEquals("LOCAL_ONLY",reply(web(SSO+"logout",sid),200).path("status").asText());
        when(oidc.complete(any(), any())).thenReturn(new OidcLogin.Identity(ISSUER,"sub-one","other","admin",4,HINT));
        String second = reply(web(SSO+"complete",null),200).path("access_token").asText();
        String newSid = auth.grant(second).orElseThrow().sid();
        String other = "wcs:browser:v2:"+newSid;
        var row = (com.fasterxml.jackson.databind.node.ObjectNode) JSON.readTree(shared.rows.get(other));
        row.put("logout",captured);
        shared.rows.put(other,JSON.writeValueAsString(row));
        assertEquals("LOCAL_ONLY",reply(web(SSO+"logout",newSid),200).path("status").asText());
        verify(oidc, never()).endSession(any());
    }

    @Test void signedLogoutInvalidatesAllBoundLoginsOnPeersAndClosesAnIdleMonitor() throws Exception {
        var local = local();
        String access = approved(local.accessToken());
        var old = auth.grant(access).orElseThrow();
        var loaded = auth.browserReload(browser.sessionKey(old.sid()));
        var second = reply(web(SSO+"complete", null), 200);
        var other = auth.grant(second.path("access_token").asText()).orElseThrow();
        assertNotEquals(old.sid(), other.sid());
        var refresh = web("/auth/v2/refresh", other.sid());
        var renewed = reply(refresh, 200);
        assertEquals("SSO", renewed.path("auth_source").asText());
        var peer = new AuthService(users, new PasswordService(), jwt, context.getBean(RefreshTokenStore.class),
                120, 1440, new BrowserSessions(shared, Clock.systemUTC(), ORIGIN),
                context.getBean(LoginPolicy.class), memberships, attempts.limiter());
        assertTrue(peer.accepts(old));
        var sockets = new com.cayleywcs.monitor.MonitorWebSocketHandler(peer);
        var socket = mock(org.springframework.web.socket.WebSocketSession.class);
        when(socket.getAttributes()).thenReturn(Map.of("monitorSessionGrant", old));
        when(socket.isOpen()).thenReturn(true);
        sockets.afterConnectionEstablished(socket);
        assertEquals(1, sockets.sessionCount());
        browser.revokeSso(ISSUER + "-other", "issuer-session");
        browser.revokeSso(ISSUER, "other-session");
        assertTrue(peer.accepts(old));
        when(oidc.logoutSession("verified")).thenReturn("issuer-session");
        for (int i=0; i<2; i++) callback(event("logout_token=verified"), 200);
        assertTrue(shared.until >= java.time.Instant.now().getEpochSecond() + 30L*86400);
        assertFalse(shared.rows.keySet().stream().anyMatch(key -> key.contains("issuer-session")));
        assertTrue(peer.authenticate(access).isEmpty());
        assertFalse(auth.accepts(other));
        assertTrue(peer.authenticate(renewed.path("access_token").asText()).isEmpty());
        assertThrows(BrowserSessions.Failure.class, () -> loaded.issue().apply(old.sid()));
        sockets.enforceAuthorization();
        verify(socket, timeout(3000)).close(org.springframework.web.socket.CloseStatus.POLICY_VIOLATION);
        assertEquals(0, sockets.sessionCount());
        reply(refresh, 401);
        reply(web("/auth/v2/refresh", other.sid()), 401);
        reply(web(SSO+"complete", null), 401);
        assertTrue(peer.authenticate(local.accessToken()).isPresent());
        when(oidc.complete(any(), any())).thenReturn(new OidcLogin.Identity(ISSUER, "sub-one", "fresh", "admin", 4));
        assertEquals("SSO", reply(web(SSO+"complete", null), 200).path("auth_source").asText());
    }

    @Test void revocationStoreOutageNeverAuthorizesOrAcknowledgesAnEvent() throws Exception {
        String access = approved(local().accessToken());
        var grant = auth.grant(access).orElseThrow();
        when(oidc.logoutSession("verified")).thenReturn("issuer-session");
        shared.outage = true;
        callback(event("logout_token=verified"), 503);
        reply(web(SSO+"logout",grant.sid()),503);
        reply(web("/auth/v2/refresh", grant.sid()), 503);
        reply(web(SSO+"complete", null), 503);
        assertThrows(SessionUnavailableException.class, () -> auth.accepts(grant));
        shared.outage = false;
        callback(event("logout_token=verified"), 200);
        assertFalse(auth.accepts(grant));
    }

    @Test void exactAnonymousRoutesAndServerPolicy() throws Exception {
        for (String mode : List.of("LOCAL", "HYBRID", "SSO_ONLY")) {
            node(mode, "wcs");
            var response = mvc.perform(json("/auth/options", "{}")).andReturn().getResponse();
            assertEquals(200, response.getStatus());
            assertEquals("no-store", response.getHeader("Cache-Control"));
            var body = JSON.readTree(response.getContentAsByteArray()).path("data");
            assertEquals(3, body.size());
            assertEquals(mode, body.path("mode").asText());
            assertEquals(!mode.equals("SSO_ONLY"), body.path("local").asBoolean());
            assertEquals(!mode.equals("LOCAL"), body.path("sso").asBoolean());
            var status = mode.equals("LOCAL") ? 404 : 200;
            reply(web(SSO + "start", null), status);
            for (String path : List.of("/auth/options", SSO + "start", SSO + "complete")) {
                assertEquals(401, mvc.perform(get(path)).andReturn().getResponse().getStatus());
                reply(json(path + "?x=1", "{}"), 401);
                reply(json(path + "/", "{}"), 401);
            }
            reply(json(SSO + "members", "{}"), 401);
            reply(json("/auth/options", "{\"mode\":\"LOCAL\"}"), 400);
        }
        reply(json(SSO + "start", "{\"user\":123}"), 400);
        reply(json("/system/token", "{}"), 200);
    }

    @Test void modeSwitchRejectsLocalReadsRefreshAndGrantsButStillAllowsLogout() throws Exception {
        var classic = local();
        var local = reply(web("/auth/v2/login", null), 200).path("access_token").asText();
        var session = jwt.parseSession(local).orElseThrow();
        var classicGrant = auth.grant(classic.accessToken()).orElseThrow();
        var browserGrant = auth.grant(local).orElseThrow();
        assertNull(browser.sessionKey(session.sid()).sso());
        node("SSO_ONLY", "wcs");
        reply(json("/login", LOCAL_LOGIN), 403);
        reply(web("/auth/v2/login", null), 403);
        reply(json("/refresh-token", "{}"), 403);
        reply(web("/auth/v2/refresh", session.sid()), 403);
        assertFalse(auth.accepts(classicGrant));
        assertFalse(auth.accepts(browserGrant));
        for (var token : List.of(classic.accessToken(), local)) {
            assertTrue(auth.authenticate(token).isEmpty());
            manage("members", token, "{}", 401);
        }
        reply(json("/logout", "{}").header("Authorization", "Bearer " + classic.accessToken()), 200);
        reply(web("/auth/v2/logout", session.sid()), 200);
        node("HYBRID", "wcs");
        assertTrue(auth.authenticate(local).isEmpty());
        assertTrue(auth.authenticate(classic.accessToken()).isEmpty());
    }

    @Test @SuppressWarnings("deprecation")
    void untouchedLocalSessionsNeverReturnAndNewLoginsSurvivePeers() throws Exception {
        org.springframework.test.util.ReflectionTestUtils.setField(jwt, "legacyAccessUntil", 4102444800L);
        String legacy = jwt.generateToken(admin.identity(), 3);
        LoginResponse first = local();
        String localBrowser = reply(web("/auth/v2/login", null), 200).path("access_token").asText();
        String sid = jwt.parseSession(localBrowser).orElseThrow().sid();
        var classicGrant = auth.grant(first.accessToken()).orElseThrow();
        var browserGrant = auth.grant(localBrowser).orElseThrow();
        assertEquals(jwt.identityTag(admin), classicGrant.identityTag());
        assertEquals(classicGrant.identityTag(), browserGrant.identityTag());
        assertTrue(auth.authenticate(legacy).isPresent());
        node("SSO_ONLY", "wcs");
        // Do not present any of these credentials while their login source is closed.
        node("HYBRID", "wcs");
        assertTrue(auth.authenticate(legacy).isEmpty());
        assertTrue(auth.refreshToken(new RefreshTokenRequest(first.accessToken(), first.refreshToken())).isEmpty());
        reply(web("/auth/v2/refresh", sid), 401);
        assertFalse(auth.accepts(classicGrant));
        assertFalse(auth.accepts(browserGrant));
        assertTrue(auth.authenticate(first.accessToken()).isEmpty());
        assertTrue(auth.authenticate(localBrowser).isEmpty());
        assertFalse(auth.recordActivity("Bearer " + localBrowser));

        var renewed = local();
        var renewedGrant = auth.grant(renewed.accessToken()).orElseThrow();
        assertNotEquals(classicGrant.identityTag(), renewedGrant.identityTag());
        var web = reply(web("/auth/v2/login", null), 200).path("access_token").asText();
        var webGrant = auth.grant(web).orElseThrow();
        assertEquals(renewedGrant.identityTag(), webGrant.identityTag());
        node("LOCAL", "wcs"); // SSO closes, the local generation is unchanged.
        assertTrue(auth.accepts(renewedGrant));
        assertTrue(auth.accepts(webGrant));
        assertTrue(auth.refreshToken(new RefreshTokenRequest(renewed.accessToken(), renewed.refreshToken())).isPresent());
        assertEquals(admin.identity(), auth.authenticate(web).orElseThrow());
        reply(web("/auth/v2/refresh", webGrant.sid()), 200);

        node("SSO_ONLY", "wcs");
        node("LOCAL", "wcs");
        assertFalse(auth.accepts(renewedGrant));
        assertFalse(auth.accepts(webGrant));
        assertTrue(auth.authenticate(legacy).isEmpty());
    }

    @Test void onlyTheDisabledSourceIsInvalidatedAndPreloadedSubjectsCannotSign() throws Exception {
        String access = approved(local().accessToken());
        var grant = auth.grant(access).orElseThrow();
        var loaded = auth.browserReload(browser.sessionKey(grant.sid()));
        var password = auth.browserLogin(new LoginRequest("admin", "unit"));
        var oldNode = auth;
        node("SSO_ONLY", "wcs");
        node("HYBRID", "wcs");
        assertTrue(auth.accepts(grant));
        assertEquals(worker.identity(), auth.authenticate(access).orElseThrow());
        reply(web("/auth/v2/refresh", grant.sid()), 200);
        assertThrows(BrowserSessions.Failure.class, () -> loaded.issue().apply(grant.sid()));
        assertThrows(BrowserSessions.Failure.class, () -> password.issue().apply(grant.sid()));
        var fresh = local();
        assertTrue(oldNode.authenticate(fresh.accessToken()).isEmpty());
        assertTrue(auth.authenticate(fresh.accessToken()).isPresent());
        assertThrows(BrowserSessions.Failure.class, () -> oldNode.login(new LoginRequest("admin", "unit")));
        node("HYBRID", "other-client");
        node("HYBRID", "wcs");
        assertFalse(auth.accepts(grant));
        reply(web("/auth/v2/refresh", grant.sid()), 403);
        assertTrue(auth.authenticate(fresh.accessToken()).isPresent());
    }

    @Test void staleNodeReportsUnavailableOptionsAndCannotUseCachedAuthority() throws Exception {
        var old = local();
        var loaded = auth.browserLogin(new LoginRequest("admin", "unit"));
        var peer = new LoginPolicy(settings("SSO_ONLY", "wcs", 2), context.getBean(LoginPolicyLedger.class));
        peer.afterSingletonsInstantiated();
        assertTrue(peer.sso());
        reply(json("/auth/options", "{}"), 503);
        reply(json("/login", LOCAL_LOGIN), 403);
        assertTrue(auth.authenticate(old.accessToken()).isEmpty());
        assertThrows(BrowserSessions.Failure.class, () -> loaded.issue().apply("b2." + "s".repeat(43)));
    }

    @Test void missingLedgerFailsClosedWithoutDisclosingSqlOrBreakingLogout() throws Exception {
        var classic = local();
        String web = reply(web("/auth/v2/login", null), 200).path("access_token").asText();
        var grant = auth.grant(web).orElseThrow();
        jdbc.update("delete from wcs_login_policy");
        assertThrows(SessionUnavailableException.class, () -> auth.accepts(grant));
        for (var request : List.of(json("/auth/options", "{}"), json("/login", LOCAL_LOGIN),
                web("/auth/v2/refresh", grant.sid()), web(SSO + "start", null),
                json(SSO + "members", "{}").header("Authorization", "Bearer " + classic.accessToken()))) {
            var response = mvc.perform(request).andReturn().getResponse();
            assertEquals(503, response.getStatus());
            assertEquals("3", response.getHeader("Retry-After"));
            assertFalse(response.getContentAsString().contains("wcs_login_policy"));
            assertEquals(503, JSON.readTree(response.getContentAsByteArray()).path("code").asInt());
        }
        reply(json("/logout", "{}").header("Authorization", "Bearer " + classic.accessToken()), 200);
        reply(web("/auth/v2/logout", grant.sid()), 200);
    }

    @Test void sameNameCannotSelfApproveAndDisablingBindingInvalidatesAllAccess() throws Exception {
        String token = local().accessToken();
        String access = approved(token);
        var sid = jwt.parseSession(access).orElseThrow().sid();
        var source = browser.sessionKey(sid).sso();
        assertEquals("issuer-session", source.sessionId());
        var grant = auth.grant(access).orElseThrow();
        manage("members", access, "{}", 403);
        var disable = "{\"id\":" + source.memberId() + ",\"version\":2}";
        manage("disable", access, disable, 403);
        assertTrue(auth.accepts(grant));
        assertEquals("DISABLED", manage("disable", token, disable, 200).path("status").asText());
        assertFalse(auth.accepts(grant));
        assertTrue(auth.authenticate(access).isEmpty());
        reply(web("/auth/v2/refresh", sid), 403);
        reply(web(SSO + "complete", null), 403);
        manage("disable", token, disable, 409);
        assertTrue(auth.authenticate(token).isPresent());
    }

    @Test void explicitRebindToSameAccountNeverRestoresUntouchedLoginOrGrant() throws Exception {
        String operator = local().accessToken();
        String old = approved(operator);
        var grant = auth.grant(old).orElseThrow();
        var member = browser.sessionKey(grant.sid()).sso();
        var id = member.memberId();
        var disabled = manage("disable", operator, "{\"id\":" + id + ",\"version\":2}", 200);
        assertEquals(3, disabled.path("version").asLong());
        assertTrue(disabled.path("user_id").isNull());
        manage("bind", operator, "{\"id\":" + id + ",\"version\":2,\"user_id\":29}", 409);
        for (long invalid : new long[]{30,31,32,999}) {
            manage("bind", operator, "{\"id\":" + id + ",\"version\":3,\"user_id\":" + invalid + "}", 409);
        }
        String command = "{\"id\":" + id + ",\"version\":3,\"user_id\":29}";
        var rebound = manage("bind", operator, command, 200);
        assertEquals(4, rebound.path("version").asLong());
        assertEquals("BOUND", rebound.path("status").asText());
        manage("bind", operator, command, 409);
        manage("bind", operator, "{\"id\":" + id + ",\"version\":4,\"user_id\":11}", 409);
        assertFalse(auth.accepts(grant));
        assertTrue(auth.authenticate(old).isEmpty());
        reply(web("/auth/v2/refresh", grant.sid()), 403);
        var fresh = reply(web(SSO + "complete", null), 200).path("access_token").asText();
        assertEquals(worker.identity(), auth.authenticate(fresh).orElseThrow());
        assertNotEquals(grant.sid(), jwt.parseSession(fresh).orElseThrow().sid());
        assertFalse(auth.accepts(grant));
    }

    @Test void rejectedMemberNeedsExplicitApprovalAndCannotTakeAnExistingBinding() {
        var operator = auth.grant(local().accessToken()).orElseThrow();
        var rejected = memberships.arrive(identity("rejected"));
        var disabled = memberships.disable(operator, rejected.id(), rejected.version());
        assertEquals("DISABLED", disabled.status());
        assertEquals(403, assertThrows(BrowserSessions.Failure.class,
                () -> memberships.arrive(identity("rejected"))).status());
        var other = memberships.arrive(identity("other"));
        memberships.bind(operator, other.id(), other.version(), 29);
        assertEquals(409, assertThrows(BrowserSessions.Failure.class,
                () -> memberships.bind(operator, disabled.id(), disabled.version(), 29)).status());
        var approved = memberships.bind(operator, disabled.id(), disabled.version(), 11);
        assertEquals(11L, approved.userId());
        assertEquals(disabled.version() + 1, approved.version());
        assertEquals(approved, memberships.arrive(identity("rejected")));
    }

    @Test void ssoSurvivesHybridSwitchButNeverAcceptsAChangedSiteOrAccountVersion() throws Exception {
        String access = approved(local().accessToken());
        var sid = jwt.parseSession(access).orElseThrow().sid();
        node("SSO_ONLY", "wcs");
        assertEquals(worker.identity(), auth.authenticate(access).orElseThrow());
        var next = reply(web("/auth/v2/refresh", sid), 200).path("access_token").asText();
        assertTrue(auth.authenticate(next).isPresent());
        node("LOCAL", "wcs");
        assertTrue(auth.authenticate(next).isEmpty());
        reply(web("/auth/v2/refresh", sid), 403);
        node("HYBRID", "changed-client");
        assertTrue(auth.authenticate(next).isEmpty());
        reply(web("/auth/v2/refresh", sid), 403);
        node("HYBRID", "wcs");
        // Neither switching back to the same client nor a return from LOCAL restores a previous SSO login.
        assertTrue(auth.authenticate(next).isEmpty());
        reply(web("/auth/v2/refresh", sid), 403);
        String fresh = reply(web(SSO + "complete", null), 200).path("access_token").asText();
        assertEquals(worker.identity(), auth.authenticate(fresh).orElseThrow());
        worker.setRoleRevision("v2");
        assertTrue(auth.authenticate(fresh).isEmpty());
        reply(web("/auth/v2/refresh", jwt.parseSession(fresh).orElseThrow().sid()), 401);
    }

    @Test @SuppressWarnings("deprecation")
    void noSidAndForeignMembersAreNeverEligibleForApproval() throws Exception {
        org.springframework.test.util.ReflectionTestUtils.setField(jwt, "legacyAccessUntil", 4102444800L);
        String old = jwt.generateToken(admin.identity(), 3);
        assertTrue(auth.authenticate(old).isPresent());
        manage("members", old, "{}", 403);
        String token = local().accessToken();
        var grant = auth.grant(token).orElseThrow();
        var foreign = new JwtUser(11L, "n11", "admin", "admin", 5L, 11L);
        var crossTenant = new AuthService.SessionGrant(foreign, grant.sid(), grant.identityTag(), grant.expiresAtMillis());
        assertEquals(403, assertThrows(BrowserSessions.Failure.class, () -> memberships.list(crossTenant)).status());
        assertEquals(403, assertThrows(BrowserSessions.Failure.class, () -> memberships.arrive(
                new OidcLogin.Identity(ISSUER, "s", "id", "admin", 5))).status());
        assertEquals(403, assertThrows(BrowserSessions.Failure.class, () -> memberships.arrive(
                new OidcLogin.Identity(ISSUER + "-other", "s", "id", "admin", 4))).status());
        assertTrue(memberships.list(grant).isEmpty());
        manage("members", token, "{\"tenant_id\":5}", 400);
        manage("bind", token, "{\"id\":1,\"version\":1,\"user_id\":29,\"user_id\":11}", 400);
        node("SSO_ONLY", "wcs");
        assertTrue(auth.authenticate(old).isEmpty());
    }

    @Test void concurrentFirstArrivalAndBindingAreUniqueAndOnlyActiveTenantAccountsCanBeBound() throws Exception {
        var operator = auth.grant(local().accessToken()).orElseThrow();
        try (var pool = Executors.newFixedThreadPool(6)) {
            var tasks = new ArrayList<Callable<Long>>();
            for (int i = 0; i < 12; i++) tasks.add(() -> memberships.arrive(identity("same")).id());
            var ids = new HashSet<Long>();
            for (var future : pool.invokeAll(tasks)) ids.add(future.get());
            assertEquals(1, ids.size());
            long id = ids.iterator().next();
            for (long user : new long[]{30, 31, 32, 999}) {
                var denied = assertThrows(BrowserSessions.Failure.class, () -> memberships.bind(operator, id, 1, user));
                assertEquals(409, denied.status());
            }
            var second = memberships.arrive(identity("different"));
            var targets = List.of(id, second.id());
            List<Callable<Integer>> commands = targets.stream().map(target -> (Callable<Integer>) () -> {
                try { memberships.bind(operator, target, 1, 29); return 200; }
                catch (BrowserSessions.Failure ex) { return ex.status(); }
            }).toList();
            var outcomes = new ArrayList<Integer>();
            for (var result : pool.invokeAll(commands)) outcomes.add(result.get());
            assertEquals(List.of(200, 409), outcomes.stream().sorted().toList());
        }
    }
}
