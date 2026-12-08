package com.cayleywcs.program.impl;

import com.cayleywcs.program.*;

import com.cayleywcs.common.api.PageData;
import com.cayleywcs.common.exception.WcsException;
import com.cayleywcs.common.support.ResourceLifecycleGuard;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import static com.cayleywcs.program.ProgramJson.*;

/** Admin's saved TASK projects, including drafts and withdrawn releases. */
@Service
public class TaskManagementServiceImpl implements TaskManagementService {
    private static final String ROW_SQL="""
            select p.id,p.name,p.version,p.updated_at,p.definition,
              (select count(*) from wcs_program_task_publication v where v.tenant_id=p.tenant_id and v.program_id=p.id) release_count,
              (select max(v.task_version) from wcs_program_task_publication v where v.tenant_id=p.tenant_id and v.program_id=p.id and v.accepts_new) active_version
              from wcs_program p where p.tenant_id=?
            """;
    private final JdbcTemplate jdbc;
    private final ProgramProjectService projects;
    private final ProgramRepository repository;
    private final TaskPublicationService publications;
    private final TaskProtocolNames protocolNames;
    private final ResourceLifecycleGuard lifecycle;

    public TaskManagementServiceImpl(JdbcTemplate jdbc,ProgramProjectService projects,ProgramRepository repository,
            TaskPublicationService publications,TaskProtocolNames protocolNames,ResourceLifecycleGuard lifecycle) {
        this.jdbc=jdbc;this.projects=projects;this.repository=repository;this.publications=publications;
        this.protocolNames=protocolNames;this.lifecycle=lifecycle;
    }

    public PageData<Row> list(long tenant) {
        var names=protocolNames.forTenant(tenant);
        var apps=new HashMap<Long,Map<String,Object>>();
        for(var app:jdbc.queryForList("select id,app_name,app_code from wcs_application where tenant_id=? and direction='upstream'",tenant))
            apps.put(number(app.get("id")),app);
        var rows=jdbc.queryForList(ROW_SQL+" order by p.updated_at desc,p.name,p.id",tenant).stream().map(p->{
            var root=taskRoot(object(p.get("definition")));
            if(root==null)root=Map.of(); // legacy programs gain their TASK root the next time they are saved
            Long owner=root.get("ownerAppId")==null?null:number(root.get("ownerAppId"));
            var app=apps.getOrDefault(owner,Map.of());
            var protocol=names.resolve(root);
            String name=text(root,"taskName");
            Long version=p.get("active_version")==null?null:number(p.get("active_version"));
            return new Row(text(p,"id"),text(p,"name"),name.isBlank()?text(p,"name"):name,text(root,"taskCode"),owner,
                    text(app,"app_name"),text(app,"app_code"),protocol.name(),protocol.label(),
                    version!=null,version,number(p.get("release_count"))>0,token(p));
        }).toList();
        return new PageData<>(rows,rows.size());
    }

    private static String token(Map<String,Object> row) {
        return text(row,"id")+"/"+text(row,"version")+"/"+text(row,"updated_at")+"/"+text(row,"release_count")+"/"+text(row,"active_version");
    }
    private void verifyVersion(long tenant,String id,String expected) {
        if(jdbc.queryForList("select id from wcs_program where tenant_id=? and id=? for update",tenant,id).isEmpty())
            throw new WcsException(404,"程序不存在");
        if(!token(jdbc.queryForMap(ROW_SQL+" and p.id=?",tenant,id)).equals(expected))
            throw new WcsException(409,"任务或发布状态已更新，请刷新列表后重试");
    }
    public TaskPublicationService.Publication publish(long tenant,String id,String expected) {
        synchronized(projects) {return lifecycle.referenceWrite(()->{verifyVersion(tenant,id,expected);return publications.publish(tenant,id);});}
    }
    public void withdraw(long tenant,String id,String expected) {
        synchronized(projects) {lifecycle.referenceWrite(()->{verifyVersion(tenant,id,expected);publications.withdraw(tenant,id);return null;});}
    }

    public void delete(long tenant,String id,String expected) {
        synchronized(projects) {lifecycle.deletion(()->{
            verifyVersion(tenant,id,expected);
            var row=repository.program(id,tenant);
            protectOtherProjects(tenant,id);
            assertRunsCanBeDeleted(tenant,id);
            // Verify and remove the two server-owned files while their definition and parameters still exist.
            projects.deleteGeneratedFiles(tenant,row);
            forgetRuns(tenant,id);
            jdbc.update("delete from wcs_program_parameter where tenant_id=? and scope_id=?",tenant,id);
            jdbc.update("delete from wcs_program_task_publication where tenant_id=? and program_id=?",tenant,id);
            jdbc.update("delete from wcs_program where tenant_id=? and id=?",tenant,id);
            return null;
        });}
    }

    private void protectOtherProjects(long tenant,String id) {
        for(var p:jdbc.queryForList("select name,definition from wcs_program where tenant_id=? and id<>?",tenant,id))
            if(flatten(object(p.get("definition"))).stream().anyMatch(n->"CALL".equals(n.get("type"))&&id.equals(n.get("programId"))))
                throw new WcsException(409,"工程「"+text(p,"name")+"」仍调用此任务，请先移除子程序引用");
        for(var p:jdbc.queryForList("""
                select name,snapshot from wcs_program_task_publication where tenant_id=? and program_id<>? and accepts_new
                """,tenant,id))
            if(object(object(p.get("snapshot")).get("programs")).containsKey(id))
                throw new WcsException(409,"已发布任务「"+text(p,"name")+"」仍调用此任务，请先下架或重新发布引用方");
        for(var r:jdbc.queryForList("select snapshot from wcs_program_run where tenant_id=? and program_id<>? and finished_at is null",tenant,id))
            if(object(object(r.get("snapshot")).get("programs")).containsKey(id))
                throw new WcsException(409,"另一个正在运行的任务仍使用此子程序，请等待运行结束");
    }

    private static final String RUNS="select id from wcs_program_run where tenant_id=? and program_id=?";
    private static final String TASKS="""
            select t.id from wcs_task t join wcs_program_run r on r.tenant_id=t.tenant_id
               and t.idempotency_scope in (('program:run:' || r.id),('operator:run:' || r.id))
             where r.tenant_id=? and r.program_id=?
            """;

    private void assertRunsCanBeDeleted(long tenant,String id) {
        rejectIf(RUNS+" and finished_at is null",tenant,id,"任务仍在运行或暂停中，请先结束运行");
        rejectIf("select 1 from wcs_program_app_lease where run_id in ("+RUNS+")",tenant,id,"任务仍占用设备，请先完成设备状态核对");
        rejectIf("select 1 from wcs_device_task_number_lease where task_id in ("+TASKS+")",tenant,id,"设备任务号尚未释放，请先核对执行状态");
        rejectIf(TASKS+" and (t.status not in ('completed','cancelled','failed') or (t.physical_started and t.status in ('failed','cancelled')))",
                tenant,id,"仍有未结束或待核对的设备作业，请先核对执行状态");
    }

    private void rejectIf(String sql,long tenant,String id,String message) {
        if(!jdbc.queryForList(sql+" limit 1",tenant,id).isEmpty())throw new WcsException(409,message);
    }

    private void forgetRuns(long tenant,String id) {
        // The task, its data and files are removed. The caller's used business numbers and version floors
        // must survive: stale WMS bindings and retrying direct/program requests cannot replay a physical move.
        jdbc.update("""
            insert into wcs_retired_task_key(tenant_id,owner_app_id,kind,key_digest,last_version)
              select tenant_id,owner_app_id,'business',encode(sha256(convert_to(client_task_no,'UTF8')),'hex'),0
              from wcs_open_work where mode='PROGRAM' and run_id in (
            """+RUNS+") on conflict do nothing",tenant,id);
        jdbc.update("""
            insert into wcs_retired_task_key(tenant_id,owner_app_id,kind,key_digest,last_version)
              select tenant_id,owner_app_id,'version',encode(sha256(convert_to(task_code,'UTF8')),'hex'),max(task_version)
              from wcs_program_task_publication where tenant_id=? and program_id=? group by tenant_id,owner_app_id,task_code
            on conflict(tenant_id,owner_app_id,kind,key_digest) do update
               set last_version=greatest(wcs_retired_task_key.last_version,excluded.last_version)
            """,tenant,id);
        jdbc.update("delete from wcs_open_control where run_id in ("+RUNS+")",tenant,id);
        jdbc.update("delete from wcs_open_movement where run_id in ("+RUNS+")",tenant,id);
        jdbc.update("delete from wcs_open_work where run_id in ("+RUNS+")",tenant,id);
        jdbc.update("delete from wcs_program_event where run_id in ("+RUNS+")",tenant,id);
        jdbc.update("delete from wcs_task where id in ("+TASKS+")",tenant,id);
        jdbc.update("delete from wcs_program_run where tenant_id=? and program_id=?",tenant,id);
    }
}
