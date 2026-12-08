package com.cayleywcs.adapter.plc4x;

import com.cayleywcs.adapter.ProtocolException;
import com.cayleywcs.adapter.opcua.OpcUaConnectionSettings;
import java.util.Map;
import java.util.Objects;

public record H5uStackerConnectionSettings(OpcUaConnectionSettings opcUa, int taskNumberLimit) {
    public static H5uStackerConnectionSettings read(Map<String, Object> parameters) {
        return read(parameters,com.cayleywcs.adapter.ProtocolTimeout.DEFAULT_MS);
    }
    public static H5uStackerConnectionSettings read(Map<String,Object> parameters,int timeoutMs) {
        var endpoint = OpcUaConnectionSettings.endpoint(parameters);
        boolean simulator = ("127.0.0.1".equals(endpoint.getHost()) || "localhost".equals(endpoint.getHost()))
                && "/cayleywcs/stacker".equals(endpoint.getPath());
        String defaultEncoding = simulator ? "uint16_bits" : "signed_int16";
        String encoding = parameters == null ? defaultEncoding
                : Objects.toString(parameters.get("taskNumberEncoding"), defaultEncoding).trim();
        int limit = switch (encoding) {
            case "uint16_bits" -> H5uStackerContract.MAX_TASK_NUMBER;
            case "signed_int16" -> Short.MAX_VALUE;
            default -> throw new ProtocolException(4223, "请选择有效的汇川任务号编码");
        };
        return new H5uStackerConnectionSettings(
                OpcUaConnectionSettings.read(parameters, endpoint, simulator ? "None" : "Basic256Sha256",timeoutMs), limit);
    }
}
