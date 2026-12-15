package com.cayleywcs.auth;

import com.cayleywcs.system.mapper.UserMapper;
import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.dao.DataAccessException;

import java.util.Map;
import java.util.Optional;

@Service
public class AuthService {
    private final UserMapper userMapper;
    private final PasswordService passwordService;
    private final PasswordAttempts passwordAttempts;
    private final JwtService jwtService;
    private final RefreshTokenStore refreshTokenStore;
    private final int accessTokenMinutes;
    private final int refreshTokenMinutes;
    private final BrowserSessions browser;
    private final LoginPolicy policy;
    private final SsoMemberships members;

    @Autowired
    public AuthService(
            UserMapper userMapper,
            PasswordService passwordService,
            JwtService jwtService,
            RefreshTokenStore refreshTokenStore,
            @Value("${cayleywcs.auth.access-token-minutes}") int accessTokenMinutes,
            @Value("${cayleywcs.auth.refresh-token-minutes}") int refreshTokenMinutes,
            BrowserSessions browser, LoginPolicy policy, SsoMemberships members, PasswordAttempts passwordAttempts
    ) {
        this.policy = policy;
        this.members = members;
        this.browser = browser;
        this.userMapper = userMapper;
        this.passwordService = passwordService;
        this.passwordAttempts = java.util.Objects.requireNonNull(passwordAttempts);
        this.jwtService = jwtService;
        this.refreshTokenStore = refreshTokenStore;
        if (accessTokenMinutes < 1 || refreshTokenMinutes <= accessTokenMinutes)
            throw new IllegalArgumentException("WCS requires 0 < access < refresh minutes");
        this.accessTokenMinutes = accessTokenMinutes;
        this.refreshTokenMinutes = refreshTokenMinutes;
    }

    void requireLocal() {
        if (!policy.local()) throw new BrowserSessions.Failure(403, "local_login_disabled");
    }

    private LoginUserRow authenticatePassword(LoginRequest request) {
        requireLocal();
        LoginUserRow user;
        try {
            user = userMapper.findLoginUser(request.userName());
        } catch (DataAccessException e) {
            throw new SessionUnavailableException();
        }
        // Both password protocols and all aliases of an account share this reservation.
        boolean valid = passwordAttempts.verify("business", user == null ? null : user.getTenantId(),
                user == null ? null : user.getUserId(), request.userName(),
                () -> user != null && passwordService.matches(request.password(), user.getAuthString()));
        return valid ? user : null;
    }

    public Optional<LoginResponse> login(LoginRequest request) {
        var user = authenticatePassword(request);
        if (user == null) return Optional.empty();
        requireLocal(); // A password check may have overlapped a site policy transition.
        String sid = jwtService.generateRefreshToken();
        String refreshToken = jwtService.generateRefreshToken();
        String accessToken = jwtService.issue(user.identity(), accessTokenMinutes, sid);
        refreshTokenStore.create(user.identity(), sid, jwtService.identityTag(user, policy.localEpoch()),
                refreshToken, refreshTokenMinutes);
        return Optional.of(LoginResponse.from(user, accessTokenMinutes, accessToken, refreshToken));
    }

    public Optional<String> refreshToken(RefreshTokenRequest request) {
        requireLocal();
        // Only the original session family can use this two-token endpoint.
        var access = jwtService.parseSession(request.accessToken()).orElse(null);
        if (access == null || !JwtService.isClassic(access.sid())) return Optional.empty();
        var state = classicSession(access).orElse(null);
        if (state == null || state.generation() != 1 || !state.matches(request.refreshToken())) return Optional.empty();
        return Optional.of(jwtService.issue(access.user(), accessTokenMinutes, access.sid()));
    }

    public Optional<JwtUser> authenticate(String token) {
        return jwtService.parseSession(token)
                // A legacy bearer has no server-side record, so it can only belong to the original local epoch.
                .filter(access -> access.sid() == null
                        ? policy.local() && policy.localEpoch() == 0 : grant(access).isPresent())
                .map(JwtService.TokenSession::user);
    }

    /** Delegated access is tied to this login, the current account/role revision and both expiries. */
    public record SessionGrant(JwtUser user, String sid, String identityTag, long expiresAtMillis,
                               @JsonInclude(JsonInclude.Include.NON_DEFAULT) boolean rsaSigned) {
        // A pending ticket from a pre-migration node was always based on HS256.
        public SessionGrant(JwtUser user, String sid, String identityTag, long expiresAtMillis) {
            this(user, sid, identityTag, expiresAtMillis, false);
        }
    }

    public Optional<SessionGrant> grant(String token) {
        return jwtService.parseSession(token).flatMap(this::grant);
    }

    private Optional<SessionGrant> grant(JwtService.TokenSession access) {
        if (access.sid() == null) return Optional.empty();
        if (BrowserSessions.isBrowser(access.sid())) return browserGrant(access);
        if (!JwtService.isClassic(access.sid())) return Optional.empty();
        return classicSession(access).map(state -> new SessionGrant(access.user(), access.sid(),
                state.identityTag(), Math.min(state.expiresAt(), access.expiresAtMillis()), access.rsaSigned()));
    }

    public boolean accepts(SessionGrant grant) {
        if (grant == null || grant.user() == null || grant.user().tenantId() == null
                || grant.user().userId() == null || grant.sid() == null
                || grant.expiresAtMillis() <= System.currentTimeMillis()
                || !jwtService.acceptsDelegation(grant.rsaSigned())) return false;
        var access = new JwtService.TokenSession(grant.user(), grant.expiresAtMillis(), grant.sid(), grant.rsaSigned());
        return grant(access).filter(grant::equals)
                .filter(current -> current.expiresAtMillis() > System.currentTimeMillis()).isPresent();
    }

    public boolean logout(String token) {
        var access = jwtService.parseSession(token).orElse(null);
        if (access == null || access.sid() == null) return false;
        if (BrowserSessions.isBrowser(access.sid())) {
            if (browser == null) return false;
            try {
                browser.revoke(access.sid());
            } catch (BrowserSessions.Failure failure) {
                if (failure.status() == 503) throw new SessionUnavailableException();
                return false;
            }
        } else {
            refreshTokenStore.revoke(access.user(), access.sid());
        }
        return true;
    }

    private Optional<RefreshTokenStore.Session> classicSession(JwtService.TokenSession access) {
        var user = access.user();
        var session = refreshTokenStore.read(user, access.sid());
        if (session.isEmpty()) return Optional.empty();
        LoginUserRow current = currentUser(user.tenantId(), user.userId());
        // A retired node must neither authorize nor revoke another node's new login.
        if (!policy.local()) return Optional.empty();
        if (current == null || !user.equals(current.identity())
                || !session.get().identityTag().equals(jwtService.identityTag(current, policy.localEpoch()))) {
            refreshTokenStore.revoke(user, access.sid());
            return Optional.empty();
        }
        return session;
    }

    private LoginUserRow currentUser(long tenant, long user) {
        try {
            return userMapper.findActiveUser(tenant, user);
        } catch (DataAccessException ex) {
            throw new SessionUnavailableException();
        }
    }

    BrowserSessions.Subject browserLogin(LoginRequest request) {
        return subject(authenticatePassword(request), null);
    }

    BrowserSessions.Subject browserSso(SsoMemberships.Member member, OidcLogin.Identity identity) {
        if (!policy.sso() || !member.bound() || !policy.issuer().equals(identity.issuer())
                || !member.issuer().equals(identity.issuer()) || !member.subject().equals(identity.subject())
                || policy.tenantId() != identity.tenantId()) throw new BrowserSessions.Failure(403, "sso_denied");
        var federation = new BrowserSessions.Federation(member.id(), member.version(),
                identity.sessionId(), policy.fingerprint());
        var key = new BrowserSessions.Key(identity.tenantId(), member.userId(), null, federation);
        var user = browserReload(key);
        if (user == null) throw new BrowserSessions.Failure(403, "sso_denied");
        return user;
    }

    private boolean permitted(BrowserSessions.Key key) {
        if (key.sso() == null) return policy.local();
        if (!policy.sso() || key.tenantId() != policy.tenantId()
                || !policy.fingerprint().equals(key.sso().fingerprint())) return false;
        browser.requireSsoActive(policy.issuer(), key.sso().sessionId());
        return members.current(key);
    }

    BrowserSessions.Subject browserReload(BrowserSessions.Key key) {
        var current = currentUser(key.tenantId(), key.userId());
        if (!permitted(key)) throw new BrowserSessions.Failure(403,
                key.sso() == null ? "local_login_disabled" : "sso_denied");
        if (current == null || current.getTenantId() != key.tenantId() || current.getUserId() != key.userId())
            return null;
        return subject(current, key.sso());
    }

    private BrowserSessions.Subject subject(LoginUserRow row, BrowserSessions.Federation federation) {
        if (row == null) return null;
        var user = row.identity();
        Map<String, Object> profile = Map.of("user_id", user.userId(), "user_num", user.userNum(),
                "user_name", user.userName(), "user_role", user.userRole(), "userrole_id", user.userroleId(),
                "tenant_id", user.tenantId());
        return new BrowserSessions.Subject(user.tenantId(), user.userId(), revision(row, federation), profile,
                sid -> {
                    // A preloaded subject cannot mint a token after its node has been retired.
                    if (federation == null) requireLocal();
                    else if (!permitted(new BrowserSessions.Key(user.tenantId(), user.userId(), sid, federation)))
                        throw new BrowserSessions.Failure(403, "sso_denied");
                    return jwtService.issueBrowser(user, sid);
                }, federation);
    }

    private String revision(LoginUserRow row, BrowserSessions.Federation federation) {
        return federation == null ? jwtService.identityTag(row, policy.localEpoch()) : jwtService.identityTag(row);
    }

    private Optional<SessionGrant> browserGrant(JwtService.TokenSession access) {
        var user = access.user();
        if (browser == null || user.tenantId() == null || user.userId() == null) return Optional.empty();
        try {
            var key = browser.sessionKey(access.sid());
            if (key == null || key.tenantId() != user.tenantId() || key.userId() != user.userId())
                return Optional.empty();
            var row = currentUser(key.tenantId(), key.userId());
            if (!permitted(key)) return Optional.empty();
            if (row == null || !user.equals(row.identity())) {
                browser.revoke(key.sid());
                return Optional.empty();
            }
            String revision = revision(row, key.sso());
            if (!browser.active(key, revision) || access.expiresAtMillis() <= System.currentTimeMillis())
                return Optional.empty();
            return Optional.of(new SessionGrant(user, key.sid(), revision, access.expiresAtMillis(), access.rsaSigned()));
        } catch (BrowserSessions.Failure failure) {
            if (failure.status() == 503) throw new SessionUnavailableException();
            return Optional.empty();
        }
    }

    /** Recheck the same signed session, account and role after an eligible business response. */
    boolean recordActivity(String authorization) {
        if (authorization == null || !authorization.startsWith("Bearer ")) return false;
        var access = jwtService.parseSession(authorization.substring(7)).orElse(null);
        if (access == null) return false;
        if (!BrowserSessions.isBrowser(access.sid())) return false;
        var grant = browserGrant(access).orElse(null);
        if (grant == null) return false;
        var key = browser.sessionKey(grant.sid());
        return key != null && key.tenantId() == grant.user().tenantId() && key.userId() == grant.user().userId()
                && permitted(key) && browser.touch(key, grant.identityTag());
    }
}
