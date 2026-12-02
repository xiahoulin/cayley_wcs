package com.cayleywcs.adapter;

import com.cayleywcs.protocol.entity.ProtocolPointEntity;
import java.util.List;
import java.util.Map;

/**
 * 协议适配器统一 SPI。到连接阶段，所有协议（OPC UA/Modbus/S7/TCP/MQTT/HTTP）都用这套接口处理连接与数据。
 */
public interface ProtocolAdapter {

    /** 协议类型字典码（opcua/modbus_tcp/s7/tcp/mqtt/http/loopback）。 */
    String protocolType();

    /** 建立连接（含协议握手）；失败抛异常，由连接治理处理超时/回收。 */
    void connect(AdapterContext ctx) throws Exception;

    void disconnect();

    boolean isConnected();

    /** 心跳/保活，存活返回 true。 */
    boolean heartbeat();

    /** Optional downstream device status, independent of this adapter's platform connection. */
    default Map<String,Object> deviceConnection(){return Map.of();}

    /** Read-only, fresh physical-idle evidence shared by every motion transport. */
    default ExecutionIdleFeedback executionIdle(){return ExecutionIdleFeedback.unsupported("适配器未声明物理空闲反馈");}

    /** Submit a stop for the current owned execution and confirm it from device feedback. */
    default ExecutionStop.Result stopExecution(ExecutionStop.Request request) {
        return ExecutionStop.Result.unsupported("应用适配器未配置设备停止指令");
    }

    /** Whether this operation can be held and continued on the device. */
    default boolean supportsPause(String operation) { return false; }

    default ExecutionPause.Result pauseExecution(ExecutionPause.Request request, ExecutionStop.Dispatch dispatch) {
        return ExecutionPause.Result.rejected("APPLICATION_PAUSE_UNSUPPORTED","protocol","应用适配器未配置设备暂停指令");
    }

    default ExecutionPause.Result resumeExecution(ExecutionPause.Request request, ExecutionStop.Dispatch dispatch) {
        return ExecutionPause.Result.rejected("APPLICATION_RESUME_UNSUPPORTED","protocol","应用适配器未配置设备恢复指令");
    }

    /** 按响应方向采集业务与内部反馈点位，统一返回 field_name -> value 的 Map。 */
    Map<String, Object> readAll(List<ProtocolPointEntity> points);

    /** Declares safe collection operations for this application's protocol definition. */
    default CollectionContract.Capability collectionCapability(AdapterContext definition){return CollectionContract.Capability.unsupported("适配器尚未声明采集能力");}

    /** Validates and compiles an explicitly configured protocol/point binding. */
    default CollectionContract.Operation planCollection(AdapterContext definition,long bindingId,String operation,String mode,long intervalMs){throw new ProtocolException(4223,"适配器不支持采集计划");}

    /** Installs subscription interests before connect and whenever the configured plan changes. */
    default void configureCollection(CollectionContract.Plan plan) { }

    /** Polls a read operation or snapshots data maintained by a subscription adapter. */
    default CollectionContract.Sample collect(CollectionContract.Operation operation){throw new ProtocolException(4223,"适配器不支持采集");}

    /** Fresh raw fault codes, including an explicit empty list when the device confirms recovery. */
    default FaultFeedback readFaults(Map<String,Object> feedback) { return FaultFeedback.unsupported(); }

    Object read(ProtocolPointEntity point);

    void write(ProtocolPointEntity point, Object value);
}
