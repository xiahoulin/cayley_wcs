package com.cayleywcs.alarm;

import com.cayleywcs.connection.event.ConnectionStateChangedEvent;
import com.cayleywcs.connection.event.FaultClearedEvent;
import com.cayleywcs.connection.event.FaultDetectedEvent;
import com.cayleywcs.faultcode.FaultCodeResolver;
import com.cayleywcs.faultcode.FaultInfo;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * 报警联动（需求 6 运行时）：设备故障码 → 查故障表 → 产生报警（未维护走统一兜底）；连接断开/失败 → 通讯报警；恢复 → 清除。
 */
@Component
public class AlarmEventListener {
    private final AlarmService alarmService;
    private final FaultCodeResolver faultCodeResolver;

    public AlarmEventListener(AlarmService alarmService, FaultCodeResolver faultCodeResolver) {
        this.alarmService = alarmService;
        this.faultCodeResolver = faultCodeResolver;
    }

    @EventListener
    public void onFault(FaultDetectedEvent event) {
        if (event.code() == 0) {
            alarmService.clearActiveFaults(event.appId());
            return;
        }
        FaultInfo info = faultCodeResolver.resolveApplication(event.appId(), event.code());
        if(!info.known())return;
        alarmService.raise(event.appId(), event.code(), info.level(),
                info.name() + "：" + info.message(), info.suggestion());
    }

    @EventListener public void onDeviceFaultFeedback(com.cayleywcs.connection.event.DeviceFaultFeedbackEvent event) {
        if(!event.feedback().valid())return;
        var alarms = event.feedback().signals().stream().map(com.cayleywcs.adapter.FaultFeedback.Signal::code)
                .filter(code -> code > 0).distinct()
                .map(code -> faultCodeResolver.resolveApplication(event.appId(), code))
                .filter(info -> info.known() || event.alarmOnUnknownCode())
                .map(info -> info.known() ? info : new FaultInfo(info.code(), "error", info.name(),
                        info.message(), info.suggestion(), false))
                .toList();
        alarmService.synchronizeDeviceFaults(event.appId(), alarms);
    }

    /** 单码恢复：精确解除该故障码的报警（多故障逐个恢复时不残留幽灵报警）。 */
    @EventListener
    public void onFaultCleared(FaultClearedEvent event) {
        alarmService.clearFault(event.appId(), event.code());
    }

    @EventListener
    public void onConnectionState(ConnectionStateChangedEvent event) {
        switch (event.to()) {
            case DISCONNECTED, FAILED ->
                    alarmService.raise(event.appId(), -1L, "error", "连接断开：" + event.detail(), "检查网络与设备");
            case RUNNING -> alarmService.clearCommAlarms(event.appId());
            default -> {
            }
        }
    }
}
