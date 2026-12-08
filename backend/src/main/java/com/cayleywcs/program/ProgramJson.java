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
        var list=nodes(definition.get("nodes"));
        var root=taskRoot(definition);
        if(root!=null) {
            if(list.size()!=1 || root.containsKey("branches"))throw new WcsException(4223,"工程只能有一个 TASK 根节点");
            validateTaskRoot(root);
            String id=text(root,"id");
            if(encode(Map.of("nodes", executableNodes(definition))).length()>262144)throw new WcsException(4223,"程序定义超过256KiB");
            if(encode(rootFields(root)).length()>16384)throw new WcsException(4223,"TASK 设置超过16KiB");
            var ids=new HashSet<String>();
            walk(executableNodes(definition),0,ids,false);
            if(ids.contains(id))throw new WcsException(4223,"TASK 根节点 ID 与子步骤重复");
        } else {
            if(encode(definition).length()>262144)throw new WcsException(4223,"程序定义超过256KiB");
            walk(list,0,new HashSet<>(),false);
        }
    }
    private static void validateTaskRoot(Map<String,Object> root) {
        if(!text(root,"id").matches("[A-Za-z0-9_-]{1,64}"))throw new WcsException(4223,"TASK 根节点 ID 无效");
        if(root.containsKey("protocolRevision"))throw new WcsException(409,"旧工程仍含协议快照，请重新打开当前工程并选择协议");
        for(String field:List.of("ownerAppId","protocolAppId","protocolId")) {
            if(root.get(field)!=null && number(root.get(field))<1)throw new WcsException(4223,"TASK 引用必须为正整数: "+field);
        }
        if(root.get("protocolMode")!=null && !Set.of("stacker","task").contains(root.get("protocolMode")))
            throw new WcsException(4223,"TASK 协议类型无效");
        for(String field:List.of("inputMappings","outputMappings")) {
            for(var entry:object(root.get(field)).entrySet()) {
                name(entry.getKey());
                String destination=Objects.toString(entry.getValue(),"");
                if(!destination.startsWith("task."))throw new WcsException(4223,"TASK 点位须映射到本次运行变量");
                name(destination.substring(5));
            }
        }
    }
    public static Map<String,Object> taskRoot(Map<String,Object> definition) {
        var list=nodes(definition.get("nodes"));
        return !list.isEmpty() && "TASK".equals(list.getFirst().get("type")) ? list.getFirst() : null;
    }
    public static Map<String,Object> rootFields(Map<String,Object> root) {
        var fields=new TreeMap<>(root);
        fields.remove("children");
        return fields;
    }
    public static List<Map<String,Object>> executableNodes(Map<String,Object> definition) {
        var root=taskRoot(definition);
        return root==null ? nodes(definition.get("nodes")) : nodes(root.get("children"));
    }
    public static Map<String,Object> withTaskRoot(Map<String,Object> definition) {
        validate(definition);
        var existingRoot=taskRoot(definition);
        if(existingRoot!=null) {
            if(!existingRoot.containsKey("deviceAppId"))return definition;
            var task=new LinkedHashMap<>(existingRoot);
            task.remove("deviceAppId");
            var normalized=new LinkedHashMap<>(definition);
            normalized.put("nodes",List.of(task));
            return normalized;
        }
        var existing=new HashSet<String>();
        for(var child:flatten(definition))existing.add(text(child,"id"));
        String id="task-root";
        for(int i=2;existing.contains(id);i++)id="task-root-"+i;
        var root=new LinkedHashMap<String,Object>();
        root.put("id",id);
        root.put("type","TASK");
        root.put("label","任务");
        root.put("children",nodes(definition.get("nodes")));
        var rooted=new LinkedHashMap<>(definition);
        rooted.put("nodes",List.of(root));
        return rooted;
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
                if(n.containsKey("revisionId"))throw new WcsException(409,"工程含旧式设备协议引用，请从已迁移工程重新导出");
                if(number(n.get("appId"))<1 || number(n.get("protocolId"))<1)throw new WcsException(4223,"请选择应用协议");
                if(!Set.of("execute","read").contains(text(n,"operation")))throw new WcsException(4223,"请选择协议执行/读取");
                if(n.get("timeoutMs")!=null){
                    Object v=n.get("timeoutMs");
                    try{if(!(v instanceof Number))throw new NumberFormatException();com.cayleywcs.adapter.ProtocolTimeout.check(new java.math.BigDecimal(v.toString()).intValueExact());}
                    catch(ArithmeticException | NumberFormatException e){throw new WcsException(4223,"协议超时必须为100..3600000范围内的整数毫秒");}
                }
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
