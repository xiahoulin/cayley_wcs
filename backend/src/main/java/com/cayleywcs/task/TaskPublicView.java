package com.cayleywcs.task;

import com.cayleywcs.task.entity.TaskEntity;
import java.util.LinkedHashMap;
import java.util.Map;

/** 开放调用只返回业务元数据、请求点位及持久化结果。 */
public final class TaskPublicView {
    private TaskPublicView() {}
    public static Map<String,Object> of(TaskEntity task) {
        Map<String,Object> value=new LinkedHashMap<>();
        value.put("id",task.getId()); value.put("task_no",task.getTask_no()); value.put("app_id",task.getApp_id());
        value.put("wms_ref",task.getWms_ref()); value.put("priority",task.getPriority()); value.put("status",task.getStatus());
        value.put("native_task_num",task.getNative_task_num());
        value.put("handshake_step",task.getHandshake_step()); value.put("error_code",task.getError_code());
        value.put("retry_count",task.getRetry_count()); value.put("max_retry",task.getMax_retry());
        value.put("create_time",task.getCreate_time()); value.put("last_update_time",task.getLast_update_time());
        value.put("dispatch_time",task.getDispatch_time()); value.put("finish_time",task.getFinish_time());
        value.put("payload",task.getPayload()); value.put("result",task.getResult());
        String effect=effect(task);
        value.put("physical_started",task.getPhysical_started()); value.put("effect",effect);
        if(Boolean.TRUE.equals(task.getEffect_scope_verified()) && !"UNKNOWN".equals(effect)){value.put("effectScope","WHOLE_TASK");value.put("effect_scope","WHOLE_TASK");}
        return value;
    }
    public static String effect(TaskEntity task) {
        if(task.getResult()!=null && "good".equals(task.getResult().get("quality")))return "COMPLETE";
        if(Boolean.FALSE.equals(task.getPhysical_started()) && task.getDispatch_time()==null && (task.getHandshake_step()==null || java.util.Set.of("CREATED","CHECKING","CANCELLED").contains(task.getHandshake_step())))return "NONE";
        return "UNKNOWN";
    }
}
