package com.cayleywcs.common.exception;

import com.cayleywcs.common.api.ApiResponse;
import com.cayleywcs.auth.SessionUnavailableException;
import com.cayleywcs.auth.BrowserSessions;
import com.cayleywcs.auth.PasswordAttempts;
import org.springframework.http.ResponseEntity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * 全局异常处理（CayleyWMS 当前缺失，作为 WCS 的改进）。
 * 使用 {@link ApiResponse#error}，认证拒绝保留对应的 HTTP 状态码，普通业务异常沿用 HTTP 200。
 */
@RestControllerAdvice
public class GlobalExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(PasswordAttempts.Rejected.class)
    public ResponseEntity<ApiResponse<Void>> handlePasswordAttempts(PasswordAttempts.Rejected failure) {
        var response = ResponseEntity.status(failure.status()).header("Cache-Control", "no-store");
        if (failure.status() == 429) response.header("Retry-After", Integer.toString(failure.retryAfterSeconds()));
        return response.body(ApiResponse.error(failure.getMessage(), failure.status()));
    }

    @ExceptionHandler(BrowserSessions.Failure.class)
    public ResponseEntity<ApiResponse<Void>> handleBrowserFailure(BrowserSessions.Failure failure) {
        var response = ResponseEntity.status(failure.status()).header("Cache-Control", "no-store");
        if (failure.status() == 503) response.header("Retry-After", "3");
        return response.body(ApiResponse.error(failure.code(), failure.status()));
    }

    @ExceptionHandler(SessionUnavailableException.class)
    public ResponseEntity<ApiResponse<Void>> handleSessionUnavailable(SessionUnavailableException ex) {
        return ResponseEntity.status(503).header("Retry-After", "3")
                .body(ApiResponse.error(ex.getMessage(), 503));
    }

    @ExceptionHandler(WcsException.class)
    public ApiResponse<Void> handleWcs(WcsException ex) {
        log.warn("WcsException code={} msg={}", ex.getCode(), ex.getMessage());
        return ApiResponse.error(ex.getMessage(), ex.getCode());
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ApiResponse<Void> handleIllegalArgument(IllegalArgumentException ex) {
        log.warn("IllegalArgument: {}", ex.getMessage());
        return ApiResponse.error(ex.getMessage(), ErrorCode.BAD_REQUEST.code());
    }

    @ExceptionHandler({MethodArgumentNotValidException.class, HttpMessageNotReadableException.class})
    public ApiResponse<Void> handleBadRequest(Exception ex) {
        log.warn("Bad request: {}", ex.getMessage());
        return ApiResponse.error("请求体解析失败", ErrorCode.BAD_REQUEST.code());
    }

    @ExceptionHandler(IllegalStateException.class)
    public ApiResponse<Void> handleIllegalState(IllegalStateException ex) {
        log.warn("IllegalState: {}", ex.getMessage());
        return ApiResponse.error(ex.getMessage(), ErrorCode.CONFLICT.code());
    }

    @ExceptionHandler(Exception.class)
    public ApiResponse<Void> handleOther(Exception ex) {
        log.error("Unhandled exception", ex);
        return ApiResponse.error(ErrorCode.INTERNAL_ERROR.message(), ErrorCode.INTERNAL_ERROR.code());
    }

    @ExceptionHandler(org.springframework.web.servlet.resource.NoResourceFoundException.class)
    public ApiResponse<Void> handleMissingEndpoint(Exception ex) {
        return ApiResponse.error("接口不存在或已退役",404);
    }
}
