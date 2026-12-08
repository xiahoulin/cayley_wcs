package com.cayleywcs.adapter;

import static org.assertj.core.api.Assertions.*;
import com.cayleywcs.protocol.entity.ProtocolEntity;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;

class ProtocolTimeoutTest {
    private final ObjectMapper json=new ObjectMapper();
    @Test void missingOverrideIsInheritedAndActiveOperationDoesNotMutateConnection() {
        assertThat(ProtocolTimeout.resolve(450, null)).isEqualTo(450);
        assertThat(ProtocolTimeout.withValue(900,()->ProtocolTimeout.current(450))).isEqualTo(900);
        assertThat(ProtocolTimeout.withValue(900,()->ProtocolTimeout.withRemaining(1,()->ProtocolTimeout.current(450)))).isEqualTo(1);
        assertThat(ProtocolTimeout.current(450)).isEqualTo(450);
        assertThatThrownBy(()->ProtocolTimeout.resolve(null,900)).hasMessageContaining("执行协议");
        assertThatThrownBy(()->ProtocolTimeout.withValue(99,()->null)).hasMessageContaining("100");
    }
    @Test void setterKeepsAnExplicitIntegerAndDeclinesWrongTypes() throws Exception {
        assertThat(json.readValue("{}",ProtocolEntity.class).isTimeoutProvided()).isFalse();
        var p=json.readValue("{\"timeout_ms\":4500}",ProtocolEntity.class);
        assertThat(p.getTimeoutMs()).isEqualTo(4500);
        assertThat(p.isTimeoutProvided()).isTrue();
        assertThat(json.valueToTree(p).path("timeout_ms").intValue()).isEqualTo(4500);
        for(var x:java.util.List.of("null","0","100.1","3600001","123456789000","\"4500\""))
            assertThatThrownBy(()->json.readValue("{\"timeout_ms\":"+x+"}",ProtocolEntity.class)).isInstanceOf(Exception.class);
    }
    @Test void applicationAndVendorUrlCannotOverrideTheValue() {
        for(var k:ProtocolTimeout.LEGACY_KEYS)assertThatThrownBy(()->ProtocolTimeout.rejectApplicationKeys(Map.of(k,5000))).hasMessageContaining("协议管理");
        assertThatThrownBy(()->ProtocolTimeout.rejectApplicationKeys(Map.of("plc4xConnectionString","s7://test?request-timeout=3"))).hasMessageContaining("协议超时");
    }
    @Test void oneThreadCannotLeakItsOverrideToAnotherOperation() throws Exception {
        try(var pool=Executors.newVirtualThreadPerTaskExecutor()){
            var a=pool.submit(()->ProtocolTimeout.withValue(1200,()->ProtocolTimeout.current(100)));
            var b=pool.submit(()->ProtocolTimeout.withValue(2400,()->ProtocolTimeout.current(100)));
            assertThat(a.get()).isEqualTo(1200);assertThat(b.get()).isEqualTo(2400);
            assertThat(ProtocolTimeout.current(100)).isEqualTo(100);
        }
    }
}
