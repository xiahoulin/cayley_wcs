package com.cayleywcs.openapi;

import com.cayleywcs.common.exception.WcsException;
import com.cayleywcs.connection.DeviceStateService;
import com.cayleywcs.dashboard.impl.DashboardServiceImpl;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;

@Component
public class DisplayPointProjection {
    private static final Logger log = LoggerFactory.getLogger(DisplayPointProjection.class);
    private final JdbcTemplate jdbc;
    private final DeviceStateService states;
    private final ObjectMapper json = new ObjectMapper();
    private final long selectionTenant;
    private final long selectionUser;

    public DisplayPointProjection(JdbcTemplate jdbc, DeviceStateService states,
                                  @Value("${CAYLEYWCS_DISPLAY_DASHBOARD_USER:0:0}") String configuration) {
        this.jdbc = jdbc;
        this.states = states;
        if (!configuration.matches("\\d+:\\d+")) throw new IllegalArgumentException("Display dashboard user expects tenant:user");
        var parts = configuration.split(":");
        selectionTenant = Long.parseLong(parts[0]);
        selectionUser = Long.parseLong(parts[1]);
    }

    public DisplayStatusService.Device attach(long tenant, DisplayStatusService.Device device) {
        try {
            var state = states.state(device.appId());
            var points = DashboardServiceImpl.points(state);
            var selected = new HashSet<>(DashboardServiceImpl.selectedFields(String.valueOf(state.get("deviceType")),
                    points, selection(tenant, device.appId())));
            var result = new ArrayList<DisplayStatusService.Metric>();
            long now = System.currentTimeMillis();
            for (var point : points) {
                if (selected.contains(point.get("key"))) append(result, point, now, device.state());
            }
            return device.withPoints(List.copyOf(result));
        } catch (WcsException ex) {
            log.debug("Display point definitions unavailable for app {}", device.appId());
            return device;
        }
    }

    private List<String> selection(long tenant, long app) {
        if (tenant != selectionTenant || selectionUser == 0) return null;
        var rows = jdbc.queryForList("""
                select fields from wcs_dashboard_point_selection where tenant_id=? and user_id=? and app_id=?
                """, String.class, tenant, selectionUser, app);
        if (rows.isEmpty()) return null;
        try {
            return json.readValue(rows.getFirst(), new TypeReference<List<String>>() {});
        } catch (java.io.IOException ex) {
            log.warn("Invalid display selection for app {}", app);
            return List.of();
        }
    }

    private static void append(List<DisplayStatusService.Metric> result, Map<String,Object> point, long now, String deviceState) {
        String key = String.valueOf(point.get("key"));
        String quality = Objects.toString(point.get("quality"), "UNKNOWN");
        long stale = point.get("staleAfterMs") instanceof Number timeout ? timeout.longValue() : 6000;
        if (Boolean.TRUE.equals(point.get("readable")) && ("offline".equals(deviceState) || "stale".equals(deviceState)
                || point.get("receivedAt") instanceof Number stamp && (stamp.longValue() > now || now - stamp.longValue() > stale))) {
            quality = "STALE";
        }
        if (("GOOD".equals(quality) || "PARTIAL".equals(quality)) && point.get("sampleValue") instanceof Map<?,?> group
                && group.get("measurements") instanceof Map<?,?> samples) {
            for (var sample : samples.entrySet()) {
                if (sample.getValue() instanceof Map<?,?> metric) {
                    var age = metric.get("receivedAt");
                    String metricQuality = age instanceof Number time && (time.longValue() > now || now - time.longValue() > stale)
                            ? "STALE" : Objects.toString(metric.get("quality"), "UNKNOWN");
                    result.add(new DisplayStatusService.Metric(key + "/" + sample.getKey(),
                            Objects.toString(metric.get("label"), String.valueOf(sample.getKey())),
                            readableValue(metric.get("value"), metricQuality), Objects.toString(metric.get("unit"), ""), metricQuality));
                }
            }
            return;
        }
        Object value = point.get("value");
        if (point.get("constraints") instanceof Map<?,?> constraints && constraints.get("enum") instanceof Map<?,?> labels
                && value != null && labels.containsKey(String.valueOf(value))) value = labels.get(String.valueOf(value));
        result.add(new DisplayStatusService.Metric(key, Objects.toString(point.get("label"), key),
                readableValue(value, quality), Objects.toString(point.get("unit"), ""), quality));
    }

    private static String readableValue(Object value, String quality) {
        if (!"GOOD".equals(quality)) return null;
        if (value instanceof Boolean flag) return flag ? "是" : "否";
        return value instanceof Number || value instanceof String ? String.valueOf(value) : null;
    }
}
