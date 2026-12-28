package com.cayleywcs.auth;

import com.cayleywcs.common.api.ApiResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;

/** Authentication failures raised before MVC still use the public API error envelope. */
public final class AuthErrorResponse {
    private static final ObjectMapper JSON = new ObjectMapper();

    private AuthErrorResponse() {}

    public static void write(HttpServletResponse response, int status, String message) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write(JSON.writeValueAsString(ApiResponse.error(message, status)));
    }
}
