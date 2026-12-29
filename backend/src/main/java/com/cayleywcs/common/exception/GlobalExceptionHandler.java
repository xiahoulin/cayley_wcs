package com.cayleywcs.common.exception;

import com.cayleywcs.common.api.ApiResponse;
import com.cayleywcs.adapter.ProtocolException;
import com.cayleywcs.adapter.rm.RobotManagerAdapter;
import com.cayleywcs.adapter.seer.SeerTcpAdapter;
import com.cayleywcs.program.ProgramProtocolExecutor;
import com.cayleywcs.program.ProgramApplicationLease;
import com.cayleywcs.common.diagnostic.Diagnostics;
import com.cayleywcs.auth.SessionUnavailableException;
import com.cayleywcs.auth.BrowserSessions;
import com.cayleywcs.auth.PasswordAttempts;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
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
        log.warn("WcsException code={} msg={}", ex.getCode(), Diagnostics.publicMessage(ex.getMessage()));
        if (ex instanceof ProgramApplicationLease.RouteConflict conflict)
            return ApiResponse.failure(ex.getCode(), ex.getMessage(), conflict.code, "engine");
        if (ex instanceof SeerTcpAdapter.NavigationSafetyFailure safety)
            return ApiResponse.failure(ex.getCode(), ex.getMessage(), safety.code, "protocol");
        if (ex instanceof SeerTcpAdapter.StationCancelConfirmationRequired)
            return ApiResponse.failure(ex.getCode(), ex.getMessage(), "NAVIGATION_CANCEL_CONFIRMATION_REQUIRED", "protocol");
        if (ex instanceof ProtocolException protocol && protocol.details().get("reason") instanceof String reason)
            return ApiResponse.failure(ex.getCode(), ex.getMessage(), "PROTOCOL_" + reason, "protocol");
        return ApiResponse.error(ex.getMessage(), ex.getCode());
    }

    @ExceptionHandler(RobotManagerAdapter.RmFailure.class)
    public ApiResponse<?> handleRm(RobotManagerAdapter.RmFailure ex) {
        return operationFailure(ErrorCode.PROTOCOL_IO_ERROR, ex.code, ex.source, ex.getMessage(), ex.rmError);
    }

    @ExceptionHandler(ProgramProtocolExecutor.Failure.class)
    public ApiResponse<?> handleProgram(ProgramProtocolExecutor.Failure ex) {
        return operationFailure(ErrorCode.TASK_STATE_ILLEGAL, ex.code, ex.source, ex.getMessage(), ex.details.get("rmError"));
    }

    private static ApiResponse<?> operationFailure(ErrorCode category, String code, String source, String message, Object rmError) {
        // Only the adapter's filtered evidence is public. Never return the full protocol context.
        if (!(rmError instanceof Map<?, ?> error) || error.isEmpty())
            return ApiResponse.failure(category.code(), message, code, source);
        return new ApiResponse<>(false, category.code(), message, Map.of("rmError", error),
                Diagnostics.of(code, source, message));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ApiResponse<Void> handleIllegalArgument(IllegalArgumentException ex) {
        log.warn("IllegalArgument: {}", Diagnostics.publicMessage(ex.getMessage()));
        return ApiResponse.error(ex.getMessage(), ErrorCode.BAD_REQUEST.code());
    }

    @ExceptionHandler({MethodArgumentNotValidException.class, HttpMessageNotReadableException.class,
            HttpMediaTypeNotSupportedException.class, HttpRequestMethodNotSupportedException.class, MissingRequestHeaderException.class})
    public ApiResponse<Void> handleBadRequest(Exception ex) {
        if (ex instanceof HttpRequestMethodNotSupportedException)
            return ApiResponse.failure(ErrorCode.BAD_REQUEST.code(), "请求方式不受支持", "WCS_METHOD_UNSUPPORTED", "wcs");
        if (ex instanceof HttpMediaTypeNotSupportedException)
            return ApiResponse.failure(ErrorCode.BAD_REQUEST.code(), "请求体格式不受支持", "WCS_MEDIA_UNSUPPORTED", "wcs");
        if (ex instanceof MissingRequestHeaderException missing)
            return ApiResponse.failure(ErrorCode.BAD_REQUEST.code(), "缺少请求头 " + missing.getHeaderName(), "WCS_HEADER_MISSING", "wcs");
        if (ex instanceof MethodArgumentNotValidException invalid) {
            var field = invalid.getBindingResult().getFieldError();
            String message = field == null ? "请求字段校验失败" : "请求字段校验失败（" + field.getField() + "）";
            return ApiResponse.failure(ErrorCode.BAD_REQUEST.code(), message, "WCS_VALIDATION_FAILED", "wcs");
        }
        return ApiResponse.failure(ErrorCode.BAD_REQUEST.code(), "请求体解析失败", "WCS_BODY_INVALID", "wcs");
    }

    @ExceptionHandler(IllegalStateException.class)
    public ApiResponse<Void> handleIllegalState(IllegalStateException ex) {
        log.warn("IllegalState: {}", Diagnostics.publicMessage(ex.getMessage()));
        return ApiResponse.error(ex.getMessage(), ErrorCode.CONFLICT.code());
    }

    @ExceptionHandler(Exception.class)
    public ApiResponse<Void> handleOther(Exception ex) {
        String reference = java.util.UUID.randomUUID().toString();
        log.error("Unhandled exception ref={}", reference, ex);
        String message = ErrorCode.INTERNAL_ERROR.message();
        return new ApiResponse<>(false, ErrorCode.INTERNAL_ERROR.code(), message, null,
                Diagnostics.of("WCS_INTERNAL_ERROR", "wcs", message + "（追踪号 " + reference + "）"));
    }

    @ExceptionHandler(org.springframework.web.servlet.resource.NoResourceFoundException.class)
    public ApiResponse<Void> handleMissingEndpoint(Exception ex) {
        return ApiResponse.error("接口不存在或已退役",404);
    }
}
