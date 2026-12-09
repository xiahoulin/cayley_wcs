package com.cayleywcs.faultcode;

import com.cayleywcs.adapter.FaultFeedback;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/** Default definitions for the shared sensor application. Wire exceptions retain their unsigned byte value. */
public final class Dr164FaultCatalog {
    public static final int TCP_UNAVAILABLE = 16401, BUS_SILENT = 16402, INVALID_FRAME = 16403;
    private static final int VIBRATION_TIMEOUT = 16411, NOISE_TIMEOUT = 16412, INFRARED_TIMEOUT = 16413;
    private static final String MODBUS = "Modbus Application Protocol V1.1b3 §7，FC03 异常应答";
    private static final String WCS = "WCS 共享网关采集诊断";
    private record Definition(int code, String level, String name, String message, String suggestion) {}
    private static final List<Definition> DEFINITIONS = List.of(
            new Definition(1,"error","Modbus 不支持功能","从站返回 0x01，拒绝当前读取功能。","核对从站型号及 FC03 支持情况。"),
            new Definition(2,"error","Modbus 寄存器地址无效","从站返回 0x02，请求的寄存器范围不可读。","核对诊断中的从站、起始寄存器和长度。"),
            new Definition(3,"error","Modbus 请求参数无效","从站返回 0x03，请求参数不被接受。","核对该型号允许的读取数量及功能码。"),
            new Definition(4,"error","Modbus 从站执行失败","从站返回 0x04，执行读取时遇到内部错误。","查看对应传感器的供电和设备诊断。"),
            new Definition(6,"warn","Modbus 从站忙","从站返回 0x06，暂时不能处理请求。","等待后续轮询，检查是否有其他主站占用总线。"),
            new Definition(10,"error","Modbus 网关路径不可用","网关返回 0x0A，无法建立通往串口侧的路径。","核对 Socket A 转换配置及串口资源。"),
            new Definition(11,"warn","Modbus 网关报告目标无应答","网关返回 0x0B，目标从站未应答。","按诊断中的从站地址检查供电、串口参数和接线。"),
            new Definition(TCP_UNAVAILABLE,"error","网关 TCP 连接不可用","WCS 建连失败或原连接已中断。","核对应用端点、网络路由和网关 Socket A 服务。"),
            new Definition(BUS_SILENT,"warn","总线连续无应答","TCP 已建立，连续三轮未收到匹配的 Modbus 应答。","检查串口转换模式、波特率和 RS485 总线。"),
            new Definition(INVALID_FRAME,"error","Modbus 应答帧无效","收到与请求不匹配或格式错误的应答。","核对报文事务号、站号、功能码和长度，并检查网关工作模式。"),
            timeout(VIBRATION_TIMEOUT,"振动",1), timeout(NOISE_TIMEOUT,"噪声",2), timeout(INFRARED_TIMEOUT,"红外",3));

    private static Definition timeout(int code,String name,int unit) {
        return new Definition(code,"warn",name+"采集持续缺测","网关有应答，该传感器的读块连续多轮超时。",
                "检查从站 "+unit+" 的供电、地址和 RS485 通信。");
    }

    public static int unitTimeout(int unit) {
        return switch (unit) {
            case 1 -> VIBRATION_TIMEOUT; case 2 -> NOISE_TIMEOUT; case 3 -> INFRARED_TIMEOUT;
            default -> throw new IllegalArgumentException("Unknown shared gateway unit " + unit);
        };
    }

    public static FaultFeedback feedback(Map<String,Object> cycle) {
        if (!(cycle.get("diagnostics") instanceof Map<?,?> diagnostics)
                || !(diagnostics.get("faultCodes") instanceof Collection<?> codes)
                || !(cycle.get("finishedAt") instanceof Number finished)) return FaultFeedback.unknown(WCS);
        var signals = codes.stream().map(value -> {
            long code = ((Number)value).longValue();
            String level = DEFINITIONS.stream().filter(d -> d.code()==code).map(Definition::level).findFirst().orElse("error");
            return new FaultFeedback.Signal(code,level);
        }).toList();
        return new FaultFeedback(true,"GOOD",signals,finished.longValue(),WCS);
    }

    /** Called inside the provisioning or migration transaction. Preserve operator edits and tombstones. */
    public static void seed(Connection db,long app,long tenant) throws SQLException {
        try (var insert = db.prepareStatement("""
                insert into wcs_fault_code(app_id,tenant_id,code,level,name,message,suggestion,source_ref,creator)
                select ?,?,?,?,?,?,?,?,'dr164-catalog' where not exists
                (select 1 from wcs_fault_code where app_id=? and tenant_id=? and code=?)
                """)) {
            for (var d : DEFINITIONS) {
                insert.setLong(1,app); insert.setLong(2,tenant); insert.setInt(3,d.code());
                insert.setString(4,d.level()); insert.setString(5,d.name()); insert.setString(6,d.message());
                insert.setString(7,d.suggestion()); insert.setString(8,d.code()<256?MODBUS:WCS);
                insert.setLong(9,app); insert.setLong(10,tenant); insert.setInt(11,d.code());
                insert.addBatch();
            }
            insert.executeBatch();
        }
    }
    private Dr164FaultCatalog() {}
}
