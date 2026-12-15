package com.cayleywcs.auth;

import com.cayleywcs.common.api.ApiResponse;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;

/** Same-origin browser-only protocol. Refresh and device credentials are accepted from cookies only. */
@RestController
@RequestMapping(consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
public class BrowserAuthController {
    public static final String LOGIN = "/auth/v2/login";
    public static final String REFRESH = "/auth/v2/refresh";
    public static final String LOGOUT = "/auth/v2/logout";
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final BrowserSessions sessions;
    private final AuthService auth;

    public BrowserAuthController(BrowserSessions sessions, AuthService auth) {
        this.sessions = sessions;
        this.auth = auth;
    }

    public static boolean endpoint(String path) {
        return LOGIN.equals(path) || REFRESH.equals(path) || LOGOUT.equals(path);
    }

    @PostMapping({LOGIN, REFRESH, LOGOUT})
    public ResponseEntity<ApiResponse<?>> handle(@RequestBody(required = false) byte[] body,
                                                  HttpServletRequest request, HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        if (LOGIN.equals(request.getRequestURI())) auth.requireLocal();
        JsonNode json;
        try {
            json = body == null ? null : JSON.readTree(body);
        } catch (IOException invalid) {
            return badRequest();
        }
        if (json == null || !json.isObject()) return badRequest();
        String path = request.getRequestURI();
        if (LOGIN.equals(path)) {
            if (json.size() != 2 || !json.path("user_name").isTextual()
                    || !json.path("password").isTextual()) return badRequest();
            var login = new LoginRequest(json.get("user_name").textValue(), json.get("password").textValue());
            return ResponseEntity.ok(ApiResponse.success(sessions.login(request, response,
                    () -> auth.browserLogin(login))));
        }
        if (!json.isEmpty()) return badRequest();
        if (REFRESH.equals(path)) {
            return ResponseEntity.ok(ApiResponse.success(sessions.refresh(request, response, auth::browserReload)));
        }
        if (!LOGOUT.equals(path)) return badRequest();
        sessions.logout(request, response, key -> { });
        return ResponseEntity.ok(ApiResponse.success(true));
    }

    private static ResponseEntity<ApiResponse<?>> badRequest() {
        return ResponseEntity.badRequest().body(ApiResponse.error("invalid_browser_request", 400));
    }
}
