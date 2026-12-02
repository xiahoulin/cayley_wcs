package com.cayleywcs.device.endpoint;

import com.cayleywcs.common.api.ApiResponse;
import com.cayleywcs.common.api.IdRequest;
import com.cayleywcs.device.endpoint.entity.DeviceEndpointEntity;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 设备端点维护：应用编辑页的连接地址区块使用这里的接口。 */
@RestController
@RequestMapping(consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
@Tag(name = "DeviceEndpoint")
public class DeviceEndpointController {
    private final DeviceEndpointService service;

    public DeviceEndpointController(DeviceEndpointService service) { this.service = service; }

    @PostMapping("/endpoint/list")
    @Operation(summary = "当前租户的设备端点列表")
    public ApiResponse<List<DeviceEndpointEntity>> list() {
        return ApiResponse.success(service.list());
    }

    @PostMapping("/endpoint/save")
    @Operation(summary = "新增或修改端点（ref/host/port/timeoutMs）")
    public ApiResponse<DeviceEndpointEntity> save(@RequestBody DeviceEndpointService.Save request) {
        return ApiResponse.success(service.save(request));
    }

    @PostMapping("/endpoint/delete")
    @Operation(summary = "软删除端点；仍被采集网关引用时拒绝")
    public ApiResponse<Boolean> delete(@RequestBody IdRequest request) {
        return ApiResponse.success(service.delete(request.id()));
    }

    @PostMapping("/endpoint/test")
    @Operation(summary = "TCP 连通性探测，不向设备发送报文")
    public ApiResponse<DeviceEndpointService.ProbeResult> test(@RequestBody DeviceEndpointService.Probe request) {
        return ApiResponse.success(service.test(request));
    }
}
