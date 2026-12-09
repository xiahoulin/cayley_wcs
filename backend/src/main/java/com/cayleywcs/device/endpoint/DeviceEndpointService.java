package com.cayleywcs.device.endpoint;

import com.cayleywcs.device.endpoint.entity.DeviceEndpointEntity;
import java.util.List;

/**
 * 设备端点维护：把网络位置从部署配置挪到界面/数据库。
 * 只维护 host/port；租户取当前用户，启停由应用与采集控制。
 */
public interface DeviceEndpointService {
    record Save(Long id, String ref, String host, Integer port, Integer timeoutMs) { }
    record Probe(String host, Integer port, Integer timeoutMs, Long protocolId) { }
    record ProbeResult(boolean reachable, long latencyMs, String message) { }
    record GatewayEndpoint(String host, Integer port, Long version) { }

    List<DeviceEndpointEntity> list();

    DeviceEndpointEntity save(Save request);

    GatewayEndpoint gatewayEndpoint(Long appId);

    boolean updateGatewayEndpoint(Long appId, GatewayEndpoint request);

    boolean delete(Long id);

    /** 只做 TCP 连通性探测，不向设备发送任何报文。 */
    ProbeResult test(Probe request);
}
