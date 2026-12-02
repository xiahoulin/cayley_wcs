package com.cayleywcs.agv;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import com.cayleywcs.telemetry.profile.SensorProfile;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SensorProfileFieldMapTest {
    @Test void vibrationFallbackUsesOnlyTheAddressedRegisterRanges() {
        assertThat(SensorProfile.VIBRATION_SPLIT)
                .extracting(SensorProfile.Block::unit, SensorProfile.Block::offset, SensorProfile.Block::count)
                .containsExactly(tuple(1, 0x003A, 3), tuple(1, 0x0040, 1), tuple(1, 0x0041, 3), tuple(1, 0x0044, 3));
    }

    @Test void fieldSheetSamplesConvertAsDocumented() {
        var plan = SensorProfile.plan(1);
        var vibration = SensorProfile.VIBRATION_SPLIT.get(1);
        var noise = plan.get(1);
        var infrared = plan.get(2);
        // 噪声 r0=0x0214 -> 53.2 dB(A)
        assertThat(SensorProfile.decode(noise, new int[]{0x0214}, 1, null, -20, 100, 1, Map.of())
                .get("noise").value()).isEqualTo(53.2);
        // 红外 r0/r1=0x00BA -> 18.6 ℃
        assertThat(SensorProfile.decode(infrared, new int[]{0x00BA, 0x00BA}, 1, null, -20, 100, 1, Map.of())
                .get("infrared_temperature").value()).isEqualTo(18.6);
        assertThat(SensorProfile.infraredAmbient(new int[]{0x00BA, 0x00BA}, 1)).isEqualTo(18.6);
        assertThat(SensorProfile.decode(infrared, new int[]{0x00BA, 0xFF9C}, 1 + SensorProfile.WARMUP_MS, 1L, -20, 100, 1, Map.of())
                .get("infrared_temperature").value()).isEqualTo(-10.0);
        // 振动 r6=0x0768 -> 18.96 ℃
        assertThat(SensorProfile.decode(vibration, new int[]{0x0768}, 1, null, -20, 100, 1, Map.of())
                .get("vibration_chip_temperature").value()).isEqualTo(18.96);
    }
}
