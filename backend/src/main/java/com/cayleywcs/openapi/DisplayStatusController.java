package com.cayleywcs.openapi;

import com.cayleywcs.common.api.ApiResponse;
import com.cayleywcs.common.exception.ErrorCode;
import com.cayleywcs.common.exception.WcsException;
import jakarta.servlet.http.HttpServletRequest;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class DisplayStatusController {
    private final OpenAccessGuard guard;
    private final DisplayStatusService service;
    private final DisplayOnlyGrants displayOnly;
    private final DisplayPointProjection points;
    private final DisplayActivePrograms programs;

    public DisplayStatusController(OpenAccessGuard guard, DisplayStatusService service, DisplayOnlyGrants displayOnly,
                                   DisplayPointProjection points, DisplayActivePrograms programs) {
        this.guard = guard;
        this.service = service;
        this.displayOnly = displayOnly;
        this.points = points;
        this.programs = programs;
    }

    public record Query(List<Long> appIds) {}

    @PostMapping(value = "/open/device/display-status", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ApiResponse<List<DisplayStatusService.Device>> devices(@RequestBody Query query, HttpServletRequest http) {
        var scope = scope(query, http, "device/display-status");
        return ApiResponse.success(service.devices(scope.tenant(), scope.appIds()).stream()
                .map(device -> points.attach(scope.tenant(), device)).toList());
    }

    @PostMapping(value = "/open/program-task/display-active", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ApiResponse<Map<String, List<DisplayActivePrograms.Run>>> active(@RequestBody Query query, HttpServletRequest http) {
        var scope = scope(query, http, "program-task/display-active");
        return ApiResponse.success(Map.of("rows", programs.find(scope.tenant(), scope.caller(), scope.appIds())));
    }

    private record Scope(long tenant, long caller, Set<Long> appIds) {}

    private Scope scope(Query query, HttpServletRequest http, String action) {
        if (query == null || query.appIds() == null || query.appIds().size() > 256
                || query.appIds().stream().anyMatch(id -> id == null || id < 1)) {
            throw new WcsException(ErrorCode.BAD_REQUEST, "appIds 必须是最多 256 个正整数");
        }
        Long tenant = guard.resolveTenant(http);
        Long caller = guard.resolveCaller(http);
        if (tenant == null || caller == null) throw new WcsException(ErrorCode.OPEN_TOKEN_MISSING, "缺少应用认证上下文");
        var allowed = new HashSet<>(guard.grantedAppIds(http, action));
        query.appIds().stream().filter(id -> displayOnly.allows(tenant, caller, id)).forEach(allowed::add);
        allowed.retainAll(query.appIds());
        return new Scope(tenant, caller, allowed);
    }
}
