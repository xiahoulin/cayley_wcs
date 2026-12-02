package com.cayleywcs.agv;

import com.cayleywcs.adapter.PointTypeRegistry;
import com.cayleywcs.telemetry.profile.*;
import com.cayleywcs.protocol.contract.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class SharedGatewayPointsTest {
    Map<String,Object> cycle(boolean noiseFails) {
        var samples=new LinkedHashMap<String,Object>();long now=System.currentTimeMillis();
        var json=new com.fasterxml.jackson.databind.ObjectMapper();
        for(var block:SensorProfile.sharedPlan(0)) {
            var raw=new int[block.count()];Arrays.fill(raw,block.unit()==2?713:200);
            var decoded=noiseFails && block.unit()==2?SensorProfile.failure(block,"TIMEOUT",now,1,Map.of()):SensorProfile.decode(block,raw,now,now-SensorProfile.WARMUP_MS,0,1000,1,Map.of());
            samples.putAll(json.convertValue(decoded,Map.class));
        }
        return Map.of("cycleId","same-cycle","startedAt",now-1000,"finishedAt",now,"measurements",samples,"lastGood",Map.of("noise",Map.of("value",100)));
    }
    @Test void threeStructuredFieldsRetainAllTenVibrationMetricsAndIndividualReceiptQuality() {
        var groups=SharedGatewayPoints.assemble(cycle(false));assertThat(groups.keySet()).containsExactlyElementsOf(SharedGatewayPoints.FIELDS);
        for(var p:SharedGatewayPoints.points(1L)) {
            PointContractValidator.definition("tcp",p);PointContractValidator.value("tcp",p,groups.get(p.getField_name()),4225);
            var group=(Map<?,?>)groups.get(p.getField_name());assertThat(group.get("cycleId")).isEqualTo("same-cycle");assertThat(group.get("sourceSampleAt")).isNull();
        }
        assertThat((Map<?,?>)((Map<?,?>)groups.get("vibration")).get("values")).hasSize(10);
    }
    @Test void failedMeasurementNeverUsesLastGoodAndOtherGroupsBelongToTheSameCycle() {
        var groups=SharedGatewayPoints.assemble(cycle(true));var noise=(Map<?,?>)groups.get("noise");
        assertThat(noise.get("quality")).isEqualTo("TIMEOUT");assertThat(((Map<?,?>)noise.get("values")).get("noise")).isNull();
        assertThat(((Map<?,?>)groups.get("vibration")).get("quality")).isEqualTo("GOOD");
    }
    @Test void structuredTypeIsBoundedAndRestrictedToJsonTransports() {
        assertThatThrownBy(()->PointTypeRegistry.canonical("s7","OBJECT")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->PointTypeRegistry.encode("tcp","OBJECT",Map.of("bad",Double.NaN))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->PointTypeRegistry.encode("tcp","OBJECT",List.of(1))).isInstanceOf(IllegalArgumentException.class);
        Map<String,Object> deep=Map.of();for(int i=0;i<14;i++)deep=Map.of("nested",deep);final var value=deep;
        assertThatThrownBy(()->PointTypeRegistry.encode("tcp","OBJECT",value)).isInstanceOf(IllegalArgumentException.class);
    }
    @Test void malformedMetricSetAndInvalidQualityValuesAreRejected() {
        var group=new LinkedHashMap<>((Map<String,Object>)SharedGatewayPoints.assemble(cycle(false)).get("noise"));group.put("values",Map.of("wrong",12));
        assertThatThrownBy(()->SharedGatewayPoints.validate("noise",group)).isInstanceOf(IllegalArgumentException.class);
    }
}
