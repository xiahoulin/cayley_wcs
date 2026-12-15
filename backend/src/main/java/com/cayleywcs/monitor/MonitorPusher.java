package com.cayleywcs.monitor;

import com.cayleywcs.alarm.AlarmService;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.cayleywcs.application.entity.ApplicationEntity;
import com.cayleywcs.application.mapper.ApplicationMapper;
import com.cayleywcs.connection.ConnectionSnapshot;
import java.util.stream.Collectors;
import com.cayleywcs.connection.ConnectionManager;
import com.cayleywcs.config.WcsMetrics;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/**
 * 周期向 WebSocket 客户端推送：全部连接快照 + 连接槽 + 活动报警。供前端实时看板/报警中心。
 */
@Component
public class MonitorPusher {
    private static final Logger log = LoggerFactory.getLogger(MonitorPusher.class);

    private final ApplicationMapper applications;
    private final ConnectionManager connectionManager;
    private final AlarmService alarmService;
    private final MonitorWebSocketHandler handler;
    private final ObjectMapper objectMapper;
    private final AtomicLong seq = new AtomicLong(0);
    @Autowired private WcsMetrics metrics;

    public MonitorPusher(ConnectionManager connectionManager, AlarmService alarmService,
                         MonitorWebSocketHandler handler, ObjectMapper objectMapper, ApplicationMapper applications) {
        this.applications = applications;
        this.connectionManager = connectionManager;
        this.alarmService = alarmService;
        this.handler = handler;
        this.objectMapper = objectMapper;
    }

    @Scheduled(fixedDelayString = "${cayleywcs.monitor.push-interval-ms:1000}", scheduler = "monitorScheduler")
    public void push() {
        WcsMetrics.tick(metrics, "monitor-push", this::pushOnce);
    }

    private void pushOnce() {
        if (handler.sessionCount() == 0) {
            return;
        }
        try {
            var snapshots = connectionManager.snapshots();
            var alarms = alarmService.listActive(null);
            var appIds = snapshots.stream().map(ConnectionSnapshot::appId).toList();
            Map<Long, Long> owners = appIds.isEmpty() ? Map.of() : applications.selectList(
                    new QueryWrapper<ApplicationEntity>().select("id", "tenant_id")
                            .eq("is_valid", true).in("id", appIds)).stream()
                    .collect(Collectors.toMap(ApplicationEntity::getId, ApplicationEntity::getTenant_id));
            long sequence = seq.incrementAndGet();
            for (Long tenant : handler.tenants()) {
                var visible = snapshots.stream().filter(s -> tenant.equals(owners.get(s.appId()))).toList();
                Map<String, Object> payload = Map.of(
                        "type", "monitor", "seq", sequence, "ts", System.currentTimeMillis(),
                        "connections", visible,
                        "slots", new ConnectionManager.SlotUsage(connectionManager.slotUsage().max(), visible.size()),
                        "alarms", alarms.stream().filter(a -> tenant.equals(a.getTenant_id())).toList());
                handler.broadcast(tenant, objectMapper.writeValueAsString(payload));
            }
        } catch (Exception ex) {
            long failures = metrics == null ? 1 : metrics.monitorFailure();
            if (WcsMetrics.shouldLogFailure(failures)) {
                log.warn("monitor push failed (count={}): {}", failures, ex.getMessage());
            }
        }
    }
}
