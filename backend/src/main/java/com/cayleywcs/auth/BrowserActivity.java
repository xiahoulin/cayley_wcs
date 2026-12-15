package com.cayleywcs.auth;

import com.cayleywcs.common.api.ApiResponse;
import com.cayleywcs.connection.ConnectionSnapshot;
import com.cayleywcs.device.endpoint.DeviceEndpointService;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.MethodParameter;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;

import java.util.Map;
import java.util.Set;

/** Classify the MVC result, never authenticate or authorize via a client-supplied activity hint. */
@RestControllerAdvice
public final class BrowserActivity implements ResponseBodyAdvice<Object> {
    private static final String SUCCESS = BrowserActivity.class.getName() + ".success";
    // Exact Spring mappings only. Polling, device traffic and new routes stay excluded by default.
    private static final Set<String> BUSINESS = Set.of(
            "/application/list", "/application/all", "/application/detail", "/application/create",
            "/application/update", "/application/delete", "/application/reset-secret",
            "/protocol/list", "/protocol/all", "/protocol/detail", "/protocol/create", "/protocol/update",
            "/protocol/delete", "/protocol/clone", "/protocol/point/list", "/protocol/point/create",
            "/protocol/point/update", "/protocol/point/delete",
            "/binding/all", "/binding/granted", "/binding/create", "/binding/update", "/binding/delete", "/binding/grant",
            "/dict/type/list", "/dict/type/create", "/dict/type/update", "/dict/type/delete",
            "/dict/item/list-by-type", "/dict/item/create", "/dict/item/update", "/dict/item/delete",
            "/fault-code/list", "/fault-code/application/list", "/fault-code/create", "/fault-code/update", "/fault-code/delete",
            "/webhook/list", "/webhook/detail", "/webhook/create", "/webhook/update", "/webhook/delete", "/webhook/deliveries",
            "/alarm/list", "/alarm/ack", "/alarm/clear", "/alarm/reset-fault",
            "/stats/task-summary", "/stats/device-utilization", "/stats/alarm-top", "/dashboard/selection",
            "/program/list", "/program/project", "/program/import", "/program/export", "/program/save",
            "/program/parameters", "/program/parameter/save", "/program/parameter/delete",
            "/program/task/list", "/program/task/contract/list", "/program/task/contract/save",
            "/program/task/delete", "/program/task/publish", "/program/task/withdraw",
            "/collection/configuration", "/collection/save", "/connection/close", "/endpoint/list", "/endpoint/save",
            "/agv/create", "/agv/upgrade", "/agv/navigation/enable",
            "/telemetry/gateway/configure", "/telemetry/gateway/enable", "/telemetry/gateway/power", "/telemetry/history");

    private final String origin;

    public BrowserActivity(@Value("${CAYLEYWCS_BROWSER_ORIGIN:}") String origin) {
        this.origin = origin;
    }

    @Override
    public boolean supports(MethodParameter type, Class<? extends HttpMessageConverter<?>> converter) {
        return true;
    }

    @Override
    public Object beforeBodyWrite(Object body, MethodParameter type, MediaType media,
                                  Class<? extends HttpMessageConverter<?>> converter,
                                  ServerHttpRequest request, ServerHttpResponse response) {
        if (request instanceof ServletServerHttpRequest servlet) {
            HttpServletRequest req = servlet.getServletRequest();
            if (eligible(req) && successful(req.getRequestURI(), body)) req.setAttribute(SUCCESS, Boolean.TRUE);
            else req.removeAttribute(SUCCESS);
        }
        return body;
    }

    private boolean eligible(HttpServletRequest req) {
        return !origin.isEmpty() && req.getDispatcherType() == DispatcherType.REQUEST
                && "POST".equals(req.getMethod()) && req.getQueryString() == null
                && "user".equals(single(req, "X-Session-Activity")) && origin.equals(single(req, "Origin"))
                && single(req, "Authorization") != null
                && req.getRequestURI().equals(req.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE));
    }

    private static String single(HttpServletRequest req, String name) {
        var values = req.getHeaders(name);
        if (values == null || !values.hasMoreElements()) return null;
        String first = values.nextElement();
        return values.hasMoreElements() ? null : first;
    }

    static boolean completed(HttpServletRequest req, HttpServletResponse res) {
        return Boolean.TRUE.equals(req.getAttribute(SUCCESS)) && !req.isAsyncStarted() && res.getStatus() == 200;
    }

    static boolean successful(String path, Object body) {
        if (!(body instanceof ApiResponse<?> result) || !result.success() || result.code() != 200) return false;
        Object data = result.data();
        if (data == null || Boolean.FALSE.equals(data)) return false;
        // Some controllers return a successful envelope even for a failed business operation.
        return switch (path) {
            case "/endpoint/test" -> data instanceof DeviceEndpointService.ProbeResult probe && probe.reachable();
            case "/connection/open", "/connection/reconnect" ->
                    data instanceof ConnectionSnapshot snapshot && "RUNNING".equals(snapshot.state());
            case "/connection/state/set" -> data instanceof Map<?, ?> row && "good".equals(row.get("quality"))
                    && row.get("error") == null;
            case "/agv/navigation/send" -> data instanceof Map<?, ?> row && "accepted".equals(row.get("status"));
            case "/agv/navigation/acknowledge" -> data instanceof Map<?, ?> row
                    && Boolean.FALSE.equals(row.get("needsAcknowledgement"));
            case "/program/start", "/program/control" -> data instanceof Map<?, ?> row
                    && row.get("state") instanceof String state && switch (state) {
                        case "running", "pausing", "paused", "resuming", "stopping", "completed", "cancelled" -> true;
                        default -> false;
                    };
            default -> BUSINESS.contains(path);
        };
    }
}
