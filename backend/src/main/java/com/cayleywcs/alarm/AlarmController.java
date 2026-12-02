package com.cayleywcs.alarm;

import com.cayleywcs.alarm.entity.AlarmEntity;
import com.cayleywcs.common.api.ApiResponse;
import com.cayleywcs.common.api.IdRequest;
import com.cayleywcs.common.api.PageData;
import com.cayleywcs.common.api.PageSearch;
import com.cayleywcs.connection.ConnectionManager;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping(consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
@Tag(name = "Alarm")
public class AlarmController {
    private final AlarmService alarmService;
    private final ConnectionManager connectionManager;

    public AlarmController(AlarmService alarmService, ConnectionManager connectionManager) {
        this.alarmService = alarmService;
        this.connectionManager = connectionManager;
    }

    @PostMapping("/alarm/list")
    @Operation(summary = "报警分页列表")
    public ApiResponse<PageData<AlarmEntity>> list(@RequestBody PageSearch pageSearch) {
        return ApiResponse.success(alarmService.page(pageSearch));
    }

    @PostMapping("/alarm/active")
    @Operation(summary = "活动报警(raised/ack)")
    public ApiResponse<List<AlarmEntity>> active(@RequestBody ActiveQuery query) {
        return ApiResponse.success(alarmService.listActive(query.appId()));
    }

    @PostMapping("/alarm/ack")
    public ApiResponse<AlarmEntity> ack(@RequestBody AckRequest request) {
        return ApiResponse.success(alarmService.ack(request.id(), request.ackBy()));
    }

    @PostMapping("/alarm/clear")
    public ApiResponse<Boolean> clear(@RequestBody ClearRequest request) {
        return ApiResponse.success(alarmService.clear(request.id()));
    }

    @PostMapping("/alarm/reset-fault")
    @Operation(summary = "向 PLC 发出复位脉冲。汇川 H5U 报警由 PLC 的有效故障反馈更新")
    public ApiResponse<Boolean> resetFault(@RequestBody IdRequest request) {
        connectionManager.resetFault(request.id(), () -> alarmService.clearActiveFaults(request.id()));
        return ApiResponse.success(true);
    }

    public record ActiveQuery(Long appId) {
    }

    public record AckRequest(Long id, String ackBy) {
    }

    public record ClearRequest(Long id) {
    }
}
