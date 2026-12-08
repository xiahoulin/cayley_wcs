package com.cayleywcs.task;

import com.cayleywcs.common.api.PageData;
import com.cayleywcs.common.api.PageSearch;
import com.cayleywcs.task.entity.TaskEntity;
import java.util.List;

public interface TaskService {
    String PROGRAM_RUN_SCOPE_PREFIX = "program:run:";

    PageData<TaskEntity> page(PageSearch pageSearch);

    TaskEntity getById(Long id);

    TaskEntity create(TaskEntity entity);

    TaskEntity createForCaller(TaskEntity entity, long caller, long tenant);

    TaskEntity createForProgramStep(TaskEntity entity, long caller, long tenant, String runId);

    List<TaskEntity> queryByNumbers(long tenant, long appId, long caller, List<String> numbers);
    List<TaskEntity> queryForCaller(long tenant, List<Long> apps, long caller, long since, int limit);

    /** 对账用：返回某应用 last_update_time >= sinceMillis 的任务（sinceMillis=0 即全量），按更新时间升序。 */
    List<TaskEntity> queryReconcile(Long appId, long sinceMillis, int limit);

    /** 对账用（越权收敛）：限定 appIds 集合；null=不限（appkey 关闭旁路），空集=无可见应用返回空。 */
    List<TaskEntity> queryReconcile(List<Long> appIds, long sinceMillis, int limit);

    /** 保存任务。返回 false = 乐观锁版本冲突（并发写赢了），调用方应丢弃本地状态重读。 */
    boolean save(TaskEntity entity);

}
