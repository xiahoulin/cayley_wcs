package com.cayleywcs.program;

import com.cayleywcs.common.exception.WcsException;
import com.cayleywcs.common.support.CryptoSupport;
import com.cayleywcs.common.support.ResourceLifecycleGuard;
import com.cayleywcs.task.TaskService;
import com.cayleywcs.task.entity.TaskEntity;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class OpenProgramRepository {
    public record Work(long tenant, long owner, String clientTaskNo, String mode, String runId,
                       String taskCode, Long taskVersion, Long deviceAppId, String requestKey, Long directTaskId) {}
    public record Command(String id, String runId, String action, long seq, String state,
                          String occurrenceId, String message) {}

    private static final RowMapper<Work> WORK = (rs,row)->new Work(
            rs.getLong("tenant_id"),rs.getLong("owner_app_id"),rs.getString("client_task_no"),rs.getString("mode"),
            rs.getString("run_id"),rs.getString("task_code"),rs.getObject("task_version",Long.class),
            rs.getObject("device_app_id",Long.class),rs.getString("request_key"),rs.getObject("direct_task_id",Long.class));

    @org.springframework.beans.factory.annotation.Autowired @org.springframework.context.annotation.Lazy private TaskPublicationService publications;
    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate named;
    private final ProgramRepository programs;
    private final TaskService tasks;
    private final ResourceLifecycleGuard lifecycle;

    public OpenProgramRepository(JdbcTemplate jdbc, ProgramRepository programs, TaskService tasks,ResourceLifecycleGuard lifecycle) {
        this.jdbc = jdbc;
        this.named = new NamedParameterJdbcTemplate(jdbc);
        this.programs = programs;
        this.tasks = tasks;
        this.lifecycle = lifecycle;
    }

    @Transactional
    public Work admit(Work work, String programId, Map<String,Object> snapshot, TaskEntity direct) {
        lifecycle.references();
        if (!jdbc.queryForList("""
                select 1 from wcs_retired_task_key where tenant_id=? and owner_app_id=? and kind='business' and key_digest=?
                """,work.tenant(),work.owner(),CryptoSupport.sha256Hex(work.clientTaskNo())).isEmpty())
            throw new WcsException(409,"该业务号已经用于已删除的任务，不能再次执行");
        if (programId != null) {
            var replay=find(work.tenant(),work.owner(),work.clientTaskNo(),null);
            if(replay!=null)return replay;
            // Serialize admission with a concurrent withdraw/replace and recheck the exact frozen version.
            if(jdbc.queryForList("select id from wcs_program where id=? and tenant_id=? for update",programId,work.tenant()).isEmpty()
                    || jdbc.queryForList("""
                    select 1 from wcs_program_task_publication where tenant_id=? and owner_app_id=? and program_id=?
                     and task_code=? and task_version=? and accepts_new
                    """,work.tenant(),work.owner(),programId,work.taskCode(),work.taskVersion()).isEmpty())
                throw new WcsException(409,"该任务版本已下架或删除，请刷新任务目录");
        }
        programs.lockExecutionApps(work.tenant(),snapshot,work.owner(),work.deviceAppId());
        if(programId!=null && snapshot.containsKey("admissionProtocolFingerprint")
                && !java.util.Objects.equals(snapshot.get("admissionProtocolFingerprint"),
                    publications.find(work.tenant(),work.owner(),work.taskCode(),work.taskVersion()).protocolFingerprint()))
            throw new WcsException(409,"作业受理期间点位已变更，请重新读取当前协议");
        // Runtime validates responses in memory. Do not archive protocol definitions or the request-time digest.
        var persisted=new java.util.LinkedHashMap<>(snapshot);persisted.remove("taskOutputs");persisted.remove("admissionProtocolFingerprint");
        programs.createRun(work.runId(), work.tenant(), programId, "open:" + work.runId(), persisted);
        int inserted = jdbc.update("""
                insert into wcs_open_work(tenant_id,owner_app_id,client_task_no,mode,run_id,task_code,
                    task_version,device_app_id,request_key)
                values(?,?,?,?,?,?,?,?,?) on conflict do nothing
                """, work.tenant(), work.owner(), work.clientTaskNo(), work.mode(), work.runId(), work.taskCode(),
                work.taskVersion(), work.deviceAppId(), work.requestKey());
        if (inserted == 0) jdbc.update("delete from wcs_program_run where id=?",work.runId());
        else if (direct != null) {
            TaskEntity saved = tasks.createForCaller(direct, work.owner(), work.tenant());
            jdbc.update("update wcs_open_work set direct_task_id=? where run_id=?", saved.getId(), work.runId());
        }
        return find(work.tenant(), work.owner(), work.clientTaskNo(), null);
    }

    public Work find(long tenant, long owner, String taskNo, String runId) {
        String key = runId != null ? "run_id" : "client_task_no";
        return jdbc.query("select * from wcs_open_work where tenant_id=? and owner_app_id=? and " + key + "=?",
                WORK,
                tenant, owner, runId == null ? taskNo : runId).stream().findFirst().orElse(null);
    }

    public List<Work> findPrograms(long tenant,long owner,List<String> taskNos) {
        if (taskNos.isEmpty())return List.of();
        return named.query("""
                select * from wcs_open_work where tenant_id=:tenant and owner_app_id=:owner
                  and mode='PROGRAM' and client_task_no in (:taskNos) order by client_task_no
                """,Map.of("tenant",tenant,"owner",owner,"taskNos",taskNos),WORK);
    }

    public String instanceId() {
        return jdbc.queryForObject("select instance_id from wcs_installation where id=1",String.class);
    }

    public List<String> active(long tenant, long owner, String code, String after, int limit) {
        return jdbc.queryForList("""
                select w.run_id from wcs_open_work w join wcs_program_run r on r.id=w.run_id
                where w.tenant_id=? and w.owner_app_id=? and w.mode='PROGRAM' and r.finished_at is null
                  and (cast(? as varchar) is null or w.task_code=?) and w.run_id>?
                order by w.run_id limit ?
                """, String.class, tenant, owner, code, code, after, limit);
    }

    public List<Long> historicalDirectIds(long tenant,long owner,String taskNo) {
        return jdbc.queryForList("""
                select t.id from wcs_task t where t.tenant_id=? and t.caller_app_id=? and t.task_no=? and t.is_valid
                  and (t.idempotency_scope is null or t.idempotency_scope not like 'program:%')
                  and not exists(select 1 from wcs_open_work w where w.direct_task_id=t.id)
                order by t.id limit 2
                """,Long.class,tenant,owner,taskNo);
    }

    public void claimMovement(Work work, long device, String segment) {
        int inserted = jdbc.update("""
                insert into wcs_open_movement(run_id,segment_id,device_app_id)
                values(?,?,?) on conflict do nothing
                """, work.runId(), segment, device);
        if (inserted != 1)
            throw new ProgramProtocolExecutor.Failure("DUPLICATE_MOVEMENT", "engine", "同一搬运段已取得启动权");
    }

    public Command command(Work work, String id) {
        return jdbc.query("""
                select * from wcs_open_control where tenant_id=? and owner_app_id=? and command_id=?
                """, (rs, row) -> new Command(rs.getString("command_id"), rs.getString("run_id"),
                rs.getString("action"), rs.getLong("command_seq"), rs.getString("state"),
                rs.getString("occurrence_id"), rs.getString("message")), work.tenant(), work.owner(), id)
                .stream().findFirst().orElse(null);
    }

    @Transactional
    public Command acceptCommand(Work work, String id, String action, long version, String state, String occurrence) {
        Long current = jdbc.query("select control_version from wcs_program_run where id=? and finished_at is null for update",
                rs -> rs.next()?rs.getLong(1):null, work.runId());
        if (current == null || current != version) throw new WcsException(409, "控制版本已变化");
        int inserted = jdbc.update("""
                insert into wcs_open_control(tenant_id,owner_app_id,command_id,run_id,command_seq,action,state,occurrence_id,updated_at)
                values(?,?,?,?,?,?,?,?,?) on conflict do nothing
                """, work.tenant(), work.owner(), id, work.runId(), version + 1, action, state, occurrence, System.currentTimeMillis());
        if (inserted != 1) throw new WcsException(409, "命令号已经使用");
        jdbc.update("update wcs_program_run set control_version=control_version+1,state_version=state_version+1 where id=?", work.runId());
        return command(work, id);
    }

    @Transactional
    public Command stopRecovered(Work work,String id,long version){
        var receipt=acceptCommand(work,id,"stop",version,"ACCEPTED",null);
        resolveCommand(work,id,"LOGICAL_STOP_ONLY","原执行者已离线，已记录停止流程；设备停稳仍需核对");
        programs.stopRecovered(work.runId());
        return command(work,receipt.id());
    }

    @Transactional
    public void resolveCommand(Work work, String id, String state, String message) {
        long now=System.currentTimeMillis();
        jdbc.update("""
                update wcs_open_control set state=?, message=?,updated_at=?
                where tenant_id=? and owner_app_id=? and command_id=? and run_id=?
                """, state, message, now, work.tenant(), work.owner(), id, work.runId());
        jdbc.update("update wcs_program_run set state_version=state_version+1,updated_at=? where id=?",now,work.runId());
    }

    public List<Map<String,Object>> pendingCommands(String runId) {
        return jdbc.queryForList("""
                select command_id as "commandId",action,state as "commandStatus",command_seq as "commandSeq",occurrence_id as "occurrenceId"
                from wcs_open_control where run_id=? and state in ('PENDING_BOUNDARY','ACCEPTED') order by command_seq
                """, runId);
    }
}
