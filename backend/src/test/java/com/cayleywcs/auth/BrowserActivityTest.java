package com.cayleywcs.auth;

import com.cayleywcs.common.api.ApiResponse;
import com.cayleywcs.connection.ConnectionSnapshot;
import com.cayleywcs.device.endpoint.DeviceEndpointService.ProbeResult;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.servlet.HandlerMapping;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class BrowserActivityTest {
    @Test void businessOperationsRequirePositiveEnvelopesAndResults() {
        for (String route : List.of("/application/create", "/protocol/point/delete", "/binding/grant",
                "/dict/type/update", "/fault-code/list", "/webhook/detail", "/alarm/ack", "/stats/alarm-top",
                "/dashboard/selection", "/program/list", "/program/import", "/program/parameter/save",
                "/program/task/publish", "/collection/save", "/endpoint/save", "/agv/create", "/telemetry/history")) {
            assertTrue(BrowserActivity.successful(route, ApiResponse.success(true)), route);
            assertFalse(BrowserActivity.successful(route, ApiResponse.success(false)), route);
            assertFalse(BrowserActivity.successful(route, ApiResponse.success(null)), route);
            assertFalse(BrowserActivity.successful(route, ApiResponse.error("forbidden", 403, true)), route);
            assertFalse(BrowserActivity.successful(route, new ApiResponse<>(true, 409, "", true)), route);
        }
    }

    @Test void automationAndUnknownRoutesStayExcludedEvenWithAnActivityHint() {
        for (String route : List.of("/dashboard/devices", "/connection/status", "/connection/state",
                "/connection/applications", "/alarm/active", "/program/runs", "/program/detail", "/program/current",
                "/binding/check", "/agv/list", "/agv/state", "/agv/navigation/state", "/agv/navigation/reconcile",
                "/telemetry/latest", "/telemetry/gateway/list", "/telemetry/gateway/applications",
                "/monitor/ws-ticket", "/ws/monitor", "/health", "/system/token", "/open/task/query",
                "/open/task/dispatch", "/auth/v2/refresh", "/refresh-token", "/login", "/logout",
                "/program/new-endpoint", "/program/list/", "/program/list;foo")) {
            assertFalse(BrowserActivity.successful(route, ApiResponse.success(true)), route);
        }
    }

    @Test void deviceAndExecutionResultsCanFailInsideASuccessfulEnvelope() {
        for (boolean ok : List.of(true, false)) {
            assertEquals(ok, BrowserActivity.successful("/endpoint/test", ApiResponse.success(new ProbeResult(ok, 1, ""))));
            var snapshot = new ConnectionSnapshot(1L, "", "", "", "", ok ? "RUNNING" : "FAILED", 0, 0, Map.of());
            assertEquals(ok, BrowserActivity.successful("/connection/reconnect", ApiResponse.success(snapshot)));
            assertEquals(ok, BrowserActivity.successful("/connection/state/set",
                    ApiResponse.success(Map.of("quality", ok ? "good" : "bad"))));
            assertEquals(ok, BrowserActivity.successful("/agv/navigation/send",
                    ApiResponse.success(Map.of("status", ok ? "accepted" : "unknown"))));
            assertEquals(ok, BrowserActivity.successful("/agv/navigation/acknowledge",
                    ApiResponse.success(Map.of("needsAcknowledgement", !ok))));
            assertEquals(ok, BrowserActivity.successful("/program/start",
                    ApiResponse.success(Map.of("state", ok ? "running" : "failed"))));
        }
    }

    @Test void exactControllerRouteAndCompletedHttpResponseAreRequired() {
        String path = "/application/list";
        String origin = "https://wcs.verify.invalid";
        var activity = new BrowserActivity(origin);
        var request = new MockHttpServletRequest("POST", path);
        var response = new MockHttpServletResponse();
        request.addHeader("Origin", origin);
        request.addHeader("Authorization", "Bearer test");
        request.addHeader("X-Session-Activity", "user");
        Runnable accept = () -> activity.beforeBodyWrite(ApiResponse.success(List.of()), null, MediaType.APPLICATION_JSON,
                null, new ServletServerHttpRequest(request), null);
        accept.run();
        assertFalse(BrowserActivity.completed(request, response));
        request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, path);
        accept.run();
        assertTrue(BrowserActivity.completed(request, response));
        response.setStatus(500);
        assertFalse(BrowserActivity.completed(request, response));
        response.setStatus(200);
        request.setAsyncStarted(true);
        assertFalse(BrowserActivity.completed(request, response));
        request.setAsyncStarted(false);
        request.addHeader("Authorization", "Bearer duplicate");
        accept.run();
        assertFalse(BrowserActivity.completed(request, response));
    }
}
