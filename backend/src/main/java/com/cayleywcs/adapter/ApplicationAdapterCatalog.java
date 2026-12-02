package com.cayleywcs.adapter;

import com.cayleywcs.adapter.plc4x.H5uStackerConnectionSettings;
import com.cayleywcs.adapter.plc4x.H5uStackerContract;
import com.cayleywcs.application.entity.ApplicationEntity;
import com.cayleywcs.common.exception.WcsException;
import com.cayleywcs.protocol.entity.ProtocolPointEntity;
import com.cayleywcs.telemetry.profile.SensorPointCatalog;
import java.util.List;
import java.util.Set;

public final class ApplicationAdapterCatalog {
    public static final String H5U_STACKER = "h5u_stacker";
    public record Option(String code, String name, String protocolType, Set<String> deviceTypes) { }
    public static final List<Option> OPTIONS = List.of(
            new Option("standard", "通用协议适配器", "", Set.of()),
            new Option(H5U_STACKER, "汇川 H5U 堆垛机适配器", "opcua", Set.of("stacker", "palletizer")),
            new Option("seer_agv", "仙工 AGV 适配器", "tcp", Set.of("agv")),
            new Option("robot_manager", "礁盘 RM 机器人适配器", "tcp", Set.of("agv")),
            new Option("dr164_sensor", "DR164 共享采集适配器", "tcp", SensorPointCatalog.deviceTypes()));
    private ApplicationAdapterCatalog() { }
    public static String type(ApplicationEntity app) {
        return app.getAdapter_type() == null || app.getAdapter_type().isBlank() ? "standard" : app.getAdapter_type();
    }
    public static boolean usesH5u(ApplicationEntity app) { return H5U_STACKER.equals(type(app)); }

    public static void validate(ApplicationEntity app, String protocol) {
        String type = type(app);
        if("seer_agv".equals(type)) com.cayleywcs.adapter.seer.SeerConnectionSettings.validate(app.getConn_params());
        if("robot_manager".equals(type)) com.cayleywcs.adapter.rm.RobotManagerAdapter.validate(app.getConn_params());
        Option option = OPTIONS.stream().filter(o -> o.code().equals(type)).findFirst()
                .orElseThrow(() -> new WcsException(4223, "未注册的应用适配器: " + type));
        if (!"standard".equals(type) && (!option.protocolType().equals(protocol)
                || app.getDevice_type()==null || !option.deviceTypes().contains(app.getDevice_type()) || !"downstream".equals(app.getDirection())))
            throw new WcsException(4223, "应用适配器与协议或设备类型不匹配");
        if (H5U_STACKER.equals(type)) H5uStackerConnectionSettings.read(app.getConn_params());
        if (app.getDevice_type()!=null && SensorPointCatalog.isSensor(app.getDevice_type()) && !"dr164_sensor".equals(type))
            throw new WcsException(4223, "传感器应用必须选择 DR164 共享采集适配器");
    }

    public static void validateContract(ApplicationEntity app, String protocol, List<ProtocolPointEntity> points) {
        validate(app, protocol);
        boolean h5u = "opcua".equals(protocol) && points.stream().anyMatch(H5uStackerContract::isH5u);
        if (usesH5u(app) && !h5u) throw new WcsException(4223, "汇川 H5U 适配器需要已发布的汇川堆垛机 OPC UA 点位");
        if (h5u && !usesH5u(app)) throw new WcsException(4223, "汇川点位请在应用中选择汇川 H5U 堆垛机适配器");
    }
}
