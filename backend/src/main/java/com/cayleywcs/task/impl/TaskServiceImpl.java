package com.cayleywcs.task.impl;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.cayleywcs.application.ApplicationService;
import com.cayleywcs.application.entity.ApplicationEntity;
import com.cayleywcs.common.api.PageData;
import com.cayleywcs.common.api.PageSearch;
import com.cayleywcs.common.api.PageSupport;
import com.cayleywcs.common.exception.ErrorCode;
import com.cayleywcs.common.exception.WcsException;
import com.cayleywcs.common.support.Audits;
import com.cayleywcs.common.support.ReconcileSupport;
import com.cayleywcs.system.CurrentUserProvider;
import com.cayleywcs.task.HandshakeStep;
import com.cayleywcs.task.TaskService;
import com.cayleywcs.task.TaskStatus;
import com.cayleywcs.task.entity.TaskEntity;
import com.cayleywcs.task.mapper.TaskMapper;

import java.util.List;
import java.util.Objects;
import com.cayleywcs.task.TaskExecutionService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Isolation;

@Service
public class TaskServiceImpl implements TaskService {
    @org.springframework.beans.factory.annotation.Autowired private com.cayleywcs.common.support.ResourceLifecycleGuard lifecycle;
    private final TaskMapper taskMapper;
    private final CurrentUserProvider currentUserProvider;
    private final ApplicationService applicationService;

    private TaskExecutionService execution;

    @Autowired
    void setExecution(TaskExecutionService execution) { this.execution = execution; }

    public TaskServiceImpl(TaskMapper taskMapper, CurrentUserProvider currentUserProvider,
                           ApplicationService applicationService) {
        this.taskMapper = taskMapper;
        this.currentUserProvider = currentUserProvider;
        this.applicationService = applicationService;

    }

    @Override
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public PageData<TaskEntity> page(PageSearch pageSearch) {
        return PageSupport.database(pageSearch,
                () -> taskMapper.selectCount(visibleQuery()),
                window -> taskMapper.selectList(visibleQuery()
                        .orderByDesc("\"id\"")
                        .last("limit " + window.size() + " offset " + window.offset())));
    }

    @Override
    public TaskEntity getById(Long id) {
        TaskEntity t = taskMapper.selectById(id);
        if (t == null || !Boolean.TRUE.equals(t.getIs_valid())) {
            throw new WcsException(ErrorCode.NOT_FOUND, "task not found: " + id);
        }
        requireVisible(t);
        return t;
    }

    private QueryWrapper<TaskEntity> visibleQuery() {
        var query=new QueryWrapper<TaskEntity>().eq("\"is_valid\"",true);
        var user=currentUserProvider.systemUser();
        if (!(Long.valueOf(0).equals(user.userId()) && "system".equals(user.userRole()))) query.eq("\"tenant_id\"",user.tenantId());
        return query;
    }
    private void requireVisible(TaskEntity task) {
        var user=currentUserProvider.systemUser();
        if (!(Long.valueOf(0).equals(user.userId()) && "system".equals(user.userRole())) && !Objects.equals(user.tenantId(),task.getTenant_id()))
            throw new WcsException(ErrorCode.NOT_FOUND,"任务不存在或不可访问");
    }

    @Override
    @Transactional
    public TaskEntity create(TaskEntity entity) {
        return createInvocation(entity, 0L, currentUserProvider.systemUser());
    }

    @Override
    @Transactional
    public TaskEntity createForCaller(TaskEntity entity, long caller, long tenant) {
        entity.setIdempotency_scope("application:" + caller);
        return createApplicationInvocation(entity,caller,tenant);
    }

    @Override
    @Transactional
    public TaskEntity createForProgramStep(TaskEntity entity,long caller,long tenant,String runId) {
        entity.setIdempotency_scope(PROGRAM_RUN_SCOPE_PREFIX + runId);
        return createApplicationInvocation(entity,caller,tenant);
    }

    private TaskEntity createApplicationInvocation(TaskEntity entity,long caller,long tenant) {
        return createInvocation(entity, caller,
                new com.cayleywcs.auth.JwtUser(caller, "app:" + caller, "WCS 应用", "application", tenant, null));
    }

    private TaskEntity createInvocation(TaskEntity entity, long caller, com.cayleywcs.auth.JwtUser principal) {
        if(lifecycle!=null) lifecycle.references();
        // 新记录仅由程序协议桥建立；历史链归属不得带入新的协议调用。
        entity.setChain_id(null);
        entity.setSeq_no(null);
        applyDefaults(entity);
        Audits.fillCreate(entity, principal);
        if (execution != null) execution.initialize(entity, caller);
        taskMapper.insert(entity);
        return entity;
    }

    @Override
    public List<TaskEntity> queryByNumbers(long tenant, long appId, long caller, List<String> numbers) {
        return taskMapper.selectList(new QueryWrapper<TaskEntity>()
                .eq("is_valid", true).eq("tenant_id", tenant).eq("app_id", appId)
                .eq("caller_app_id", caller).in("task_no", numbers).orderByAsc("id"));
    }

    @Override
    public List<TaskEntity> queryForCaller(long tenant,List<Long> apps,long caller,long since,int limit) {
        if(apps.isEmpty())return List.of();
        var query=new QueryWrapper<TaskEntity>().eq("is_valid",true).eq("tenant_id",tenant).in("app_id",apps)
                .apply("not exists (select 1 from wcs_open_work w where w.direct_task_id=wcs_task.id and w.owner_app_id<>{0})",caller)
                .apply("(idempotency_scope is null or idempotency_scope not like 'program:%')");
        return reconcileQuery(query,since,limit);
    }

    @Override
    public List<TaskEntity> queryReconcile(Long appId, long sinceMillis, int limit) {
        QueryWrapper<TaskEntity> wrapper = new QueryWrapper<TaskEntity>().eq("\"is_valid\"", true);
        if (appId != null) {
            wrapper.eq("\"app_id\"", appId);
        }
        return reconcileQuery(wrapper, sinceMillis, limit);
    }

    @Override
    public List<TaskEntity> queryReconcile(List<Long> appIds, long sinceMillis, int limit) {
        if (appIds != null && appIds.isEmpty()) {
            return List.of(); // 无可见应用
        }
        QueryWrapper<TaskEntity> wrapper = new QueryWrapper<TaskEntity>().eq("\"is_valid\"", true);
        if (appIds != null) {
            wrapper.in("\"app_id\"", appIds);
        }
        return reconcileQuery(wrapper, sinceMillis, limit);
    }

    private List<TaskEntity> reconcileQuery(QueryWrapper<TaskEntity> wrapper, long sinceMillis, int limit) {
        if (sinceMillis > 0) {
            wrapper.ge("\"last_update_time\"", ReconcileSupport.toLocalDateTime(sinceMillis));
        }
        wrapper.orderByAsc("\"last_update_time\"").orderByAsc("\"id\"")
                .last("limit " + ReconcileSupport.clampLimit(limit));
        return taskMapper.selectList(wrapper);
    }

    @Override
    @Transactional
    public boolean save(TaskEntity entity) {
        Audits.touch(entity);
        return taskMapper.updateById(entity) == 1;
    }

    private static void applyDefaults(TaskEntity t) {
        if (t.getStatus() == null || t.getStatus().isBlank()) {
            t.setStatus(TaskStatus.PENDING);
        }
        if (t.getHandshake_step() == null || t.getHandshake_step().isBlank()) {
            t.setHandshake_step(HandshakeStep.CREATED.name());
        }
        if (t.getPriority() == null) {
            t.setPriority(0L);
        }
        if (t.getError_code() == null) {
            t.setError_code(0L);
        }
        if (t.getRetry_count()==null) t.setRetry_count(0L);
        if (t.getMax_retry()==null) t.setMax_retry(0L);
        if (t.getVersion()==null) t.setVersion(0L);
        if (t.getPhysical_started()==null) t.setPhysical_started(false);
    }
}
