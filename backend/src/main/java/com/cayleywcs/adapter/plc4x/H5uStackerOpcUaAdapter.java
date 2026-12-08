package com.cayleywcs.adapter.plc4x;

import com.cayleywcs.adapter.AbstractProtocolAdapter;
import com.cayleywcs.adapter.AdapterContext;
import com.cayleywcs.adapter.CollectionContract;
import com.cayleywcs.adapter.FaultFeedback;
import com.cayleywcs.adapter.PointTypeRegistry;
import com.cayleywcs.adapter.ProtocolException;
import com.cayleywcs.adapter.opcua.MiloOpcUaTransport;
import com.cayleywcs.protocol.contract.PointContractValidator;
import com.cayleywcs.protocol.entity.ProtocolPointEntity;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;

/** H5U one-session transport. Continuous feedback uses one OPC UA subscription for the status area. */
public final class H5uStackerOpcUaAdapter extends AbstractProtocolAdapter {
    private static final List<String> INTERLOCK = List.of("status_Mode", "status_Task", "status_TaskNum", "status_ErrorCode", "PLC_Heart");
    public record Status(int mode, int task, int taskNumber, int fault, boolean heartbeatConfirmed) {
        public boolean ready() { return mode == 2 && task == 0 && fault == 0 && heartbeatConfirmed; }
    }
    private record Observed(DataValue data, long receivedAt) {}
    private final Map<NodeId, Observed> monitored = new ConcurrentHashMap<>();
    private final Object heartLock = new Object();
    private volatile MiloOpcUaTransport transport;
    private Map<String, ProtocolPointEntity> fields;
    private Integer plcHeart;
    private long plcChangedAt;
    private boolean plcHasToggled;
    private long lastWrite;
    private int wcsHeart;
    private int taskNumberLimit;

    @Override public String protocolType() { return "opcua"; }

    @Override protected void doConnect(AdapterContext ctx) throws Exception {
        H5uStackerContract.validate("opcua", ctx.points());
        fields = new LinkedHashMap<>();
        ctx.points().forEach(point -> fields.put(point.getField_name(), point));
        var responses = ctx.points().stream().filter(point -> "response".equals(point.getDirection())).toList();
        var settings = H5uStackerConnectionSettings.read(ctx.connParams(),ctx.timeoutMs());
        taskNumberLimit = settings.taskNumberLimit();
        wcsHeart = 0;
        lastWrite = 0;
        synchronized (heartLock) {
            plcHeart = null;
            plcChangedAt = 0;
            plcHasToggled = false;
        }
        var candidate = new MiloOpcUaTransport(settings.opcUa());
        transport = candidate;
        try {
            candidate.connect("CayleyWCS H5U", "urn:cayleywcs:stacker:h5u:client", () -> {
                if (transport == candidate) markDisconnected();
            });
            refresh(candidate, responses);
            candidate.subscribe(responses.stream().map(H5uStackerContract::nodeId).toList(),
                    H5uStackerContract.PUBLISH_INTERVAL_MS, (index, value) -> {
                        if (transport == candidate) observe(responses.get(index), value, System.currentTimeMillis());
                    });
        } catch (Exception failure) {
            try { doDisconnect(); } catch (Exception close) { failure.addSuppressed(close); }
            throw failure;
        }
    }

    @Override protected void doDisconnect() throws Exception {
        var previous = transport;
        transport = null;
        monitored.clear();
        if (previous != null) previous.close();
    }

    @Override public boolean heartbeat() {
        requireConnected();
        long now = System.currentTimeMillis();
        synchronized (heartLock) {
            if (now - plcChangedAt >= H5uStackerContract.HEARTBEAT_TIMEOUT_MS) {
                markDisconnected();
                throw new ProtocolException(4222, "PLC_Heart 连续 15 秒未翻转");
            }
        }
        if (lastWrite == 0 || now - lastWrite >= H5uStackerContract.HEARTBEAT_MS) {
            int next = 1 - wcsHeart;
            write(fields.get("WCS_Heart"), next);
            wcsHeart = next;
            lastWrite = now;
        }
        return true;
    }

    public int taskNumberLimit() { return taskNumberLimit; }

    public Status status() {
        var points = INTERLOCK.stream().map(fields::get).toList();
        var sample = readAll(points);
        for (var point : points) PointContractValidator.value("opcua", point, sample.get(point.getField_name()), 4225);
        synchronized (heartLock) {
            long age = System.currentTimeMillis() - plcChangedAt;
            return new Status(value(sample, "status_Mode"), value(sample, "status_Task"),
                    value(sample, "status_TaskNum"), value(sample, "status_ErrorCode"),
                    plcHasToggled && age < H5uStackerContract.HEARTBEAT_TIMEOUT_MS);
        }
    }

    private static int value(Map<String, Object> values, String field) {
        return ((Number) values.get(field)).intValue();
    }

    @Override public Object read(ProtocolPointEntity point) {
        return readAll(List.of(point)).get(point.getField_name());
    }

    @Override public Map<String, Object> readAll(List<ProtocolPointEntity> points) {
        requireConnected();
        try {
            return refresh(transport, points);
        } catch (Exception ex) {
            throw ProtocolException.io("汇川堆垛机批量读取", ex);
        }
    }

    private Map<String, Object> refresh(MiloOpcUaTransport candidate, List<ProtocolPointEntity> points) throws Exception {
        var nodes = points.stream().map(H5uStackerContract::nodeId).toList();
        var values = candidate.readValues(nodes);
        if (values.size() != points.size()) throw new ProtocolException(4225, "汇川 OPC UA 批量读返回数量不符");
        var result = new LinkedHashMap<String, Object>();
        long received = System.currentTimeMillis();
        for (int i = 0; i < points.size(); i++) {
            var point = points.get(i);
            var data = values.get(i);
            result.put(point.getField_name(), decode(point, data));
            if ("response".equals(point.getDirection())) observe(point, data, received);
        }
        return result;
    }

    private void observe(ProtocolPointEntity point, DataValue data, long received) {
        monitored.put(H5uStackerContract.nodeId(point), new Observed(data, received));
        if ("PLC_Heart".equals(point.getField_name()) && data.getStatusCode().isGood()
                && data.getValue().getValue() instanceof Short heart && (heart == 0 || heart == 1)) {
            synchronized (heartLock) {
                if (plcHeart == null || plcHeart.intValue() != heart) {
                    plcHasToggled |= plcHeart != null;
                    plcHeart = (int) heart;
                    plcChangedAt = received;
                }
            }
        }
    }

    private Object decode(ProtocolPointEntity point, DataValue data) {
        if (!data.getStatusCode().isGood()) throw new ProtocolException(4225,
                "汇川点位 " + point.getField_name() + " OPC UA 状态为 " + data.getStatusCode());
        var value = data.getValue().getValue();
        if ("FLOAT32".equals(point.getLogical_type())) {
            if (value instanceof Float f && Float.isFinite(f)) return f;
        } else if (value instanceof Short word) {
            if (!H5uStackerContract.usesTaskWord("opcua", point)) return word.longValue();
            int unsigned = Short.toUnsignedInt(word);
            if (unsigned <= H5uStackerContract.MAX_TASK_NUMBER) return (long) unsigned;
        }
        throw new ProtocolException(4225, "汇川点位 " + point.getField_name() + " 返回类型或值域与合同不符");
    }

    @Override public void write(ProtocolPointEntity point, Object value) {
        requireConnected();
        if (!"request".equals(point.getDirection()) || !H5uStackerContract.isH5u(point)) {
            throw new ProtocolException(4224, "该汇川点位不可写：" + point.getField_name());
        }
        short encoded;
        if (H5uStackerContract.usesTaskWord("opcua", point)) {
            int number = PointTypeRegistry.number(value).intValueExact();
            if (number < 0 || number > taskNumberLimit) throw new ProtocolException(4224, "汇川命令任务号超出配置的编码范围");
            encoded = (short) number;
        } else {
            encoded = (Short) PointTypeRegistry.encode("opcua", "INT16", value);
        }
        try {
            var result = transport.writeValue(H5uStackerContract.nodeId(point), encoded);
            if (!result.isGood()) throw new ProtocolException(4224, "PLC 拒绝写入 " + point.getField_name() + "：" + result);
        } catch (Exception ex) {
            throw ProtocolException.io(point.getField_name(), ex);
        }
    }

    @Override public CollectionContract.Capability collectionCapability(AdapterContext definition) {
        var capability = super.collectionCapability(definition);
        if (!capability.supported()) return capability;
        if (!definition.points().stream().allMatch(H5uStackerContract::isH5u)
                || !java.util.Objects.equals(context == null ? definition.application().getProtocol_id() : context.protocol().getId(), definition.protocol().getId())) {
            return CollectionContract.Capability.unsupported("汇川状态订阅须使用应用当前启用的 H5U 协议");
        }
        return new CollectionContract.Capability(true, "", List.of("SUBSCRIBE", "POLL"), capability.points(), capability.faults());
    }

    @Override public CollectionContract.Sample collect(CollectionContract.Operation operation) {
        requireConnected();
        if (!"SUBSCRIBE".equals(operation.mode())) return super.collect(operation);
        long now = System.currentTimeMillis();
        // Unchanged OPC UA values emit no notification. Revalidate an aging group by one Read service call.
        if (operation.points().stream().anyMatch(point -> {
            var feedback = monitored.get(H5uStackerContract.nodeId(point));
            return feedback == null || now - feedback.receivedAt() >= H5uStackerContract.HEARTBEAT_MS;
        })) readAll(operation.points());
        var values = new LinkedHashMap<String, Object>();
        var times = new LinkedHashMap<String, Long>();
        var qualities = new LinkedHashMap<String, String>();
        for (var point : operation.points()) {
            var sample = monitored.get(H5uStackerContract.nodeId(point));
            if (sample == null) continue;
            try {
                var value = PointContractValidator.value("opcua", point, decode(point, sample.data()), 4225);
                values.put(point.getField_name(), value);
                times.put(point.getField_name(), sample.receivedAt());
            } catch (RuntimeException invalid) {
                qualities.put(point.getField_name(), "BAD");
            }
        }
        return new CollectionContract.Sample(values, times, faultsFromPoints(operation.points(), values), qualities);
    }

    @Override protected FaultFeedback faultsFromPoints(List<ProtocolPointEntity> points, Map<String, Object> feedback) {
        String source = "status_ErrorCode";
        if (points.stream().noneMatch(point -> source.equals(point.getField_name()))) return FaultFeedback.unsupported();
        if (!(feedback.get(source) instanceof Number code)) return FaultFeedback.unknown(source);
        return FaultFeedback.good(code.longValue() == 0 ? List.of() : List.of(new FaultFeedback.Signal(code.longValue(), "error")), source);
    }
}
