package com.cayleywcs.program;

import com.cayleywcs.common.exception.WcsException;
import com.cayleywcs.common.support.ResourceLifecycleGuard;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
public class ProgramApplicationLease {
    private final JdbcTemplate jdbc;
    private final ResourceLifecycleGuard lifecycle;
    private final ThreadLocal<String> owner=new ThreadLocal<>();
    public ProgramApplicationLease(JdbcTemplate jdbc,ResourceLifecycleGuard lifecycle){this.jdbc=jdbc;this.lifecycle=lifecycle;}
    public boolean acquire(long app,String run,String node) {
        return lifecycle.referenceWrite(()->{
            jdbc.queryForObject("select id from wcs_application where id=? for update",Long.class,app);
            retireFinishedRmCaller(app);
            var holders=jdbc.queryForList("select l.run_id,l.node_id,l.uncertain,r.finished_at from wcs_program_app_lease l join wcs_program_run r on r.id=l.run_id where l.app_id=?",app);
            if(!holders.isEmpty()) {
                var holder=holders.getFirst();
                if(Boolean.TRUE.equals(holder.get("uncertain")) || holder.get("finished_at")!=null)
                    throw new ProgramProtocolExecutor.Failure("APPLICATION_RECONCILIATION_REQUIRED","engine",
                            "应用 #"+app+" 被待核对的历史运行 "+holder.get("run_id")+" 占用，本次协议未发送；请核对设备后解除该运行的锁定与占用",
                            Map.of("appId",app,"blockingRunId",holder.get("run_id"),"blockingNodeId",holder.get("node_id"),"sent",false));
                return false;
            }
            if(jdbc.queryForObject("select count(*) from wcs_task where app_id=? and is_valid=true and (status not in ('completed','failed','cancelled') or (physical_started=true and status in ('failed','cancelled')))",Long.class,app)>0
                || jdbc.queryForObject("select count(*) from wcs_device_task_number_lease where app_id=?",Long.class,app)>0)
                throw new WcsException(409,"设备仍有历史在飞任务或未释放任务号，请先核对");
            jdbc.update("insert into wcs_program_app_lease(app_id,run_id,node_id) values(?,?,?)",app,run,node);return true;
        });
    }
    public void enter(String run){owner.set(run);}
    public void leave(){owner.remove();}
    public void assertAvailable(long app) {
        if(!blocking(app).isEmpty())throw new WcsException(409,"应用被程序运行占用，禁止并发操作");
    }
    public Map<String,Object> blocking(long app) {
        retireFinishedRmCaller(app);
        var rows=jdbc.queryForList("select l.run_id,l.node_id,l.uncertain,r.state,r.finished_at from wcs_program_app_lease l join wcs_program_run r on r.id=l.run_id where l.app_id=?",app);
        return rows.isEmpty() || rows.getFirst().get("run_id").equals(owner.get())?Map.of():rows.getFirst();
    }
    public void invocation(long app,long invocation){jdbc.update("update wcs_program_app_lease set invocation_id=? where app_id=? and run_id=?",invocation,app,owner.get());}
    /** RM retains the physical-operation guard; a finished WCS caller must not retain a second reservation. */
    private void retireFinishedRmCaller(long app){
        jdbc.update("delete from wcs_program_app_lease l using wcs_program_run r,wcs_application a where l.app_id=? and a.id=l.app_id and a.adapter_type='robot_manager' and r.id=l.run_id and r.finished_at is not null",app);
    }
    public void release(long app,String run){jdbc.update("delete from wcs_program_app_lease where app_id=? and run_id=?",app,run);}
    public void uncertain(long app,String run){jdbc.update("update wcs_program_app_lease set uncertain=true where app_id=? and run_id=?",app,run);}
    public void reconcileIdle(long app,String run,Long invocation) {
        releaseIdle(app,run,invocation,"运行结束后已现场核对空闲，未重发");
    }
    public void releaseStopped(long app,String run,long invocation) {
        releaseIdle(app,run,invocation,"当前步骤已停止");
    }
    private void releaseIdle(long app,String run,Long invocation,String reason) {
        lifecycle.referenceWrite(()->{
            if(jdbc.queryForObject("select count(*) from wcs_task where app_id=? and is_valid=true and status not in ('completed','failed','cancelled') and id<>?",Long.class,app,invocation==null?-1:invocation)>0)
                throw new WcsException(409,"还有其他未结束的设备执行记录");
            if(jdbc.queryForObject("select count(*) from wcs_device_task_number_lease where app_id=? and task_id<>?",Long.class,app,invocation==null?-1:invocation)>0)
                throw new WcsException(409,"还有其他未核对的设备任务号");
            if(invocation!=null) {
                jdbc.update("update wcs_task set status=case when status not in ('completed','failed','cancelled') then 'cancelled' else status end,physical_started=false,held_reason=?,version=version+1,last_update_time=CURRENT_TIMESTAMP,finish_time=coalesce(finish_time,CURRENT_TIMESTAMP) where id=? and app_id=?",reason,invocation,app);
                jdbc.update("delete from wcs_device_task_number_lease where app_id=? and task_id=?",app,invocation);
            }
            release(app,run);return null;
        });
    }
}
