package com.cayleywcs.common.api;

import com.cayleywcs.common.diagnostic.Diagnostics;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Map;

/**
 * 保留原有响应字段，失败时另外提供可展示的诊断。
 */
public record ApiResponse<T>(
        @JsonProperty("isSuccess") boolean success,
        int code,
        String errorMessage,
        T data,
        @JsonInclude(JsonInclude.Include.NON_NULL) Map<String, String> diagnostic
) {
    public ApiResponse(boolean success, int code, String errorMessage, T data) {
        this(success, code, errorMessage, data, null);
    }

    public ApiResponse {
        if (success) diagnostic = null;
        else {
            if (diagnostic == null) diagnostic = Diagnostics.http(code, errorMessage);
            errorMessage = Diagnostics.publicMessage(errorMessage);
        }
    }

    public static <T> ApiResponse<T> failure(int code, String message, String reasonCode, String source) {
        return new ApiResponse<>(false, code, message, null, Diagnostics.of(reasonCode, source, message));
    }

    public static <T> ApiResponse<T> success(T data) {
        return new ApiResponse<>(true, 200, "", data);
    }

    public static <T> ApiResponse<T> error(String errorMessage) {
        return error(errorMessage, 400, null);
    }

    public static <T> ApiResponse<T> error(String errorMessage, int code) {
        return error(errorMessage, code, null);
    }

    public static <T> ApiResponse<T> error(String errorMessage, int code, T data) {
        return new ApiResponse<>(false, code, errorMessage, data);
    }
}
