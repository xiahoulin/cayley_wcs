package com.cayleywcs.adapter.rm;

import com.cayleywcs.protocol.entity.ProtocolPointEntity;
import com.cayleywcs.common.exception.WcsException;
import com.cayleywcs.adapter.seer.SeerPointCatalog;
import java.util.*;
import java.math.BigDecimal;

public final class RmProtocolCatalog {
    public static String operation(List<ProtocolPointEntity> points){var operations=new HashSet<String>();for(var p:points)if(Long.valueOf(5).equals(p.getTemplate_version())&&p.getAddress()!=null&&p.getAddress().startsWith("rm:"))operations.add(p.getAddress().split("/",2)[0].substring(3));return operations.size()==1?operations.iterator().next():"";}
    public static List<ProtocolPointEntity> points(Long id,String op){var out=new ArrayList<ProtocolPointEntity>();
        if(op.equals("collect")){
            for(var f:SeerPointCatalog.FIELDS)out.add(point(id,op,f.name(),f.label(),f.type(),false,true));
            for(String field:List.of("jack_enable","jack_mode","jack_state","jack_height","jack_speed","jack_error_code","jack_emc","jack_isFull")){String type=Set.of("jack_enable","jack_mode","jack_emc","jack_isFull").contains(field)?"BOOL":"FLOAT64";out.add(point(id,op,"jack_"+field,"顶升 · "+field,type,false,true));}
            out.add(point(id,op,"rm_operation_state","RM设备作业状态","STRING",false,false));out.add(point(id,op,"rm_faults","RM实时故障","OBJECT",false,false));
            for(String raw:List.of("seer_location","seer_speed","seer_navigation")){var p=point(id,op,raw,"RM转发原始状态","STRING",false,false);p.setPoint_scope("internal");out.add(p);}
        } else if(op.equals("navigate")){out.add(point(id,op,"station","目标站点","STRING",true,false));out.add(point(id,op,"arrived","导航到位","BOOL",false,false));out.add(point(id,op,"target_id","目标站点","STRING",false,false));out.add(point(id,op,"current_station","当前站点","STRING",false,false));out.add(point(id,op,"is_stop","停稳","BOOL",false,false));out.add(point(id,op,"task_status","导航状态","INT32",false,false));}
        else if(op.equals("lift")){var p=point(id,op,"height","目标高度（0～0.06 m）","FLOAT64",true,false);p.setConstraints(Map.of("min",0,"max",0.06,"unit","m"));out.add(p);out.add(point(id,op,"reached","顶升到位","BOOL",false,false));out.add(point(id,op,"actual_height","实际高度","FLOAT64",false,false));out.add(point(id,op,"jack_state","机构状态","INT32",false,true));out.add(point(id,op,"jack_error_code","机构错误码","INT32",false,false));}
        else throw new WcsException(4223,"未注册的RM操作");
        if(!op.equals("collect")){out.add(point(id,op,"ret_code","设备返回码","INT32",false,false));out.add(point(id,op,"err_msg","设备返回消息","STRING",false,true));}
        for(int i=0;i<out.size();i++)out.get(i).setSort((long)i);return out;
    }
    private static ProtocolPointEntity point(Long id,String op,String field,String name,String type,boolean request,boolean nullable){var p=new ProtocolPointEntity();p.setProtocol_id(id);p.setField_name(field);p.setSymbol_name(name);p.setTemplate_code("agv");p.setTemplate_version(5L);p.setDirection(request?"request":"response");p.setOperation(request?"dispatch":"result");p.setPoint_scope("business");p.setLogical_type(type);p.setData_type(type);p.setAddress("rm:"+op+"/"+field);p.setRequired(true);p.setNullable(nullable);p.setScale(BigDecimal.ONE);p.setConstraints(type.equals("STRING")?Map.of("encoding","UTF-8","max_length",70000):type.startsWith("ARRAY")?Map.of("max_items",4096):Map.of());
        String unit=switch(field){
            case "jack_jack_height","height","actual_height" -> "m";
            case "jack_jack_speed" -> "mm/s";
            default -> SeerPointCatalog.field(field)==null?"":SeerPointCatalog.field(field).unit();
        };
        if(!unit.isBlank()){var rules=new LinkedHashMap<>(p.getConstraints());rules.put("unit",unit);p.setConstraints(rules);}
        return p;
    }
    public static void validate(List<ProtocolPointEntity> actual){var expected=points(null,operation(actual));if(expected.size()!=actual.size())throw new WcsException(4223,"RM独立协议点位不完整");for(var p:actual){var e=expected.stream().filter(v->v.getField_name().equals(p.getField_name())).findFirst().orElseThrow(()->new WcsException(4223,"未知RM字段"));if(!Objects.equals(p.getAddress(),e.getAddress())||!Objects.equals(p.getDirection(),e.getDirection())||!Objects.equals(p.getLogical_type(),e.getLogical_type())||!Objects.equals(p.getData_type(),e.getData_type())||!Objects.equals(p.getNullable(),e.getNullable())||!Objects.equals(p.getPoint_scope(),e.getPoint_scope()))throw new WcsException(4223,"RM点位映射不一致："+p.getField_name());}}
    /** Project vendor/RM diagnostics at the adapter boundary; declared values still undergo strict validation. */
    public static Map<String,Object> actionResponse(String operation,Map<String,Object> source){
        var raw=new LinkedHashMap<>(source);
        if(operation.equals("lift")&&raw.containsKey("height"))raw.put("actual_height",raw.remove("height"));
        if(!raw.containsKey("ret_code"))raw.put("ret_code",0);
        if(!raw.containsKey("err_msg"))raw.put("err_msg","");
        var result=new LinkedHashMap<String,Object>();
        for(var point:points(null,operation))if("business".equals(point.getPoint_scope())&&"response".equals(point.getDirection())&&raw.containsKey(point.getField_name()))
            result.put(point.getField_name(),raw.get(point.getField_name()));
        return result;
    }
    private RmProtocolCatalog(){}
}
