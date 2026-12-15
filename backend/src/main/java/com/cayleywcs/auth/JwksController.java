package com.cayleywcs.auth;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Public infrastructure endpoint. Do not wrap the published JWK Set in the business envelope. */
@RestController
public class JwksController {
    static final String PATH = "/.well-known/jwks.json";
    private final BusinessJwtKeys keys;

    public JwksController(BusinessJwtKeys keys) {
        this.keys = keys;
    }

    public static boolean isEndpoint(HttpServletRequest request) {
        return "GET".equals(request.getMethod()) && PATH.equals(request.getRequestURI())
                && request.getQueryString() == null;
    }

    @GetMapping(value = PATH, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> jwks(HttpServletRequest request) {
        if (!isEndpoint(request) || !keys.available()) return ResponseEntity.notFound().build();
        return ResponseEntity.ok(keys.jwks());
    }
}
