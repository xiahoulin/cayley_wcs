package com.cayleywcs.auth;

import com.cayleywcs.system.mapper.UserMapper;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.dao.DataAccessResourceFailureException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

class GatewaySessionVerifierTest {
    private static final String SID = "b2." + "a".repeat(43);
    private static final LoginPolicy SSO = LoginPolicy.from(Map.of(
            "AUTH_MODE", "SSO_ONLY", "KEYCLOAK_CLIENT_ID", "wcs-web",
            "KEYCLOAK_ISSUER_URI", "https://identity.verify.invalid/realms/platform",
            "CAYLEYWCS_BROWSER_ORIGIN", "https://wcs.verify.invalid",
            "KEYCLOAK_REDIRECT_URI", "https://wcs.verify.invalid/wcs/sso/return"));
    private static BusinessJwtKeys keys;
    private final UserMapper users = mock(UserMapper.class);
    private final RefreshTokenStore classic = mock(RefreshTokenStore.class);
    private final BrowserSessions browser = mock(BrowserSessions.class);
    private final SsoMemberships members = mock(SsoMemberships.class);
    private final LoginUserRow row = new LoginUserRow();
    private final String secret = UUID.randomUUID().toString();
    private final JwtService jwt = new JwtService(secret, keys);
    private final String sid = jwt.generateRefreshToken();

    @BeforeAll
    static void keys(@TempDir Path directory) throws Exception {
        WcsTestKeys.create(directory);
        keys = WcsTestKeys.rsa(directory, Instant.now().getEpochSecond() + 3600);
    }

    @BeforeEach
    void account() {
        row.setTenantId(1L);
        row.setUserId(17L);
        row.setUserroleId(2L);
        row.setUserNum("A17");
        row.setUserName("tester");
        row.setUserRole("admin");
        row.setAuthString(UUID.randomUUID().toString());
        row.setUserRevision("18");
        row.setRoleRevision("42");
        when(users.findActiveUser(1, 17)).thenReturn(row);
    }

    private GatewaySessionVerifier verifier(LoginPolicy policy) {
        var auth = new AuthService(users, new PasswordService(), jwt, classic, 120, 1440,
                browser, policy, members, PasswordAttemptFixture.isolated());
        return new GatewaySessionVerifier(auth, jwt, policy, browser);
    }

    private String login() {
        long now = System.currentTimeMillis();
        var session = new RefreshTokenStore.Session(1, 17, sid, jwt.identityTag(row), "a".repeat(64),
                now, now + 60000, 1);
        when(classic.read(row.identity(), sid)).thenReturn(Optional.of(session));
        return jwt.issue(row.identity(), 15, sid);
    }

    @Test
    void classicChecksCurrentSessionAndRevisionsWithoutRefreshing() {
        var check = verifier(LoginPolicy.standalone());
        var token = login();
        assertEquals(204, check.check(token));
        verify(classic).read(row.identity(), sid);
        verifyNoMoreInteractions(classic);
        row.setRoleRevision("43");
        assertEquals(401, check.check(token));
        verify(classic).revoke(row.identity(), sid);
        when(classic.read(row.identity(), sid)).thenReturn(Optional.empty());
        assertEquals(401, check.check(token));
        verifyNoInteractions(browser);
    }

    @Test
    void accountChangeAndDisabledAccountInvalidateAccess() {
        var check = verifier(LoginPolicy.standalone());
        var token = login();
        row.setUserRevision("19");
        assertEquals(401, check.check(token));
        when(users.findActiveUser(1, 17)).thenReturn(null);
        assertEquals(401, check.check(token));
    }

    @Test
    void requiresRawSignedRsaEvenWhileLegacyTokensRemainLocallyValid() {
        var check = verifier(LoginPolicy.standalone());
        var token = login();
        assertEquals(401, check.check(null));
        assertEquals(401, check.check("Bearer " + token));
        int i = token.lastIndexOf('.') + 1;
        String corrupted = token.substring(0, i) + (token.charAt(i) == 'A' ? "B" : "A") + token.substring(i + 1);
        assertEquals(401, check.check(corrupted));
        assertEquals(401, check.check(new JwtService(secret).issue(row.identity(), 15, sid)));
        verify(classic).read(row.identity(), sid);
    }

    @Test
    void tenantAndLoginModeAreEnforced() {
        var token = login();
        assertEquals(403, verifier(LoginPolicy.from(Map.of("KEYCLOAK_TENANT_ID", "2"))).check(token));
        assertEquals(403, verifier(SSO).check(token));
        when(browser.sessionKey(SID)).thenReturn(new BrowserSessions.Key(1, 17, SID));
        assertEquals(403, verifier(SSO).check(jwt.issueBrowser(row.identity(), SID)));
    }

    @Test
    void localBrowserRequiresLiveStateAndNeverTouchesActivity() {
        var check = verifier(LoginPolicy.standalone());
        var key = new BrowserSessions.Key(1, 17, SID);
        when(browser.sessionKey(SID)).thenReturn(key);
        when(browser.active(key, jwt.identityTag(row))).thenReturn(true, false);
        var token = jwt.issueBrowser(row.identity(), SID);
        assertEquals(204, check.check(token));
        assertEquals(401, check.check(token));
        when(browser.sessionKey(SID)).thenReturn(null);
        assertEquals(401, check.check(token));
        verify(browser, never()).touch(any(), any());
        verifyNoInteractions(classic, members);
    }

    @Test
    void ssoRequiresCurrentMembershipPolicyAndUpstreamSession() {
        var check = verifier(SSO);
        var federation = new BrowserSessions.Federation(5, 2, "verified-session", SSO.fingerprint());
        var key = new BrowserSessions.Key(1, 17, SID, federation);
        when(browser.sessionKey(SID)).thenReturn(key);
        when(browser.active(key, jwt.identityTag(row))).thenReturn(true);
        when(members.current(key)).thenReturn(true, false);
        var token = jwt.issueBrowser(row.identity(), SID);
        assertEquals(204, check.check(token));
        assertEquals(401, check.check(token));
        assertEquals(403, verifier(LoginPolicy.standalone()).check(token));
        doThrow(new BrowserSessions.Failure(401, "session_invalid"))
                .when(browser).requireSsoActive(SSO.issuer(), federation.sessionId());
        assertEquals(401, check.check(token));
        verify(members, times(2)).current(key);
        verify(browser, never()).touch(any(), any());
    }

    @Test
    void dependencyOutagesAreUnavailable() {
        var check = verifier(LoginPolicy.standalone());
        var token = login();
        when(users.findActiveUser(1, 17)).thenThrow(new DataAccessResourceFailureException("offline"));
        assertEquals(503, check.check(token));
        when(classic.read(row.identity(), sid)).thenThrow(new SessionUnavailableException());
        assertEquals(503, check.check(token));
        when(browser.sessionKey(SID)).thenThrow(new BrowserSessions.Failure(503, "session_unavailable"));
        assertEquals(503, check.check(jwt.issueBrowser(row.identity(), SID)));
    }
}
