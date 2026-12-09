package com.cayleywcs.adapter.sensor;

import com.cayleywcs.adapter.*;
import com.cayleywcs.adapter.readonly.DeviceEndpoints;
import com.cayleywcs.faultcode.Dr164FaultCatalog;
import com.cayleywcs.protocol.entity.ProtocolPointEntity;
import com.cayleywcs.telemetry.SensorApplicationService;
import com.cayleywcs.telemetry.mapper.SensorGatewayMapper;
import com.cayleywcs.telemetry.polling.SensorPollingService;
import com.cayleywcs.telemetry.profile.*;
import java.util.*;

/** The collection engine triggers one complete cycle on the shared DR164 bus owner. */
public class SensorGatewayAdapter extends AbstractProtocolAdapter {
    private final SensorPollingService polling;
    private final SensorApplicationService applications;
    private final SensorGatewayMapper gateways;
    private final DeviceEndpoints endpoints;
    private SensorApplicationService.Link link;
    public SensorGatewayAdapter(SensorPollingService polling,SensorApplicationService applications,SensorGatewayMapper gateways,DeviceEndpoints endpoints) {
        this.polling=polling;this.applications=applications;this.gateways=gateways;this.endpoints=endpoints;
    }
    @Override public String protocolType(){return SensorPointCatalog.PROTOCOL;}
    @Override protected void doConnect(AdapterContext ctx) {
        link=applications.find(ctx.application().getId(),ctx.application().getTenant_id());
        if(link==null || !Objects.equals(ctx.connParamLong("gatewayId",-1),link.gatewayId()) || !ctx.connParam("sensorKind","").equals(link.sensorKind()))
            throw new ProtocolException(4223,"传感器应用未关联正确的共享网关");
        var gateway=gateways.selectById(link.gatewayId());
        endpoints.resolveForTenant(gateway.getEndpoint_ref(),link.tenantId());
    }
    @Override protected void doDisconnect(){ }
    @Override public boolean heartbeat(){return isConnected();}
    @Override public CollectionContract.Capability collectionCapability(AdapterContext definition) {
        var base=super.collectionCapability(definition);
        boolean shared=SharedGatewayPoints.KIND.equals(definition.application().getDevice_type());
        return new CollectionContract.Capability(base.supported(),base.reason(),shared?List.of("POLL"):List.of("SUBSCRIBE","POLL"),base.points(),shared && base.supported());
    }
    @Override public CollectionContract.Operation planCollection(AdapterContext definition,long id,String operation,String mode,long interval) {
        if(SharedGatewayPoints.KIND.equals(definition.application().getDevice_type()) && interval<2000)throw new ProtocolException(4223,"共享总线采集周期不得小于2000毫秒");
        return super.planCollection(definition,id,operation,mode,interval);
    }
    @Override public CollectionContract.Sample collect(CollectionContract.Operation operation) {
        requireConnected();
        var live=polling.collectShared(link.gatewayId());
        var values=readFrom(live,operation.points());var times=new LinkedHashMap<String,Long>();var qualities=new LinkedHashMap<String,String>();
        for(var point:operation.points()) {
            String field=point.getField_name();Object value=values.get(field);
            if(SharedGatewayPoints.KIND.equals(link.sensorKind()) && value instanceof Map<?,?> group) {
                times.put(field,((Number)group.get("receivedAt")).longValue());qualities.put(field,group.get("quality").toString());
            } else times.put(field,collectionObservedAt(point));
        }
        return new CollectionContract.Sample(values,times,operation.faults()?Dr164FaultCatalog.feedback(live):FaultFeedback.unsupported(),qualities);
    }
    @Override protected long collectionObservedAt(ProtocolPointEntity point) {
        var live=polling.live(link.gatewayId());
        if(live.get("measurements") instanceof Map<?,?> samples && samples.get(point.getField_name()) instanceof Map<?,?> sample && sample.get("receivedAt") instanceof Number time)return time.longValue();
        return 0;
    }
    @Override public Map<String,Object> readAll(List<ProtocolPointEntity> points) {
        requireConnected();
        return readFrom(polling.collectShared(link.gatewayId()),points);
    }
    private Map<String,Object> readFrom(Map<String,Object> live,List<ProtocolPointEntity> points) {
        Map<String,Object> result=new LinkedHashMap<>();
        if(SharedGatewayPoints.KIND.equals(link.sensorKind())) {
            var groups=SharedGatewayPoints.assemble(live);
            for(var point:points) {
                if(!SharedGatewayPoints.FIELDS.contains(point.getField_name()) || !"response".equals(point.getDirection()))throw new ProtocolException(4223,"未定义的共享网关点位");
                result.put(point.getField_name(),groups.get(point.getField_name()));
            }
            return result;
        }
        var gateway=gateways.selectById(link.gatewayId());
        Object data=Objects.equals(live.get("configVersion"),gateway.getConfig_version())?live.get("measurements"):null;
        for(var point:points) {
            if(!SensorPointCatalog.metrics(link.sensorKind()).contains(point.getField_name()) || !"response".equals(point.getDirection()))
                throw new ProtocolException(4223,"未定义的只读传感器点位");
            Object value=null;
            if(data instanceof Map<?,?> samples && samples.get(point.getField_name()) instanceof Map<?,?> sample
                    && "GOOD".equals(sample.get("quality")) && sample.get("receivedAt") instanceof Number time
                    && System.currentTimeMillis()-time.longValue()<=polling.staleAfterMs(link.gatewayId())) value=sample.get("value");
            result.put(point.getField_name(),value);
        }
        return result;
    }
    @Override public Object read(ProtocolPointEntity point){return readAll(List.of(point)).get(point.getField_name());}
    @Override public void write(ProtocolPointEntity point,Object value){throw new ProtocolException(4223,"传感器测量点位仅可读取");}
}
