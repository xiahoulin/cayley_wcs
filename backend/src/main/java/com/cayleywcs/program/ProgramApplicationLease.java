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
            var holders=jdbc.queryForList("select l.run_id,l.node_id,l.uncertain,r.finished_at from wcs_program_app_lease l join wcs_program_run r on r.id=l.run_id where l.app_id=?",app);
            if(!holders.isEmpty()) {
                var holder=holders.getFirst();
                if(holder.get("finished_at")==null && Boolean.TRUE.equals(holder.get("uncertain")))
                    throw new ProgramProtocolExecutor.Failure("APPLICATION_PROTECTIVE_STOP_PENDING","engine","原执行者仍在确认设备状态，不允许另一任务写入");
                if(Boolean.TRUE.equals(holder.get("uncertain")) || holder.get("finished_at")!=null)
                    throw new ProgramProtocolExecutor.Failure("APPLICATION_RECONCILIATION_REQUIRED","engine",
                            "应用 #"+app+" 被待核对的历史运行 "+holder.get("run_id")+" 占用，本次协议未发送；请核对设备后解除该运行的锁定与占用",
                            Map.of("appId",app,"blockingRunId",holder.get("run_id"),"blockingNodeId",holder.get("node_id"),"sent",false));
                return false;
            }
            if(jdbc.queryForObject("""
                    select count(*) from wcs_task t where t.app_id=? and t.is_valid
                    and (t.status not in ('completed','failed','cancelled') or (t.physical_started and t.status in ('failed','cancelled')))
                    and not (t.status='pending' and t.handshake_step='CREATED' and not t.physical_started
                      and exists(select 1 from wcs_open_work w where w.direct_task_id=t.id))
                    """,Long.class,app)>0
                || jdbc.queryForObject("select count(*) from wcs_device_task_number_lease where app_id=?",Long.class,app)>0)
                throw new WcsException(409,"设备仍有历史在飞任务或未释放任务号，请先核对");
            jdbc.update("insert into wcs_program_app_lease(app_id,run_id,node_id) values(?,?,?)",app,run,node);return true;
        });
    }
    /** A device may have multiple application records. Only one writable route may be enabled. */
    public void assertWritableRoute(long app){
        lifecycle.referenceWrite(()->{
            var target=jdbc.queryForList("select tenant_id,device_type,adapter_type,conn_params from wcs_application where id=? and is_valid",app);
            if(target.isEmpty())throw new WcsException(404,"设备应用不存在");
            var a=target.getFirst();
            String key=physicalKey(a.get("conn_params"));
            boolean robot="agv".equals(a.get("device_type"));
            if(!robot && key.isEmpty())return null;
            var peers=jdbc.queryForList("select id,conn_params,device_type,enabled from wcs_application where tenant_id=? and direction='downstream' and is_valid=true order by id for update",a.get("tenant_id"));
            for(var peer:peers){
                long id=((Number)peer.get("id")).longValue(); if(id==app)continue;
                String other=physicalKey(peer.get("conn_params"));
                boolean enabled=Boolean.TRUE.equals(peer.get("enabled"));
                if(robot && "agv".equals(peer.get("device_type")) && enabled && (key.isEmpty() || other.isEmpty()))
                    throw new WcsException(409,"多个 AGV 写入口须维护物理设备编码 physicalDeviceKey，不能推测直连与 RM 的设备身份");
                if(key.isEmpty() || !key.equals(other))continue;
                if(enabled || !jdbc.queryForList("select app_id from wcs_program_app_lease where app_id=?",id).isEmpty()
                        || !jdbc.queryForList("select app_id from wcs_agv_navigation_command where app_id=? and acknowledged_at is null and status in ('sending','accepted','unknown')",id).isEmpty())
                    throw new WcsException(409,"同一物理设备已有启用的写入口或未核对动作，请保留唯一写入口并核对原任务");
            }
            return null;
        });
    }
    private static String physicalKey(Object params){
        return java.util.Objects.toString(ProgramJson.object(params).get("physicalDeviceKey"),"").strip().toUpperCase(java.util.Locale.ROOT);
    }
    public void enter(String run){owner.set(run);}
    public void leave(){owner.remove();}
    public void assertAvailable(long app) {
        if(!blocking(app).isEmpty())throw new WcsException(409,"应用被程序运行占用，禁止并发操作");
    }
    public Map<String,Object> blocking(long app) {
        var rows=jdbc.queryForList("select l.run_id,l.node_id,l.uncertain,r.state,r.finished_at from wcs_program_app_lease l join wcs_program_run r on r.id=l.run_id where l.app_id=?",app);
        return rows.isEmpty() || rows.getFirst().get("run_id").equals(owner.get())?Map.of():rows.getFirst();
    }
    public void invocation(long app,long invocation){jdbc.update("update wcs_program_app_lease set invocation_id=? where app_id=? and run_id=?",invocation,app,owner.get());}
    public void release(long app,String run){jdbc.update("delete from wcs_program_app_lease where app_id=? and run_id=?",app,run);}
    public void uncertain(long app,String run){jdbc.update("update wcs_program_app_lease set uncertain=true where app_id=? and run_id=?",app,run);}
    public void reconcileIdle(long app,String run,Long invocation) {
        releaseIdle(app,run,invocation,"运行结束后已现场核对空闲，未重发");
    }
    public void failUnsent(long app,String run,long invocation,String message,Long rawCode) {
        lifecycle.referenceWrite(()->{
            int failed=jdbc.update("update wcs_task set status='failed',error_code=?,held_reason=?,finish_time=CURRENT_TIMESTAMP,version=version+1,last_update_time=CURRENT_TIMESTAMP where id=? and app_id=? and not physical_started and dispatch_time is null",rawCode,message,invocation,app);
            if(failed==1){jdbc.update("delete from wcs_device_task_number_lease where app_id=? and task_id=?",app,invocation);release(app,run);}
            return null;
        });
    }
    public void releaseStopped(long app,String run,long invocation) {
        releaseIdle(app,run,invocation,"当前步骤已停止");
    }
    private void releaseIdle(long app,String run,Long invocation,String reason) {
        lifecycle.referenceWrite(()->{
            if(jdbc.queryForObject("""
                    select count(*) from wcs_task t where t.app_id=? and t.is_valid and t.status not in ('completed','failed','cancelled') and t.id<>?
                    and not (t.status='pending' and t.handshake_step='CREATED' and not t.physical_started
                      and exists(select 1 from wcs_open_work w where w.direct_task_id=t.id))
                    """,Long.class,app,invocation==null?-1:invocation)>0)
                throw new WcsException(409,"还有其他未结束的设备执行记录");
            if(jdbc.queryForObject("select count(*) from wcs_device_task_number_lease where app_id=? and task_id<>?",Long.class,app,invocation==null?-1:invocation)>0)
                throw new WcsException(409,"还有其他未核对的设备任务号");
            if(invocation!=null) {
                jdbc.update("update wcs_task set status=case when status not in ('completed','failed','cancelled') then 'cancelled' else status end,effect_scope_verified=case when physical_started then false else effect_scope_verified end,physical_started=false,held_reason=?,version=version+1,last_update_time=CURRENT_TIMESTAMP,finish_time=coalesce(finish_time,CURRENT_TIMESTAMP) where id=? and app_id=?",reason,invocation,app);
                jdbc.update("delete from wcs_device_task_number_lease where app_id=? and task_id=?",app,invocation);
            }
            release(app,run);return null;
        });
    }
}
