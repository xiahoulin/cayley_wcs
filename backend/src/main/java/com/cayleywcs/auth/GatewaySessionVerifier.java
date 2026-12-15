package com.cayleywcs.auth;

import org.springframework.stereotype.Component;

/** Internal mTLS listener only. A check never renews a session or records user activity. */
@Component
public class GatewaySessionVerifier {
    private final AuthService auth;
    private final JwtService jwt;
    private final LoginPolicy policy;
    private final BrowserSessions browser;

    public GatewaySessionVerifier(AuthService auth, JwtService jwt, LoginPolicy policy, BrowserSessions browser) {
        this.auth = auth;
        this.jwt = jwt;
        this.policy = policy;
        this.browser = browser;
    }

    public int check(String token) {
        try {
            // The same grant as delegated access checks the live session, account, revisions and SSO binding.
            var grant = auth.grant(token).orElse(null);
            if (grant == null) return denied(token);
            if (!grant.rsaSigned() || !(JwtService.isClassic(grant.sid()) || BrowserSessions.isBrowser(grant.sid()))
                    || grant.expiresAtMillis() <= System.currentTimeMillis()) return 401;
            return grant.user().tenantId() == policy.tenantId() ? 204 : 403;
        } catch (BrowserSessions.Failure failure) {
            return switch (failure.status()) {
                case 401, 403 -> failure.status();
                default -> 503;
            };
        } catch (RuntimeException unavailable) {
            return 503;
        }
    }

    // grant deliberately collapses denial reasons. Only classify a denial here, never authorize on a retry.
    private int denied(String token) {
        var access = jwt.parseSession(token).orElse(null);
        if (access == null || !access.rsaSigned()) return 401;
        if (access.user().tenantId() != policy.tenantId()) return 403;
        if (JwtService.isClassic(access.sid())) return policy.local() ? 401 : 403;
        if (!BrowserSessions.isBrowser(access.sid())) return 401;
        var key = browser.sessionKey(access.sid());
        if (key == null || !access.sid().equals(key.sid()) || key.tenantId() != access.user().tenantId()
                || key.userId() != access.user().userId()) return 401;
        if (key.sso() == null) return policy.local() ? 401 : 403;
        return policy.sso() && policy.fingerprint().equals(key.sso().fingerprint()) ? 401 : 403;
    }
}
