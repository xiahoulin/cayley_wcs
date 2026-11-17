package com.cayleywcs.program;

import java.util.*;

/** Node results combine a small native acknowledgement with explicitly sourced completion evidence. */
public final class ProgramProtocolSchema {
    public static final List<Map<String,Object>> SEER_NAVIGATION_OUTPUTS=List.of(
        field("ret_code","INT32","3051 下发回执","13051.ret_code：受理成功为0；拒绝时任务返回原生错误码"),
        field("err_msg","STRING","3051 下发回执","13051.err_msg：设备原始消息；缺省时为空字符串"),
        field("arrived","BOOL","WCS 到站结果","WCS 综合判定：只在本次导航到站并停稳后返回true"),
        field("task_status","INT32","WCS 到站结果","11020.task_status：成功完成时为4"),
        field("target_id","STRING","WCS 到站结果","11020.target_id：已核对的本次目标站点"),
        field("current_station","STRING","WCS 到站结果","11004.current_station：已核对的当前站点"),
        field("is_stop","BOOL","WCS 到站结果","11005.is_stop，且vx/vy/w均在停稳阈值内"));
    public static Set<String> navigationOutputNames(){return SEER_NAVIGATION_OUTPUTS.stream().map(p->p.get("field_name").toString()).collect(java.util.stream.Collectors.toSet());}
    public static List<Map<String,Object>> navigationCompletion(){return SEER_NAVIGATION_OUTPUTS.subList(2,7);}
    public static Set<String> completionNames(){return navigationCompletion().stream().map(p->p.get("field_name").toString()).collect(java.util.stream.Collectors.toSet());}
    private static Map<String,Object> field(String name,String type,String group,String description){return Map.of("field_name",name,"logical_type",type,"required",true,"group",group,"description",description);}
    private ProgramProtocolSchema() { }
}
