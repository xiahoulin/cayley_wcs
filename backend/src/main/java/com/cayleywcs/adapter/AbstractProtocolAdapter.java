package com.cayleywcs.adapter;

import com.cayleywcs.protocol.entity.ProtocolPointEntity;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 适配器模板方法：固化连接生命周期与 readAll 的 JSON 组装，
 * 子类只实现 doConnect/doDisconnect/read/write/heartbeat 等协议细节。
 */
public abstract class AbstractProtocolAdapter implements ProtocolAdapter {
    protected final Logger log = LoggerFactory.getLogger(getClass());

    private volatile boolean connected = false;
    protected AdapterContext context;

    @Override
    public final void connect(AdapterContext ctx) throws Exception {
        this.context = ctx;
        log.info("[{}] connecting protocol={} app={}", protocolType(), ctx.protocol().getProtocol_code(),
                ctx.application().getApp_code());
        doConnect(ctx);
        connected = true;
        log.info("[{}] connected app={}", protocolType(), ctx.application().getApp_code());
    }

    @Override
    public final void disconnect() {
        try {
            doDisconnect();
        } catch (Exception ex) {
            log.warn("[{}] disconnect error: {}", protocolType(), ex.getMessage());
        } finally {
            connected = false;
        }
    }

    @Override
    public boolean isConnected() {
        return connected;
    }

    @Override
    public Map<String, Object> readAll(List<ProtocolPointEntity> points) {
        Map<String, Object> snapshot = new LinkedHashMap<>();
        for (ProtocolPointEntity point : points) {
            if (!"response".equals(point.getDirection())) {
                continue;
            }
            Object raw = read(point);
            Object value = decodeResponse(point, raw);
            if (value == null || snapshot.putIfAbsent(point.getField_name(), value) != null) {
                throw new ProtocolException(4225,"点位采集值缺失或字段重复：" + point.getField_name());
            }
        }
        return snapshot;
    }

    protected void requireConnected() {
        if (!isConnected()) { throw new ProtocolException(4222,"协议连接尚未建立"); }
    }

    @Override public CollectionContract.Capability collectionCapability(AdapterContext definition) {
        if(!protocolType().equals(definition.protocolType()))return CollectionContract.Capability.unsupported("协议传输类型与当前应用适配器不匹配");
        var points=definition.points().stream().filter(p->"response".equals(p.getDirection())).toList();
        if(points.isEmpty())return CollectionContract.Capability.unsupported("协议没有可读取的响应点位");
        boolean faults=points.stream().anyMatch(p->"status_ErrorCode".equals(p.getField_name()) || p.getConstraints()!=null && Boolean.TRUE.equals(p.getConstraints().get("fault_codes")));
        return new CollectionContract.Capability(true,"",List.of("POLL"),points,faults);
    }
    @Override public CollectionContract.Operation planCollection(AdapterContext definition,long bindingId,String operation,String mode,long intervalMs) {
        var capability=collectionCapability(definition);
        if(!capability.supported())throw new ProtocolException(4223,capability.reason());
        if(!"read".equals(operation) || !capability.modes().contains(mode))throw new ProtocolException(4223,"该协议不支持所选的只读采集操作或采集方式");
        if(intervalMs<500 || intervalMs>3600000)throw new ProtocolException(4223,"采集周期必须在500～3600000毫秒之间");
        if(definition.points().isEmpty() || definition.points().stream().anyMatch(p->!"response".equals(p.getDirection())))throw new ProtocolException(4223,"请选择至少一个可采集响应点位");
        return new CollectionContract.Operation(bindingId,definition.protocol(),definition.points(),mode,intervalMs,capability.faults());
    }
    @Override public CollectionContract.Sample collect(CollectionContract.Operation operation) {
        var values=readAll(operation.points());var observed=new LinkedHashMap<String,Long>();
        for(var point:operation.points())if(values.get(point.getField_name())!=null)observed.put(point.getField_name(),collectionObservedAt(point));
        return new CollectionContract.Sample(values,observed,faultsFromPoints(operation.points(),values));
    }
    protected long collectionObservedAt(ProtocolPointEntity point){return System.currentTimeMillis();}

    @Override public ExecutionStop.Result stopExecution(ExecutionStop.Request request) {
        // Only an explicit engineering point defines the stop command for a generic device.
        if (context==null) return ProtocolAdapter.super.stopExecution(request);
        var point=context.points().stream()
                .filter(p->"cmd_Stop".equals(p.getField_name()) && "request".equals(p.getDirection()))
                .filter(p->"internal".equals(p.getPoint_scope()) && p.getConstraints()!=null
                        && p.getConstraints().get("stop_value")!=null)
                .findFirst().orElse(null);
        if (point==null) return ProtocolAdapter.super.stopExecution(request);
        requireConnected();
        write(point,com.cayleywcs.protocol.contract.PointContractValidator.value(protocolType(),point,point.getConstraints().get("stop_value"),4224));
        long sentAt=System.currentTimeMillis();
        var receipt=Map.<String,Object>of("field",point.getField_name());
        var result=ExecutionStop.confirm(this::executionIdle,sentAt,receipt);
        if (result.confirmed() && point.getConstraints().get("stop_reset_value")!=null) {
            write(point,com.cayleywcs.protocol.contract.PointContractValidator.value(protocolType(),point,point.getConstraints().get("stop_reset_value"),4224));
            return ExecutionStop.confirm(this::executionIdle,System.currentTimeMillis(),Map.of("field",point.getField_name(),"reset",true));
        }
        return result;
    }

    @Override public ExecutionIdleFeedback executionIdle() {
        requireConnected();
        if(context==null)return ExecutionIdleFeedback.unsupported("缺少应用协议配置");
        boolean door="auto_door".equals(context.application().getDevice_type());
        String field=door?"status_DoorState":"status_Task";
        var points=context.points().stream().filter(p->"response".equals(p.getDirection()))
                .filter(p->field.equals(p.getField_name()) || "status_ErrorCode".equals(p.getField_name())
                        || p.getConstraints()!=null && Boolean.TRUE.equals(p.getConstraints().get("fault_codes"))).toList();
        if(points.stream().noneMatch(p->field.equals(p.getField_name())))return ExecutionIdleFeedback.unsupported("协议缺少设备作业状态反馈");
        var sample=collect(new CollectionContract.Operation(0,context.protocol(),points,"POLL",1000,true));
        var faults=sample.faults();Object value=sample.values().get(field);
        boolean idle=value instanceof Number n && Double.isFinite(n.doubleValue()) && (n.doubleValue()==0 || door && n.doubleValue()==1)
                && faults.valid() && faults.signals().stream().noneMatch(s->!"warn".equals(s.severity()) && !"info".equals(s.severity()));
        long observed=points.stream().mapToLong(p->sample.observedAt().getOrDefault(p.getField_name(),0L)).min().orElse(0);
        var state=new LinkedHashMap<String,Object>();state.put(field,value==null?"UNKNOWN":value);state.put("faults",faults.signals());
        return new ExecutionIdleFeedback(true,idle,observed,state,Map.of("values",sample.values(),"faultQuality",faults.quality()));
    }

    @Override public FaultFeedback readFaults(Map<String,Object> feedback) {
        if(context==null)return FaultFeedback.unsupported();
        return faultsFromPoints(context.points(),feedback);
    }
    protected FaultFeedback faultsFromPoints(List<ProtocolPointEntity> points,Map<String,Object> feedback) {
        var point=points.stream().filter(p->"response".equals(p.getDirection()))
                .filter(p->"status_ErrorCode".equals(p.getField_name()) || p.getConstraints()!=null && Boolean.TRUE.equals(p.getConstraints().get("fault_codes")))
                .findFirst().orElse(null);
        if(point==null)return FaultFeedback.unsupported();
        Object raw=feedback.get(point.getField_name());
        if(raw==null)return FaultFeedback.unknown(point.getField_name());
        var values=new java.util.ArrayList<Object>();
        if(raw instanceof java.util.Collection<?> collection)values.addAll(collection);
        else if(raw.getClass().isArray())for(int i=0;i<java.lang.reflect.Array.getLength(raw);i++)values.add(java.lang.reflect.Array.get(raw,i));
        else values.add(raw);
        var signals=new java.util.ArrayList<FaultFeedback.Signal>();
        for(Object value:values) {
            try {
                long code=new java.math.BigDecimal(value.toString()).longValueExact();
                if(code<0)return FaultFeedback.unknown(point.getField_name());
                if(code!=0)signals.add(new FaultFeedback.Signal(code,"error"));
            } catch(RuntimeException ex) { return FaultFeedback.unknown(point.getField_name()); }
        }
        return FaultFeedback.good(signals,point.getField_name());
    }

    protected void verifyWriteEcho(ProtocolPointEntity point, Object expected, Object returned) {
        Object normalExpected = decodeResponse(point, expected);
        Object normalReturned = decodeResponse(point, returned);
        if (!java.util.Objects.equals(normalExpected, normalReturned)) {
            throw new ProtocolException(4225,"设备写入回执与请求点位值不同："+point.getField_name());
        }
    }

    protected Object encodeValue(ProtocolPointEntity point,Object value) {
        try { return DataCodec.encode(protocolType(),point.getData_type(),value); }
        catch (IllegalArgumentException ex) { throw new ProtocolException(4224,"点位值不可编码："+point.getField_name()+"，"+ex.getMessage(),ex); }
    }
    protected Object decodeResponse(ProtocolPointEntity point,Object value) {
        try { return DataCodec.decode(protocolType(),point.getData_type(),value); }
        catch (IllegalArgumentException ex) { throw new ProtocolException(4225,"响应点位值不匹配："+point.getField_name()+"，"+ex.getMessage(),ex); }
    }

    protected void markDisconnected() {
        connected = false;
    }

    protected abstract void doConnect(AdapterContext ctx) throws Exception;

    protected abstract void doDisconnect() throws Exception;
}
