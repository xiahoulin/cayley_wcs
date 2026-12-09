package com.cayleywcs.agv;

import com.cayleywcs.adapter.readonly.DeviceEndpoints;
import com.cayleywcs.telemetry.gateway.ModbusReadSession;
import com.cayleywcs.telemetry.profile.SensorProfile;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * 现场联调：直接读 DR164 并打印按 wiring sheet 换算后的 12 项 + 环境温度。
 * 默认不跑；设置 WCS_SENSOR_LIVE_HOST / WCS_SENSOR_LIVE_PORT 后启用（只读，不写寄存器）。
 */
class SensorLiveReadTest {
    @Test
    @EnabledIfEnvironmentVariable(named = "WCS_SENSOR_LIVE_HOST", matches = ".+")
    void liveGatewayMatchesTheFieldSheet() throws Exception {
        String host = System.getenv("WCS_SENSOR_LIVE_HOST");
        int port = Integer.parseInt(System.getenv().getOrDefault("WCS_SENSOR_LIVE_PORT", "8899"));
        var endpoint = new DeviceEndpoints.Endpoint(host, port, 3000, false);
        int infraredOffset = 1;
        Map<String, SensorProfile.Measurement> measurements = new LinkedHashMap<>();
        Map<String, Object> diagnostics = new LinkedHashMap<>();
        try (var bus = new ModbusReadSession(endpoint)) {
            for (var block : SensorProfile.sharedPlan(infraredOffset)) {
                int[] raw = null;
                String error = null;
                for (int attempt = 0; attempt < 3 && raw == null; attempt++) {
                    try {
                        raw = bus.read(block.unit(), block.offset(), block.count());
                    } catch (Exception ex) {
                        error = ex.getMessage();
                        Thread.sleep(bus.reconnectAfterMs());
                    }
                }
                if (raw == null) {
                    measurements.putAll(SensorProfile.failure(block, "TIMEOUT", System.currentTimeMillis(), 1, Map.of()));
                    System.out.printf("  block %-10s unit %d TIMEOUT (%s)%n", block.name(), block.unit(), error);
                    continue;
                }
                if ("infrared".equals(block.name())) {
                    diagnostics.put("infrared_ambient", SensorProfile.infraredAmbient(raw, infraredOffset));
                }
                measurements.putAll(SensorProfile.decode(block, raw, System.currentTimeMillis(), null,
                        -20, 100, 1, Map.of()));
            }
        }
        System.out.printf("LIVE %s:%d -> %d metrics%n", host, port, measurements.size());
        for (var entry : measurements.entrySet()) {
            var value = entry.getValue();
            System.out.printf("  %-30s %10s %-6s %s%n", entry.getKey(),
                    value.value() == null ? "null" : String.format("%.2f", value.value()), value.unit(), value.quality());
        }
        System.out.printf("  %-30s %10.2f %-6s %s%n", "infrared_ambient",
                ((Number) diagnostics.get("infrared_ambient")).doubleValue(), "°C", "DIAGNOSTIC");
    }
}
