package com.cayleywcs.program;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.cayleywcs.common.exception.WcsException;
import java.util.*;

public final class ProgramJson {
    private static final ObjectMapper JSON = new ObjectMapper();
    private ProgramJson() { }
    public static String encode(Object value) {
        try { return JSON.writeValueAsString(value); }
        catch (Exception e) { throw new WcsException(4223,"数据不可序列化"); }
    }
    @SuppressWarnings("unchecked") public static Map<String,Object> object(Object value) {
        if (value instanceof Map<?,?> m) return (Map<String,Object>)m;
        if (value == null) return new LinkedHashMap<>();
        try { return JSON.readValue(value.toString(), Map.class); }
        catch (Exception e) { throw new WcsException(4223,"需要JSON对象"); }
    }
    public static Object parse(String value) {
        try { return JSON.readValue(value,Object.class); } catch (Exception e) { throw new WcsException(4223,"JSON格式错误"); }
    }
    public static long number(Object value) { try { return Long.parseLong(String.valueOf(value)); } catch(Exception e) { throw new WcsException(4223,"需要整数"); } }
    public static String text(Map<String,Object> m,String name) { return Objects.toString(m.get(name),""); }
    public static void name(String value) {
        if(value==null || !value.matches("[A-Za-z_][A-Za-z0-9_]{0,63}") || Set.of("__proto__","constructor","prototype").contains(value))
            throw new WcsException(4223,"参数名无效: "+value);
    }
    @SuppressWarnings("unchecked") public static List<Map<String,Object>> nodes(Object value) {
        if (!(value instanceof List<?> list)) throw new WcsException(4223,"nodes/children必须为数组");
        for(Object o:list) if(!(o instanceof Map<?,?>))throw new WcsException(4223,"节点必须为对象");
        return (List<Map<String,Object>>)value;
    }
    public static void validate(Map<String,Object> definition) {
        if(encode(definition).length()>262144)throw new WcsException(4223,"程序定义超过256KiB");
        walk(nodes(definition.get("nodes")),0,new HashSet<>(),false);
    }
    private static void walk(List<Map<String,Object>> nodes,int depth,Set<String> ids,boolean branch) {
        if(depth>32)throw new WcsException(4223,"节点嵌套超过32层");
        boolean sawElse=false;
        for(var n:nodes) {
            String id=text(n,"id"),type=text(n,"type");
            if(!id.matches("[A-Za-z0-9_-]{1,64}") || !ids.add(id) || ids.size()>1000)throw new WcsException(4223,"节点ID重复/无效或超过1000个节点");
            if(branch) {
                if(sawElse || !Set.of("ELSEIF","ELSE").contains(type))throw new WcsException(4223,"ELSEIF/ELSE顺序错误");
                sawElse=type.equals("ELSE");
            } else if(!Set.of("PROGRAM","BLOCK","PROTOCOL","SET","IF","WHILE","WAIT","REPEAT","CALL","SCRIPT").contains(type))throw new WcsException(4223,"不支持节点类型: "+type);
            if(Set.of("IF","ELSEIF","WHILE").contains(type) && text(n,"condition").isBlank())throw new WcsException(4223,"条件必填");
            if(type.equals("REPEAT")) {
                String mode=text(n,"repeatMode");
                if(mode.isBlank()) {if(text(n,"condition").isBlank())throw new WcsException(4223,"请选择重复方式");}
                else {
                    if(!Set.of("forever","count").contains(mode))throw new WcsException(4223,"重复方式无效");
                    if(!text(n,"condition").isBlank())throw new WcsException(4223,"重复方式不能与旧UNTIL条件混用");
                    if(mode.equals("count") && (!(n.get("repeatCount") instanceof Number) || number(n.get("repeatCount"))<1 || number(n.get("repeatCount"))>1000000))
                        throw new WcsException(4223,"重复次数必须是1～1000000的整数");
                }
            }
            if(type.equals("SET")) { target(text(n,"target")); if(!n.containsKey("value"))throw new WcsException(4223,"SET值必填"); }
            if(type.equals("SCRIPT") && text(n,"script").length()>32768)throw new WcsException(4223,"JS块超过32KiB");
            if((Set.of("SET","WAIT","PROTOCOL").contains(type) || (type.equals("CALL") && !text(n,"programId").isBlank()))
                    && n.containsKey("children") && !nodes(n.get("children")).isEmpty())throw new WcsException(4223,"该节点不能包含被忽略的子节点");
            if(type.equals("PROTOCOL")) {
                if(number(n.get("appId"))<1 || number(n.get("revisionId"))<1)throw new WcsException(4223,"请选择应用协议");
                if(!Set.of("execute","read").contains(text(n,"operation")))throw new WcsException(4223,"请选择协议执行/读取");
                long timeout=number(n.getOrDefault("timeoutMs",60000));
                if(timeout<100 || timeout>3600000)throw new WcsException(4223,"协议超时必须在100..3600000ms");
                if(n.containsKey("navigationTimeoutMs") && (!(n.get("navigationTimeoutMs") instanceof Number)
                        || number(n.get("navigationTimeoutMs"))<0 || number(n.get("navigationTimeoutMs"))>86400000))
                    throw new WcsException(4223,"到站等待上限必须是0..86400000毫秒的整数，0表示持续等待");
            }
            if(type.equals("WAIT")) {
                long time=number(n.getOrDefault(text(n,"condition").isBlank()?"durationMs":"timeoutMs",0));
                if(time<0 || time>86400000 || (!text(n,"condition").isBlank() && time==0))throw new WcsException(4223,"WAIT时间无效，条件等待必须设置超时");
            }
            for(Object target:object(n.get("outputs")).values())target(String.valueOf(target));
            for(Object target:object(n.get("completionOutputs")).values())target(String.valueOf(target));
            if(!type.equals("PROTOCOL") && !object(n.get("completionOutputs")).isEmpty())throw new WcsException(4223,"仅协议节点可映射完成信息");
            if(n.containsKey("resultSources")) {
                if(!type.equals("BLOCK") || !(n.get("resultSources") instanceof List<?> sources) || sources.isEmpty() || sources.size()>8
                        || !(n.get("resultFields") instanceof List<?> fields) || fields.size()>256)throw new WcsException(4223,"聚合读取定义无效");
                var children=nodes(n.get("children"));
                for(Object source:sources)if(children.stream().noneMatch(c->"PROTOCOL".equals(c.get("type")) && source.equals(c.get("id"))))throw new WcsException(4223,"聚合来源须为直接协议子节点");
                for(Object field:fields)if(!(field instanceof String f) || !f.matches("[A-Za-z_][A-Za-z0-9_]{0,127}") || Set.of("__proto__","prototype","constructor").contains(f))throw new WcsException(4223,"聚合字段无效");
            }
            if(n.containsKey("children"))walk(nodes(n.get("children")),depth+1,ids,false);
            if(n.containsKey("branches")) { if(!type.equals("IF"))throw new WcsException(4223,"仅IF可拥有条件分支");walk(nodes(n.get("branches")),depth+1,ids,true); }
        }
    }
    private static void target(String target) {
        var parts=target.split("\\.",-1);if(parts.length!=2 || !Set.of("task","system").contains(parts[0]))throw new WcsException(4223,"参数目标为task.name或system.name");name(parts[1]);
    }
    public static List<Map<String,Object>> flatten(Map<String,Object> definition) { var out=new ArrayList<Map<String,Object>>(); flatten(nodes(definition.get("nodes")),out);return out; }
    private static void flatten(List<Map<String,Object>> list,List<Map<String,Object>> out) { for(var n:list) { out.add(n);for(String key:List.of("children","branches"))if(n.containsKey(key))flatten(nodes(n.get(key)),out); } }
}
