package com.cayleywcs.adapter.seer;

import com.cayleywcs.common.exception.WcsException;
import com.cayleywcs.protocol.entity.ProtocolPointEntity;
import java.math.BigDecimal;
import java.util.*;

/** Version 4 is one immutable wire function per protocol. Monitoring composes queries at runtime. */
public final class SeerFunctionCatalog {
    public static final List<Integer> APIS=List.of(3051,1020,1004,1005,1050);
    public static final List<Integer> QUERIES=List.of(1020,1004,1005,1050);
    public static String name(int api){return switch(api){case 3051->"站点导航";case 1020->"导航状态查询";case 1004->"定位查询";case 1005->"速度查询";case 1050->"实时故障查询";default->throw new WcsException(4223,"未支持的仙工功能号");};}
    public static int api(List<ProtocolPointEntity> points) {
        if(points.isEmpty() || points.stream().anyMatch(p->!Long.valueOf(4).equals(p.getTemplate_version())))return 0;
        var apis=new HashSet<Integer>();
        for(var p:points)try {apis.add(Integer.parseInt(p.getAddress().split(":",2)[0]));}catch(RuntimeException ex){return 0;}
        return apis.size()==1 && APIS.contains(apis.iterator().next())?apis.iterator().next():0;
    }
    public static List<ProtocolPointEntity> points(Long protocol,int api) {
        name(api);var result=new ArrayList<ProtocolPointEntity>();
        if(api==3051) {
            var input=field(protocol,"nav_station","目标站点","STRING","3051:/id",false);
            input.setDirection("request");input.setOperation("dispatch");
            input.setConstraints(Map.of("encoding","UTF-8","min_length",1,"max_length",128));result.add(input);
            var source=field(protocol,"source_id","起始站点（自动定位）","STRING","3051:/source_id",false);
            source.setDirection("request");source.setPoint_scope("internal");source.setOperation("driver");
            source.setDescription("从下发前 1004 当前站点生成，非站点位置使用 SELF_POSITION");
            source.setConstraints(input.getConstraints());result.add(source);
        } else if(api==1050) {
            var raw=field(protocol,"seer_faults","实时故障反馈","STRING","1050",false);
            raw.setPoint_scope("internal");raw.setOperation("driver");raw.setDescription("1050原生故障报文；故障名称与处理方法由应用故障码维护提供");result.add(raw);
        } else {
            for(var p:SeerPointCatalog.points(protocol))if(p.getAddress().equals(String.valueOf(api)) || p.getAddress().startsWith(api+":")) {
                p.setTemplate_version(4L);result.add(p);
            }
        }
        result.add(field(protocol,"ret_code","原生返回码","INT32",api+":/ret_code",api!=3051));
        result.add(field(protocol,"err_msg","原生返回消息","STRING",api+":/err_msg",true));
        for(int i=0;i<result.size();i++)result.get(i).setSort((long)i);
        return result;
    }
    private static ProtocolPointEntity field(Long protocol,String field,String label,String type,String address,boolean nullable) {
        var p=new ProtocolPointEntity();p.setProtocol_id(protocol);p.setField_name(field);p.setSymbol_name(label);
        p.setTemplate_code("agv");p.setTemplate_version(4L);p.setAddress(address);p.setData_type(type);p.setLogical_type(type);
        p.setDirection("response");p.setOperation("result");p.setPoint_scope("business");p.setRequired(true);p.setNullable(nullable);
        p.setScale(BigDecimal.ONE);p.setConstraints(type.equals("STRING")?Map.of("encoding","UTF-8","max_length",70000):Map.of());
        p.setDescription("仙工原生功能字段，功能号 "+address.split(":")[0]);return p;
    }
    public static void validate(List<ProtocolPointEntity> points) {
        int api=api(points);if(api==0)throw new WcsException(4223,"仙工独立协议只能包含一个功能号，不能混入其他状态或导航点位");
        var expected=points(null,api);
        if(expected.size()!=points.size())throw new WcsException(4223,"仙工功能 "+api+" 点位不完整");
        for(var p:points) {
            var e=expected.stream().filter(v->v.getField_name().equals(p.getField_name())).findFirst().orElseThrow(()->new WcsException(4223,"功能内含未定义字段"));
            if(!Objects.equals(e.getAddress(),p.getAddress()) || !Objects.equals(e.getLogical_type(),p.getLogical_type())
                    || !Objects.equals(e.getData_type(),p.getData_type()) || !Objects.equals(e.getDirection(),p.getDirection())
                    || !Objects.equals(e.getPoint_scope(),p.getPoint_scope()) || !Objects.equals(e.getNullable(),p.getNullable())
                    || !Objects.equals(e.getRequired(),p.getRequired()))throw new WcsException(4223,"独立功能点位映射不一致: "+p.getField_name());
        }
    }
    public static boolean monitorField(ProtocolPointEntity p){return SeerPointCatalog.field(p.getField_name())!=null || SeerTcpAdapter.FIELDS.containsKey(p.getField_name());}
    private SeerFunctionCatalog() { }
}
