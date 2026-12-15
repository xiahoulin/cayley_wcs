package com.cayleywcs.auth;

import com.cayleywcs.common.api.ApiResponse;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** The private IdP callback authenticates its own signed event. Browser management stays bearer-protected. */
@RestController
@RequestMapping(consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
public class SsoController {
    private static final String OPTIONS = "/auth/options";
    private static final String START = "/auth/sso/start";
    private static final String COMPLETE = "/auth/sso/complete";
    private static final String BACKCHANNEL = "/auth/sso/backchannel-logout";
    private static final String SSO_LOGOUT = "/auth/sso/logout";
    private static final String MEMBERS = "/auth/sso/members";
    private static final String BIND = "/auth/sso/bind";
    private static final String DISABLE = "/auth/sso/disable";
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final LoginPolicy policy;
    private final OidcLogin oidc;
    private final SsoMemberships members;
    private final BrowserSessions browser;
    private final AuthService auth;

    public SsoController(LoginPolicy policy, OidcLogin oidc, SsoMemberships members,
                         BrowserSessions browser, AuthService auth) {
        this.policy = policy;
        this.oidc = oidc;
        this.members = members;
        this.browser = browser;
        this.auth = auth;
    }

    public static boolean publicEndpoint(HttpServletRequest request) {
        // The logout handler verifies the bearer itself, without authenticating it for other actions.
        if (BACKCHANNEL.equals(request.getRequestURI())) return "POST".equals(request.getMethod());
        return "POST".equals(request.getMethod()) && request.getQueryString() == null
                && Set.of(OPTIONS, START, COMPLETE, SSO_LOGOUT, "/logout").contains(request.getRequestURI());
    }

    @PostMapping({OPTIONS, START, COMPLETE, SSO_LOGOUT})
    public ApiResponse<?> exchange(@RequestBody(required = false) byte[] body,
                                   HttpServletRequest request, HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        if (!publicEndpoint(request)) throw invalid();
        String path = request.getRequestURI();
        if (SSO_LOGOUT.equals(path)) {
            emptyObject(body);
            String status = browser.logoutSso(request, response, auth::browserReload, policy.issuer(), oidc::endSession);
            return ApiResponse.success(Map.of("status", status));
        }
        if (OPTIONS.equals(path)) {
            if (body != null) emptyObject(body);
            try {
                return ApiResponse.success(policy.options());
            } catch (org.springframework.web.server.ResponseStatusException stale) {
                if (stale.getStatusCode().value() != 503) throw stale;
                throw new SessionUnavailableException();
            }
        }
        if (!policy.sso()) throw new BrowserSessions.Failure(404, "sso_disabled");
        if (START.equals(path)) {
            emptyObject(body);
            return ApiResponse.success(oidc.start(request));
        }
        if (!COMPLETE.equals(path)) throw invalid();
        var identity = oidc.complete(request, body);
        browser.requireSsoActive(identity.issuer(), identity.sessionId());
        var member = members.arrive(identity);
        if ("PENDING".equals(member.status())) return ApiResponse.success(Map.of("status", "PENDING"));
        return ApiResponse.success(browser.login(request, response, () -> auth.browserSso(member, identity), identity.idToken()));
    }

    // OIDC Back-Channel Logout is a server-to-server form POST. No browser credentials or redirects.
    @PostMapping(value = BACKCHANNEL, consumes = MediaType.ALL_VALUE, produces = MediaType.ALL_VALUE)
    public ResponseEntity<Void> backchannel(HttpServletRequest request) {
        try {
            if (!policy.sso()) return status(404);
            if (!BACKCHANNEL.equals(request.getRequestURI()) || request.getQueryString() != null
                    || request.getHeader("Authorization") != null || request.getHeader("Origin") != null
                    || request.getContentLengthLong() > 33000 || request.getContentType() == null
                    || Collections.list(request.getHeaders("Content-Type")).size() != 1
                    || !MediaType.APPLICATION_FORM_URLENCODED_VALUE.equalsIgnoreCase(
                            request.getContentType().split(";", 2)[0].strip())) return status(400);
            String[] tokens = request.getParameterValues("logout_token");
            if (tokens == null || tokens.length != 1 || tokens[0].isBlank() || tokens[0].length() > 32768
                    || request.getParameterMap().size() != 1) return status(400);
            String sessionId = oidc.logoutSession(tokens[0]);
            browser.revokeSso(policy.issuer(), sessionId);
            return status(200);
        } catch (OidcLogin.Failure failure) {
            return status(failure.status() == 401 ? 400 : failure.status());
        } catch (BrowserSessions.Failure | SessionUnavailableException ignored) {
            return status(503);
        }
    }

    private static ResponseEntity<Void> status(int status) {
        var result = ResponseEntity.status(status).header("Cache-Control", "no-store");
        if (status == 503) result.header("Retry-After", "3");
        return result.build();
    }

    @PostMapping({MEMBERS, BIND, DISABLE})
    public ApiResponse<?> manage(@RequestBody(required = false) byte[] body,
                                 HttpServletRequest request, HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        if (request.getQueryString() != null) throw invalid();
        String authorization = request.getHeader("Authorization");
        if (authorization == null || !authorization.startsWith("Bearer ")
                || Collections.list(request.getHeaders("Authorization")).size() != 1) throw invalid();
        var grant = auth.grant(authorization.substring(7))
                .orElseThrow(() -> new BrowserSessions.Failure(403, "sso_denied"));
        String path = request.getRequestURI();
        if (MEMBERS.equals(path)) {
            emptyObject(body);
            return ApiResponse.success(members.list(grant));
        }
        var command = object(body);
        long id = positive(command.path("id"));
        long version = positive(command.path("version"));
        if (BIND.equals(path) && command.size() == 3) {
            return ApiResponse.success(members.bind(grant, id, version, positive(command.path("user_id"))));
        }
        if (DISABLE.equals(path) && command.size() == 2) {
            return ApiResponse.success(members.disable(grant, id, version));
        }
        throw invalid();
    }

    @ExceptionHandler(OidcLogin.Failure.class)
    ResponseEntity<ApiResponse<Void>> failure(OidcLogin.Failure failure) {
        var response = ResponseEntity.status(failure.status()).header("Cache-Control", "no-store");
        if (failure.status() == 503) response.header("Retry-After", "3");
        return response.body(ApiResponse.error(failure.code(), failure.status()));
    }

    private static BrowserSessions.Failure invalid() {
        return new BrowserSessions.Failure(400, "invalid_auth_request");
    }

    private static void emptyObject(byte[] body) {
        if (!object(body).isEmpty()) throw invalid();
    }

    private static JsonNode object(byte[] body) {
        if (body == null || body.length > 2048) throw invalid();
        try {
            JsonNode value = JSON.readTree(body);
            if (value == null || !value.isObject()) throw invalid();
            return value;
        } catch (IOException ignored) {
            throw invalid();
        }
    }

    private static long positive(JsonNode value) {
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() < 1
                || value.longValue() > 9007199254740991L) throw invalid();
        return value.longValue();
    }
}
