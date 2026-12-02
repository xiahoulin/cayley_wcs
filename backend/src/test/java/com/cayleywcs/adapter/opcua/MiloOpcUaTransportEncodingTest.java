package com.cayleywcs.adapter.opcua;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import java.net.URI;
import java.util.concurrent.CompletableFuture;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.stack.core.channel.EncodingLimits;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.serialization.OpcUaBinaryStreamEncoder;
import org.eclipse.milo.opcua.stack.core.serialization.SerializationContext;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

class MiloOpcUaTransportEncodingTest {
    @ParameterizedTest
    @ValueSource(shorts = {0, 1})
    void heartbeatWriteEncodesOnlyTheInt16Value(short value) throws Exception {
        var settings = new OpcUaConnectionSettings(URI.create("opc.tcp://127.0.0.1:4840"),
                5000, SecurityPolicy.None, null);
        var transport = new MiloOpcUaTransport(settings);
        var client = mock(OpcUaClient.class);
        var node = new NodeId(4, "WCS_Heart");
        ReflectionTestUtils.setField(transport, "client", client);
        when(client.writeValue(eq(node), any(DataValue.class))).thenAnswer(write -> {
            var context = mock(SerializationContext.class);
            when(context.getEncodingLimits()).thenReturn(EncodingLimits.DEFAULT);
            var bytes = Unpooled.buffer();
            try {
                new OpcUaBinaryStreamEncoder(context).setBuffer(bytes).writeDataValue(write.getArgument(1));
                assertThat(ByteBufUtil.getBytes(bytes)).containsExactly((byte) 0x01, (byte) 0x04, (byte) value, (byte) 0);
            } finally {
                bytes.release();
            }
            return CompletableFuture.completedFuture(StatusCode.GOOD);
        });

        assertThat(transport.writeValue(node, value)).isEqualTo(StatusCode.GOOD);
    }
}
