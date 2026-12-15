package com.cayleywcs.auth;

import com.cayleywcs.common.api.ApiResponse;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping(consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
public class AuthController {
    private final AuthService authService;

    public AuthController(AuthService authService) {
        this.authService = authService;
    }

    @PostMapping("/login")
    ApiResponse<LoginResponse> login(@RequestBody LoginRequest request) {
        return authService.login(request)
                .<ApiResponse<LoginResponse>>map(ApiResponse::success)
                .orElseGet(() -> ApiResponse.error("login_failed"));
    }

    @PostMapping("/logout")
    ApiResponse<Boolean> logout(@RequestHeader(value = "Authorization", required = false) String authorization) {
        // Verify a signed session solely for revocation, even after its login source was disabled.
        if (authorization == null || !authorization.startsWith("Bearer ") || !authService.logout(authorization.substring(7)))
            throw new BrowserSessions.Failure(401, "session_not_revocable");
        return ApiResponse.success(true);
    }

    @PostMapping("/refresh-token")
    ApiResponse<String> refreshToken(@RequestBody RefreshTokenRequest request) {
        return authService.refreshToken(request)
                .<ApiResponse<String>>map(ApiResponse::success)
                .orElseGet(() -> ApiResponse.error("refreshtoken_failure"));
    }
}
