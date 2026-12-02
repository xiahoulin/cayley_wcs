package com.cayleywcs.adapter.plc4x;

import com.cayleywcs.adapter.PointTypeRegistry;
import com.cayleywcs.common.exception.WcsException;
import com.cayleywcs.protocol.contract.PointContractValidator;
import com.cayleywcs.protocol.entity.ProtocolPointEntity;
import java.math.BigDecimal;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;

/** 西安理工汇川 H5U OPC UA 点位。命令位序由表 E47 定义。 */
public final class H5uStackerContract {
    public static final long VERSION = 2L;
    public static final String SIM_NAMESPACE = "urn:cayleywcs:stacker:h5u";
    public static final int SIM_NAMESPACE_INDEX = 3;
    public static final long HEARTBEAT_MS = 5000;
    public static final long HEARTBEAT_TIMEOUT_MS = 15000;
    public static final double PUBLISH_INTERVAL_MS = 150;
    public static final int MAX_TASK_NUMBER = 65534;
    public static final List<String> PARAMETER_ORDER = List.of(
            "cmd_TakeCoor_Row", "cmd_TakeCoor_Column", "cmd_TakeCoor_Floor",
            "cmd_PutCoor_Row", "cmd_PutCoor_Column", "cmd_PutCoor_Floor",
            "cmd_PortNum", "cmd_TaskNum", "cmd_TaskType");

    public record Point(String field, String label, String register, boolean request,
                        boolean internal, String logicalType, String nativeType, Map<String, Object> limits) {
        public String nodeId(int namespace) {
            return "ns=" + namespace + ";s=WCS_Task." + (request ? "From_WCS." : "To_WCS.") + field;
        }
    }

    public static final List<Point> POINTS = List.of(
            integer("WCS_Heart", "WCS 心跳", "D100", true, true, choices(0, 1)),
            integer("cmd_TaskType", "任务类型", "D101", true, false, choices(1, 2, 3, 4, 5, 6)),
            integer("cmd_ResetFault", "解除报警", "D102", true, true, choices(0, 1)),
            integer("cmd_TakeCoor_Row", "取货排", "D103", true, false, range(0, 2)),
            integer("cmd_TakeCoor_Column", "取货列", "D104", true, false, range(0, 7)),
            integer("cmd_TakeCoor_Floor", "取货层", "D105", true, false, range(0, 9)),
            integer("cmd_PutCoor_Row", "放货排", "D106", true, false, range(0, 2)),
            integer("cmd_PutCoor_Column", "放货列", "D107", true, false, range(0, 7)),
            integer("cmd_PutCoor_Floor", "放货层", "D108", true, false, range(0, 9)),
            integer("cmd_PortNum", "取放货口", "D109", true, false, range(0, 2)),
            new Point("cmd_TaskNum", "命令任务号", "D110", true, true, "UINT16", "INT",
                    Map.of("min", 1, "max", MAX_TASK_NUMBER, "reserved_values", List.of(0, 65535))),
            integer("cmd_ConfirmTask", "任务确认", "D111", true, true, choices(0, 1, 2)),
            integer("PLC_Heart", "PLC 心跳", "D150", false, true, choices(0, 1)),
            integer("status_Mode", "运行模式", "D151", false, false, choices(0, 1, 2, 3, 4)),
            integer("status_Task", "任务状态", "D152", false, false, choices(0, 1, 2)),
            integer("status_TaskTypeFeedback", "任务类型反馈", "D153", false, false, choices(0, 1, 2, 3, 4, 5)),
            integer("status_CurrentColumnNum", "当前列", "D154", false, false, range(1, 7)),
            integer("status_CurrentFloorNum", "当前层", "D155", false, false, range(1, 9)),
            real("status_Speed_Lift", "提升速度", "D156~D157", "mm/s"),
            real("status_Speed_Walk", "行走速度", "D158~D159", "mm/s"),
            real("status_Speed_Fork", "货叉速度", "D160~D161", "mm/s"),
            real("status_CurrentPos_Walk", "行走方向测距", "D162~D163", "mm"),
            real("status_CurrentPos_Lift", "提升方向测距", "D164~D165", "mm"),
            real("status_CurrentPos_Fork", "货叉方向测距", "D166~D167", "mm"),
            new Point("status_TaskNum", "状态任务号", "D168", false, false, "UINT16", "INT", range(0, MAX_TASK_NUMBER)),
            integer("status_Cargo", "载货状态", "D169", false, false, choices(1, 2)),
            integer("status_ErrorCode", "故障代码", "D170", false, false, range(Short.MIN_VALUE, Short.MAX_VALUE)));

    public static boolean isH5u(ProtocolPointEntity point) {
        return "stacker".equals(point.getTemplate_code()) && Long.valueOf(VERSION).equals(point.getTemplate_version());
    }

    public static boolean usesTaskWord(String protocol, ProtocolPointEntity point) {
        return "opcua".equals(protocol) && isH5u(point)
                && ("cmd_TaskNum".equals(point.getField_name()) || "status_TaskNum".equals(point.getField_name()));
    }

    public static void validate(String protocol, List<ProtocolPointEntity> points) {
        boolean http = "http".equals(protocol);
        if (!http && !"opcua".equals(protocol)) throw new WcsException(4223, "汇川 H5U 下位协议必须使用 OPC UA");
        var required = new LinkedHashMap<String, Point>();
        for (var field : POINTS) if (!http || !field.internal()) required.put(field.field(), field);
        Set<NodeId> nodeIds = new HashSet<>();
        for (var actual : points) {
            var expected = required.remove(actual.getField_name());
            if (expected == null || !isH5u(actual) || !Boolean.TRUE.equals(actual.getRequired())
                    || !Boolean.FALSE.equals(actual.getNullable())
                    || !(expected.request() ? "request" : "response").equals(actual.getDirection())
                    || !(expected.internal() ? "internal" : "business").equals(actual.getPoint_scope())
                    || !expected.logicalType().equals(PointTypeRegistry.canonical("http", actual.getLogical_type()))
                    || !PointTypeRegistry.canonical(protocol, http ? expected.logicalType() : expected.nativeType())
                            .equals(PointTypeRegistry.canonical(protocol, actual.getData_type()))
                    || !PointContractValidator.equivalent(expected.limits(), PointContractValidator.constraints(actual))) {
                throw new WcsException(4223, "汇川 H5U 点位定义不符：" + actual.getField_name());
            }
            if (!http && !nodeIds.add(nodeId(actual))) {
                throw new WcsException(4223, "汇川 H5U 点位 NodeId 重复：" + actual.getField_name());
            }
        }
        if (!required.isEmpty()) throw new WcsException(4223, "汇川 H5U 点位缺失：" + required.keySet());
    }

    static NodeId nodeId(ProtocolPointEntity point) {
        String address = point.getAddress();
        if (address == null || !address.matches("ns=[0-9]+;[si]=.+")) {
            throw new WcsException(4224, "请填写 Browse 取得的汇川 NodeId：" + point.getField_name());
        }
        try {
            return NodeId.parse(address);
        } catch (IllegalArgumentException ex) {
            throw new WcsException(4224, "汇川 NodeId 无效：" + point.getField_name());
        }
    }

    public static ProtocolPointEntity apply(Point field, ProtocolPointEntity point, int namespace) {
        point.setField_name(field.field());
        point.setSymbol_name(field.label());
        point.setAddress(field.nodeId(namespace));
        point.setData_type(field.nativeType());
        point.setLogical_type(field.logicalType());
        point.setTemplate_code("stacker");
        point.setTemplate_version(VERSION);
        point.setDirection(field.request() ? "request" : "response");
        point.setPoint_scope(field.internal() ? "internal" : "business");
        point.setOperation(field.request() ? "dispatch" : "result");
        point.setRequired(true);
        point.setNullable(false);
        point.setScale(BigDecimal.ONE);
        point.setConstraints(field.limits());
        point.setDescription("汇川 H5U " + field.register() + " · " + field.label());
        point.setDefault_value(null);
        point.setActive_identity(PointContractValidator.identity(point));
        return point;
    }

    private static Point integer(String field, String label, String register, boolean request,
                                 boolean internal, Map<String, Object> limits) {
        return new Point(field, label, register, request, internal, "INT16", "INT", limits);
    }

    private static Point real(String field, String label, String register, String unit) {
        return new Point(field, label, register, false, false, "FLOAT32", "REAL", Map.of("unit", unit));
    }

    private static Map<String, Object> range(int min, int max) {
        return Map.of("min", min, "max", max);
    }

    private static Map<String, Object> choices(Integer... values) {
        return Map.of("min", values[0], "max", values[values.length - 1], "enum", List.of(values));
    }

    private H5uStackerContract() {}
}
