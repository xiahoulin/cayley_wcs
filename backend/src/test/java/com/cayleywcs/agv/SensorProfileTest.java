package com.cayleywcs.agv;

import com.cayleywcs.telemetry.profile.SensorProfile;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class SensorProfileTest {
    @Test void threeRequestsDecodeTwelveMetricsIncludingTheWholeVibrationFrame() {
        var plan = SensorProfile.plan(0);
        assertThat(plan).extracting(SensorProfile.Block::unit, SensorProfile.Block::offset, SensorProfile.Block::count)
                .containsExactly(
                        tuple(1, 0x003A, 13), tuple(2, 0x0000, 1), tuple(3, 0x0000, 2));
        var vibration = SensorProfile.decode(plan.getFirst(), new int[]{60000, 65535, 0, 11, 22, 33, 0xFF9C, 10, 20, 30, 500, 600, 700},
                1000, null, -20, 100, 1, Map.of());
        assertThat(vibration.get("vibration_speed_x").value()).isEqualTo(600.0);
        assertThat(vibration.get("vibration_speed_y").quality()).isEqualTo("OUT_OF_RANGE");
        assertThat(vibration.get("vibration_speed_z").value()).isEqualTo(0.0);
        assertThat(vibration.get("vibration_chip_temperature").value()).isEqualTo(-1.0);
        assertThat(vibration.get("vibration_displacement_x").value()).isEqualTo(10.0);
        assertThat(vibration.get("vibration_frequency_x").value()).isEqualTo(50.0);
        assertThat(plan.stream().mapToInt(item -> item.metrics().size()).sum()).isEqualTo(12);
    }

    @Test void chipTemperatureIsSignedAndFfffMeansUnknown() {
        var block = SensorProfile.VIBRATION_SPLIT.get(1);
        var negative = SensorProfile.decode(block, new int[]{0xFF9C}, 1, null, 0, 600, 1, Map.of())
                .get("vibration_chip_temperature");
        assertThat(negative.value()).isEqualTo(-1.0);
        var unknown = SensorProfile.decode(block, new int[]{0xFFFF}, 1, null, 0, 600, 1, Map.of())
                .get("vibration_chip_temperature");
        assertThat(unknown.quality()).isEqualTo("UNKNOWN");
        assertThat(unknown.value()).isNull();
    }

    @Test void infraredSelectsTheTargetRegisterAndKeepsAmbientSeparate() {
        var target1 = SensorProfile.plan(1).get(2);
        assertThat(target1.unit()).isEqualTo(3);
        assertThat(target1.count()).isEqualTo(2);
        long power = 1000, warm = power + SensorProfile.WARMUP_MS;
        assertThat(SensorProfile.decode(target1, new int[]{180, 200}, warm, null, 0, 600, 1, Map.of())
                .get("infrared_temperature").quality()).isEqualTo("WARMUP_UNKNOWN");
        assertThat(SensorProfile.decode(target1, new int[]{180, 200}, warm - 1, power, 0, 600, 1, Map.of())
                .get("infrared_temperature").quality()).isEqualTo("WARMING_UP");
        var valid = SensorProfile.decode(target1, new int[]{180, 200}, warm, power, -20, 100, 1, Map.of())
                .get("infrared_temperature");
        assertThat(valid.value()).isEqualTo(20.0);
        assertThat(valid.quality()).isEqualTo("GOOD");
        assertThat(SensorProfile.infraredAmbient(new int[]{180, 200}, 1)).isEqualTo(18.0);
        assertThat(SensorProfile.decode(SensorProfile.plan(0).get(2), new int[]{180, 200}, warm, power, -20, 100, 1, Map.of())
                .get("infrared_temperature").value()).isEqualTo(18.0);
        assertThat(SensorProfile.decode(target1, new int[]{180, 200}, warm, power, 30, 100, 1, Map.of())
                .get("infrared_temperature").quality()).isEqualTo("OUT_OF_RANGE");
    }

    @Test void noiseScalesAndFailureDoesNotManufactureZero() {
        var block = SensorProfile.plan(0).get(1);
        assertThat(block.unit()).isEqualTo(2);
        var noise = SensorProfile.decode(block, new int[]{713}, 9000, null, 0, 600, 1, Map.of()).get("noise");
        assertThat(noise.value()).isEqualTo(71.3);
        assertThat(noise.quality()).isEqualTo("GOOD");
        assertThat(noise.receivedAt()).isEqualTo(9000);
        assertThat(SensorProfile.decode(block, new int[]{100}, 9000, null, 0, 600, 1, Map.of())
                .get("noise").quality()).isEqualTo("OUT_OF_RANGE");
        var failed = SensorProfile.failure(block, "TIMEOUT", 10000, 1, Map.of()).get("noise");
        assertThat(failed.raw()).isNull();
        assertThat(failed.value()).isNull();
        assertThat(failed.quality()).isEqualTo("TIMEOUT");
    }
}
