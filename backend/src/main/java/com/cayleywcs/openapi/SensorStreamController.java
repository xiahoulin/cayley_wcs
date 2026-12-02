package com.cayleywcs.openapi;

import com.cayleywcs.application.entity.ApplicationEntity;
import com.cayleywcs.binding.BindingService;
import com.cayleywcs.telemetry.stream.SensorStreamBroadcaster;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 共享采集网关的 SSE 推送（应用令牌）。
 *
 * 该路径从 {@link ApplicationTokenFilter} 的 JSON 封装中排除：那条链路会缓存整个响应体，流式永远 flush 不出去，
 * 因此这里显式校验 app_id/app_key/access_token，然后按调用方的应用授权收敛可订阅的网关。
 * 每轮采集完成推一条全量快照；不补发、不落缓存，断线重连即可。
 */
@RestController
public class SensorStreamController {
    private final ApplicationTokenService tokens;
    private final BindingService bindings;
    private final JdbcTemplate jdbc;
    private final SensorStreamBroadcaster broadcaster;
    private final long intervalMs;

    public SensorStreamController(ApplicationTokenService tokens, BindingService bindings, JdbcTemplate jdbc,
                                  SensorStreamBroadcaster broadcaster,
                                  @Value("${cayleywcs.telemetry.stream.interval-ms:2000}") long intervalMs) {
        this.tokens = tokens;
        this.bindings = bindings;
        this.jdbc = jdbc;
        this.broadcaster = broadcaster;
        this.intervalMs = intervalMs;
    }

    @PostMapping(value = "/open/sensor/stream", consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@RequestBody Map<String,Object> body) {
        ApplicationEntity app = tokens.validate(text(body, "app_id"), text(body, "app_key"), text(body, "access_token"));
        Set<Long> gateways = visibleGateways(app);
        SseEmitter emitter = broadcaster.subscribe(gateways);
        try {
            Map<String,Object> ready = new LinkedHashMap<>();
            ready.put("serverTimeMillis", System.currentTimeMillis());
            ready.put("intervalMs", intervalMs);
            ready.put("gateways", gatewayInfo(app.getTenant_id(), gateways));
            emitter.send(SseEmitter.event().name("ready").data(ready, MediaType.APPLICATION_JSON));
        } catch (IOException ex) {
            emitter.completeWithError(ex);
        }
        return emitter;
    }

    /** 可见网关：自身或已授权应用作为网关应用/归属车辆/旧传感器应用。 */
    private Set<Long> visibleGateways(ApplicationEntity app) {
        List<Long> apps = new ArrayList<>(bindings.grantedIds(app.getId(), app.getTenant_id()));
        if (!apps.contains(app.getId())) apps.add(app.getId());
        String marks = String.join(",", Collections.nCopies(apps.size(), "?"));
        Object[] params = new Object[apps.size() * 3 + 1];
        params[0] = app.getTenant_id();
        for (int index = 0; index < apps.size(); index++) {
            params[index + 1] = apps.get(index);
            params[apps.size() + index + 1] = apps.get(index);
            params[apps.size() * 2 + index + 1] = apps.get(index);
        }
        return Set.copyOf(jdbc.queryForList("select g.id from wcs_sensor_gateway g"
                + " where g.is_valid=true and g.tenant_id=?"
                + " and (g.application_id in (" + marks + ") or g.agv_app_id in (" + marks + ")"
                + " or exists(select 1 from wcs_sensor_application s where s.gateway_id=g.id"
                + " and s.tenant_id=g.tenant_id and s.app_id in (" + marks + "))) order by g.id", Long.class, params));
    }

    private List<Map<String,Object>> gatewayInfo(Long tenantId, Set<Long> gateways) {
        if (gateways.isEmpty()) return List.of();
        String marks = String.join(",", Collections.nCopies(gateways.size(), "?"));
        Object[] params = new Object[gateways.size() + 1];
        params[0] = tenantId;
        int index = 1;
        for (Long gatewayId : gateways) params[index++] = gatewayId;
        return jdbc.query("select g.id,a.app_code from wcs_sensor_gateway g"
                + " left join wcs_application a on a.id=g.application_id and a.tenant_id=g.tenant_id"
                + " where g.tenant_id=? and g.id in (" + marks + ") order by g.id",
                (rs, row) -> {
                    Map<String,Object> item = new LinkedHashMap<>();
                    item.put("gatewayId", rs.getLong(1));
                    item.put("applicationCode", rs.getString(2));
                    return item;
                }, params);
    }

    private static String text(Map<String,Object> body, String field) {
        Object value = body == null ? null : body.get(field);
        return value instanceof String text && !text.isBlank() ? text : null;
    }
}
