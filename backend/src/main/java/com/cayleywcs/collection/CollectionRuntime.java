package com.cayleywcs.collection;

import com.cayleywcs.adapter.*;
import com.cayleywcs.protocol.contract.PointContractValidator;
import java.util.*;

/** One application's read-only schedule. Protocol and point identities never share a value slot. */
public final class CollectionRuntime {
    private CollectionContract.Plan plan;
    private final Map<Long,Long> due=new HashMap<>();
    private final Map<String,Map<String,Object>> samples=new LinkedHashMap<>();
    private final Map<Long,FaultFeedback> faultSources=new LinkedHashMap<>();
    public CollectionRuntime(CollectionContract.Plan plan){replace(plan);}
    public synchronized long epoch(){return plan.epoch();}
    public synchronized void replace(CollectionContract.Plan next){plan=next;due.clear();samples.clear();faultSources.clear();}
    public synchronized void poll(ProtocolAdapter adapter) {
        for(var operation:plan.operations()) {
            long now=System.currentTimeMillis();if(now<due.getOrDefault(operation.bindingId(),0L))continue;
            try {
                var batch=adapter.collect(operation);
                for(var point:operation.points()) {
                    Object value=batch.values().get(point.getField_name());String quality=batch.qualities().getOrDefault(point.getField_name(),"GOOD"),message="";
                    long received=batch.observedAt().getOrDefault(point.getField_name(),0L);
                    try {value=PointContractValidator.value(operation.protocol().getProtocol_type(),point,value,4225);}
                    catch(RuntimeException ex){quality="BAD";message=Objects.toString(ex.getMessage(),"点位值校验失败");}
                    if("GOOD".equals(quality) && (value==null || received==0))quality="UNKNOWN";
                    var sample=new LinkedHashMap<String,Object>();sample.put("value",value);sample.put("quality",quality);sample.put("receivedAt",received==0?null:received);sample.put("message",message);
                    sample.put("intervalMs",operation.intervalMs());sample.put("protocolId",operation.protocol().getId());sample.put("pointId",point.getId());
                    samples.put(CollectionContract.key(point.getId()),sample);
                }
                if(operation.faults())faultSources.put(operation.bindingId(),batch.faults());
            } catch(RuntimeException ex) {
                for(var point:operation.points()) {
                    String key=CollectionContract.key(point.getId());var sample=new LinkedHashMap<String,Object>(samples.getOrDefault(key,Map.of()));
                    sample.put("quality","BAD");sample.put("message",Objects.toString(ex.getMessage(),"采集失败"));sample.put("intervalMs",operation.intervalMs());sample.put("protocolId",operation.protocol().getId());sample.put("pointId",point.getId());samples.put(key,sample);
                }
                if(operation.faults())faultSources.put(operation.bindingId(),FaultFeedback.unknown("protocol:"+operation.protocol().getId()));
            }
            due.put(operation.bindingId(),System.currentTimeMillis()+operation.intervalMs());
            if(!adapter.isConnected())break;
        }
    }
    public synchronized Map<String,Map<String,Object>> samples() {
        var result=new LinkedHashMap<String,Map<String,Object>>();long now=System.currentTimeMillis();
        samples.forEach((key,value)->{
            var sample=new LinkedHashMap<>(value);
            if("GOOD".equals(sample.get("quality")) && sample.get("receivedAt") instanceof Number time && now-time.longValue()>Math.max(6000,3*((Number)sample.get("intervalMs")).longValue()))sample.put("quality","STALE");
            result.put(key,sample);
        });return result;
    }
    public synchronized Map<String,Object> values(long mainProtocol) {
        var result=new LinkedHashMap<String,Object>();var names=new HashMap<String,Integer>();
        var current=samples();
        for(var operation:plan.operations())for(var point:operation.points())names.merge(point.getField_name(),1,Integer::sum);
        for(var operation:plan.operations())for(var point:operation.points()) {
            var sample=current.get(CollectionContract.key(point.getId()));if(sample==null || !"GOOD".equals(sample.get("quality")))continue;
            Object value=sample.get("value");if(value==null)continue;
            result.put(CollectionContract.key(point.getId()),value);
            if(names.get(point.getField_name())==1 || operation.protocol().getId()==mainProtocol)result.put(point.getField_name(),value);
        }
        return result;
    }
    public synchronized FaultFeedback faults() {
        var signals=new ArrayList<FaultFeedback.Signal>();boolean supported=false,complete=true;long now=System.currentTimeMillis();
        for(var operation:plan.operations())if(operation.faults()) {
            supported=true;var feedback=faultSources.get(operation.bindingId());
            if(feedback==null || !feedback.valid() || now-feedback.receivedAt()>Math.max(6000,operation.intervalMs()*3)){complete=false;continue;}
            signals.addAll(feedback.signals());
        }
        if(!supported)return FaultFeedback.unsupported();
        return complete?FaultFeedback.good(signals,"collection"):new FaultFeedback(true,"UNKNOWN",signals,now,"collection");
    }
}
