package com.cayleywcs.protocol.impl;

import com.cayleywcs.adapter.PointTypeRegistry;
import com.cayleywcs.adapter.plc4x.H5uStackerContract;
import com.cayleywcs.common.exception.WcsException;
import com.cayleywcs.protocol.contract.PointContractValidator;
import com.cayleywcs.protocol.contract.ProtocolContractService;
import com.cayleywcs.protocol.contract.impl.ProtocolContractServiceImpl;
import com.cayleywcs.protocol.entity.ProtocolPointEntity;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.stream.Collectors;

final class H5uHttpAlignment {
    record Candidate(List<ProtocolPointEntity> changed, List<ProtocolContractService.Difference> differences) { }

    private H5uHttpAlignment() { }

    static Candidate align(List<ProtocolPointEntity> existing, ProtocolContractService.Snapshot h5u,
                           ObjectMapper json) {
        if (!"opcua".equals(h5u.protocolType()) || !h5u.points().stream().allMatch(H5uStackerContract::isH5u)) {
            throw new WcsException(4223, "设备选定的协议不是 H5U OPC UA");
        }
        var target = h5u.points().stream().filter(H5uHttpAlignment::isStackerBusiness)
                .collect(Collectors.toMap(ProtocolPointEntity::getField_name, Function.identity()));
        var original = existing.stream().filter(H5uHttpAlignment::isStackerBusiness).toList();
        var fields = original.stream().map(ProtocolPointEntity::getField_name).collect(Collectors.toSet());
        if (fields.size() != original.size() || !fields.equals(target.keySet())) {
            throw new WcsException(4223, "HTTP 堆垛机业务点位集合不完整或存在重复");
        }
        var all = new ArrayList<ProtocolPointEntity>();
        var changed = new ArrayList<ProtocolPointEntity>();
        for (var point : existing) {
            if (!isStackerBusiness(point)) {
                all.add(point);
                continue;
            }
            var source = target.get(point.getField_name());
            var aligned = json.convertValue(point, ProtocolPointEntity.class);
            aligned.setTemplate_version(source.getTemplate_version());
            aligned.setOperation(source.getOperation());
            aligned.setDirection(source.getDirection());
            aligned.setLogical_type(source.getLogical_type());
            aligned.setData_type(PointTypeRegistry.canonical("http", source.getLogical_type()));
            aligned.setConstraints(source.getConstraints());
            aligned.setValue_range(source.getValue_range());
            aligned.setScale(source.getScale());
            aligned.setRequired(source.getRequired());
            aligned.setNullable(source.getNullable());
            aligned.setDefault_value(source.getDefault_value());
            aligned.setActive_identity(PointContractValidator.identity(aligned));
            all.add(aligned);
            if (!json.valueToTree(point).equals(json.valueToTree(aligned))) changed.add(aligned);
        }
        ProtocolServiceImpl.validatePublication("http", all);
        var differences = ProtocolContractServiceImpl.compare(http(original), h5u);
        if (!ProtocolContractServiceImpl.compare(http(all.stream().filter(H5uHttpAlignment::isStackerBusiness).toList()), h5u).isEmpty()) {
            throw new WcsException(4223, "HTTP 候选协议与 H5U 业务点位没有完全匹配");
        }
        return new Candidate(List.copyOf(changed), differences);
    }

    private static boolean isStackerBusiness(ProtocolPointEntity point) {
        return "stacker".equals(point.getTemplate_code()) && "business".equals(point.getPoint_scope());
    }

    private static ProtocolContractService.Snapshot http(List<ProtocolPointEntity> points) {
        return new ProtocolContractService.Snapshot(null, null, 0, "http", "stacker", points, null);
    }
}
