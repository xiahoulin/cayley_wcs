package com.cayleywcs.auth;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;

@Component
public class JwtAuthenticationFilter extends OncePerRequestFilter {
    private static final Logger log = LoggerFactory.getLogger(JwtAuthenticationFilter.class);
    private final AuthService authService;

    public JwtAuthenticationFilter(AuthService authService) {
        this.authService = authService;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String uri = request.getRequestURI();
        return JwksController.isEndpoint(request) || SsoController.publicEndpoint(request)
                || ("POST".equals(request.getMethod()) && BrowserAuthController.endpoint(uri))
                || uri.startsWith("/open/") || "/system/token".equals(uri) || "/login".equals(uri)
                || "/refresh-token".equals(uri) || "/health".equals(uri);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        String authorization = request.getHeader("Authorization");
        if (authorization != null && authorization.startsWith("Bearer ")) {
            try {
                authService.authenticate(authorization.substring("Bearer ".length()))
                        .ifPresent(user -> {
                            var authentication = new UsernamePasswordAuthenticationToken(user, null, List.of());
                            authentication.setDetails(new WebAuthenticationDetailsSource().buildDetails(request));
                            SecurityContextHolder.getContext().setAuthentication(authentication);
                        });
            } catch (SessionUnavailableException ex) {
                response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
                response.setContentType("application/json;charset=UTF-8");
                response.setHeader("Retry-After", "3");
                response.getWriter().write("{\"isSuccess\":false,\"code\":503,\"errorMessage\":\"认证存储暂不可用，请稍后重试\",\"data\":null}");
                return;
            }
        }
        filterChain.doFilter(request, response);
        // Only after MVC has written the entire synchronous response successfully. A dependency
        // failure here must not turn an already committed mutation into a retryable error.
        if (BrowserActivity.completed(request, response)) {
            try {
                authService.recordActivity(authorization);
            } catch (RuntimeException ignored) {
                log.warn("WCS browser activity could not be recorded");
            }
        }
    }
}
