package com.cayleywcs.telemetry.profile;

import com.cayleywcs.protocol.entity.ProtocolPointEntity;
import java.math.BigDecimal;
import java.util.*;

/** Three logical values assembled only from a completed bus cycle, never from lastGood. */
public final class SharedGatewayPoints {
    public static final String KIND="sensor_gateway";
    public static final List<String> FIELDS=List.of("vibration","noise","infrared_temperature");
    public static String kind(String field) { return switch(field) {
        case "vibration" -> "vibration_sensor"; case "noise" -> "noise_sensor";
        case "infrared_temperature" -> "infrared_sensor"; default -> throw new IllegalArgumentException("未知网关逻辑点位"); }; }
    public static List<ProtocolPointEntity> points(Long protocolId) {
        var result=new ArrayList<ProtocolPointEntity>();
        for(String field:FIELDS) {
            var p=new ProtocolPointEntity();p.setProtocol_id(protocolId);p.setField_name(field);
            p.setSymbol_name(SensorPointCatalog.NAMES.get(kind(field)));p.setTemplate_code(KIND);p.setTemplate_version(1L);
            p.setDirection("response");p.setOperation("result");p.setPoint_scope("business");
            p.setAddress("cycle/"+field);p.setLogical_type("OBJECT");p.setData_type("OBJECT");p.setScale(BigDecimal.ONE);
            p.setRequired(true);p.setNullable(true);p.setSort((long)result.size());p.setConstraints(Map.of());
            p.setDescription("整轮轮询完成后发布；values 为本轮有效指标，measurements 保留各指标质量、原始值和接收时间。设备无采样时钟，不表示同步采样。");result.add(p);
        }
        return result;
    }
    public static Map<String,Object> assemble(Map<String,Object> cycle) {
        return cycle.containsKey("cycleId")?assemble(cycle,false):Map.of();
    }
    public static Map<String,Object> latest(Map<String,Object> live) {
        return assemble(live,true);
    }
    private static Map<String,Object> assemble(Map<String,Object> cycle, boolean previewObservedValues) {
        if(!(cycle.get("measurements") instanceof Map<?,?> source))return Map.of();
        var groups=new LinkedHashMap<String,Object>();
        for(String field:FIELDS) {
            var values=new LinkedHashMap<String,Object>();var measurements=new LinkedHashMap<String,Object>();
            var qualities=new LinkedHashSet<String>();long received=0;int good=0;
            for(String name:SensorPointCatalog.metrics(kind(field))) {
                Map<?,?> sample=source.get(name) instanceof Map<?,?> m?m:Map.of();
                String quality=Objects.toString(sample.get("quality"),"UNKNOWN");qualities.add(quality);
                boolean valid="GOOD".equals(quality) && sample.get("value") instanceof Number;
                values.put(name,valid?sample.get("value"):null);if(valid)good++;
                var detail=new LinkedHashMap<String,Object>();detail.put("value",valid?sample.get("value"):null);
                detail.put("raw",sample.get("raw"));detail.put("quality",quality);detail.put("unit",SensorProfile.unit(name));
                detail.put("receivedAt",sample.get("receivedAt"));detail.put("label",SensorPointCatalog.label(name));
                if(previewObservedValues && ("WARMUP_UNKNOWN".equals(quality) || "WARMING_UP".equals(quality))
                        && sample.get("value") instanceof Number observed)detail.put("observedValue",observed);
                measurements.put(name,detail);
                if(sample.get("receivedAt") instanceof Number time)received=Math.max(received,time.longValue());
            }
            String quality=good==values.size()?"GOOD":good>0?"PARTIAL":qualities.size()==1?qualities.iterator().next():"UNKNOWN";
            var group=new LinkedHashMap<String,Object>();
            for(String key:List.of("cycleId","startedAt","finishedAt"))group.put(key,cycle.get(key));
            group.put("sourceSampleAt",null);group.put("receivedAt",received);group.put("quality",quality);
            group.put("values",values);group.put("measurements",measurements);groups.put(field,group);
        }
        return groups;
    }
    public static void validate(String field,Object value) {
        if(!(value instanceof Map<?,?> group) || !group.keySet().equals(Set.of("cycleId","startedAt","finishedAt","sourceSampleAt","receivedAt","quality","values","measurements")))throw new IllegalArgumentException("网关逻辑点位结构无效");
        if(!(group.get("cycleId") instanceof String id) || id.isBlank() || !(group.get("quality") instanceof String)
                || group.get("sourceSampleAt")!=null)throw new IllegalArgumentException("网关批次或质量无效");
        for(String key:List.of("startedAt","finishedAt","receivedAt"))if(!(group.get(key) instanceof Number n) || n.longValue()<0)throw new IllegalArgumentException("网关接收时间无效");
        var expected=new HashSet<>(SensorPointCatalog.metrics(kind(field)));
        if(!(group.get("values") instanceof Map<?,?> values) || !values.keySet().equals(expected)
                || !(group.get("measurements") instanceof Map<?,?> samples) || !samples.keySet().equals(expected))throw new IllegalArgumentException("网关指标集合不完整");
        for(String metric:expected) {
            if(values.get(metric)!=null && !(values.get(metric) instanceof Number))throw new IllegalArgumentException("网关指标必须是数值或空值");
            if(!(samples.get(metric) instanceof Map<?,?> detail) || !(detail.get("quality") instanceof String))throw new IllegalArgumentException("网关指标质量缺失");
            if(!Objects.equals(values.get(metric),detail.get("value")))throw new IllegalArgumentException("网关指标值不一致");
            if(!"GOOD".equals(detail.get("quality")) && values.get(metric)!=null)throw new IllegalArgumentException("无效质量不能发布有效值");
        }
    }
    private SharedGatewayPoints() { }
}
