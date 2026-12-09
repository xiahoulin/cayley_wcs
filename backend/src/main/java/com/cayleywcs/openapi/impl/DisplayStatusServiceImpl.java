package com.cayleywcs.openapi.impl;

import com.cayleywcs.application.entity.ApplicationEntity;
import com.cayleywcs.connection.ConnectionManager;
import com.cayleywcs.openapi.DisplayStatusService;
import com.cayleywcs.telemetry.polling.SensorPollingService;
import com.cayleywcs.telemetry.profile.SensorPointCatalog;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class DisplayStatusServiceImpl implements DisplayStatusService {
    private final NamedParameterJdbcTemplate jdbc;
    private final ConnectionManager connections;
    private final SensorPollingService sensors;

    public DisplayStatusServiceImpl(NamedParameterJdbcTemplate jdbc, ConnectionManager connections, SensorPollingService sensors) {
        this.jdbc = jdbc;
        this.connections = connections;
        this.sensors = sensors;
    }

    // Shared gateways accept the same vehicle / gateway / legacy sensor grants as the sensor stream.
    private static final String TARGETS = """
            select v.scope_id, a.id, a.app_name, a.device_type, a.adapter_type, a.enabled,
                   a.desired_state, a.configuration_epoch, a.heartbeat_interval_ms, g.id as gateway_id,
                   g.config_version
            from (
                select r.id as scope_id,r.id as app_id from wcs_application r
                where r.tenant_id=:tenant and r.id in (:ids) and r.is_valid=true
                union
                select r.id,g.application_id from wcs_application r
                join wcs_sensor_gateway g on g.tenant_id=r.tenant_id and g.is_valid=true
                where r.tenant_id=:tenant and r.id in (:ids) and r.is_valid=true
                  and (g.agv_app_id=r.id or exists (select 1 from wcs_sensor_application old_link
                       where old_link.app_id=r.id and old_link.gateway_id=g.id and old_link.tenant_id=g.tenant_id))
            ) v
            join wcs_application a on a.id=v.app_id and a.tenant_id=:tenant
            left join wcs_sensor_application link on link.app_id=a.id and link.tenant_id=a.tenant_id
            left join wcs_sensor_gateway g on (g.id=link.gateway_id or g.application_id=a.id)
                and g.tenant_id=a.tenant_id and g.is_valid=true
            where a.is_valid=true and a.merged_into_app_id is null and a.direction='downstream'
              and a.device_type in ('agv','stacker','sensor_gateway','vibration_sensor','noise_sensor','infrared_sensor')
            order by a.id,v.scope_id
            """;

    @Override
    public List<Device> devices(long tenant, Set<Long> authorizedTargets) {
        if (authorizedTargets.isEmpty()) return List.of();
        var targets = jdbc.query(TARGETS, Map.of("tenant", tenant, "ids", authorizedTargets), (rs, index) ->
                new Target(rs.getLong("scope_id"), rs.getLong("id"), rs.getString("app_name"),
                        rs.getString("device_type"), rs.getString("adapter_type"), rs.getBoolean("enabled"),
                        rs.getString("desired_state"), rs.getLong("configuration_epoch"), rs.getLong("heartbeat_interval_ms"),
                        rs.getObject("gateway_id", Long.class), rs.getObject("config_version", Long.class)));
        var rows = new LinkedHashMap<Long, Device>();
        long now = System.currentTimeMillis();
        for (var target : targets) rows.computeIfAbsent(target.id(), id -> status(target, now));
        return List.copyOf(rows.values());
    }

    private record Target(long scope, long id, String name, String type, String adapter, boolean enabled,
                          String desired, long epoch, long heartbeatMs, Long gatewayId, Long gatewayVersion) {
        Device row(String state, Long at, String detail) {
            return new Device(scope, id, name, SensorPointCatalog.isSensor(type) ? "sensor" : type, state, at, detail);
        }
    }

    private Device status(Target target, long now) {
        if (!target.enabled() || !"open".equals(target.desired())) return target.row("offline", null, "应用已停止");
        if (SensorPointCatalog.isSensor(target.type())) return sensor(target, now);
        var snapshot = connections.cachedSnapshot(target.id());
        if (snapshot == null) return target.row("offline", null, "设备连接未建立");
        Long at = timestamp(snapshot.lastHeartbeatAt());
        if (!"RUNNING".equals(snapshot.state())) {
            return switch (snapshot.state()) {
                case "FAILED", "CLOSED", "DISCONNECTED" -> target.row("offline", at, "设备连接中断");
                default -> target.row("unknown", at, "正在建立连接");
            };
        }
        var config = new ApplicationEntity();
        config.setId(target.id());
        config.setConfiguration_epoch(target.epoch());
        long timeout = Math.max(6000, 3 * target.heartbeatMs());
        if (!connections.matchesConfiguration(config) || expired(at, timeout, now)) {
            return target.row("stale", at, "等待最新设备心跳");
        }
        if ("robot_manager".equals(target.adapter())) {
            var robot = connections.cachedDeviceConnection(target.id());
            at = timestamp(robot.get("observedAt"));
            String communication = String.valueOf(robot.get("state"));
            if ("DISCONNECTED".equals(communication) || "OFFLINE".equals(communication)) {
                return target.row("offline", at, "机器人通信中断");
            }
            if (!"CONNECTED".equals(communication)) return target.row("unknown", at, "机器人通信状态未知");
            if (expired(at, timeout, now)) return target.row("stale", at, "机器人反馈已过期");
        }
        var faults = snapshot.faults();
        if (faults != null && faults.valid() && !expired(faults.receivedAt(), timeout, now)) {
            Long warningCode = null;
            for (var signal : faults.signals()) {
                if ("warn".equals(signal.severity())) {
                    if (warningCode == null) warningCode = signal.code();
                } else if (!"info".equals(signal.severity())) {
                    return target.row("fault", faults.receivedAt(), "设备故障码 " + signal.code());
                }
            }
            if (warningCode != null) {
                return target.row("warning", faults.receivedAt(), "设备警告码 " + warningCode);
            }
        }
        var feedback = snapshot.latest();
        if (feedback != null && "agv".equals(target.type())
                && feedback.get("loc_current_station") instanceof String station && !station.isBlank()) {
            return target.row("online", at, "当前站点 " + station);
        }
        if (feedback != null && "stacker".equals(target.type())
                && feedback.get("status_CurrentColumnNum") instanceof Number column
                && feedback.get("status_CurrentFloorNum") instanceof Number floor) {
            return target.row("online", at, "当前位置 " + column + " 列 · " + floor + " 层");
        }
        return target.row("online", at, "设备通信正常");
    }

    private Device sensor(Target target, long now) {
        if (target.gatewayVersion() == null) return target.row("unknown", null, "未配置采集网关");
        var live = sensors.live(target.gatewayId());
        String state = String.valueOf(live.get("connectionState"));
        if ("STOPPED".equals(state)) return target.row("offline", null, "采集已停止");
        if (!(live.get("configVersion") instanceof Number version) || version.longValue() != target.gatewayVersion()) {
            return target.row("unknown", null, "等待首轮采集");
        }
        Long at = timestamp(live.get("finishedAt"));
        if (expired(at, sensors.staleAfterMs(target.gatewayId()), now)) return target.row("stale", at, "采集轮次已过期");
        Integer unit = SensorPointCatalog.UNITS.get(target.type());
        if (unit != null) {
            var health = live.get("sensorHealth");
            state = health instanceof Map<?,?> channels && channels.get(unit.toString()) instanceof Map<?,?> channel
                    ? String.valueOf(channel.get("state")) : "UNKNOWN";
        }
        return switch (state) {
            case "ONLINE" -> {
                String detail=unit==null?"采集网关已应答":"采集通信正常";
                if(unit==null && live.get("diagnostics") instanceof Map<?,?> diagnostic) {
                    if("PARTIAL".equals(diagnostic.get("acquisitionState")))detail="网关已应答，部分读块缺测";
                    if("NO_DATA".equals(diagnostic.get("acquisitionState")))detail="网关已应答，本轮没有完整读数";
                }
                yield target.row("online",at,detail);
            }
            case "OFFLINE", "STOPPED" -> target.row("offline", at, "采集通信中断");
            case "AWAITING_REPLY" -> target.row("unknown", at, "TCP 已建立，等待总线应答");
            case "NO_RESPONSE" -> target.row("warning", at, "总线连续无应答");
            case "PROTOCOL_ERROR" -> target.row("warning", at, "Modbus 应答帧异常");
            case "DEGRADED" -> target.row("unknown", at, "采集通信异常");
            default -> target.row("unknown", at, "等待传感器反馈");
        };
    }

    private static Long timestamp(Object value) {
        return value instanceof Number number && number.longValue() > 0 ? number.longValue() : null;
    }

    private static boolean expired(Long at, long timeout, long now) {
        return at == null || at > now || now - at > timeout;
    }
}
