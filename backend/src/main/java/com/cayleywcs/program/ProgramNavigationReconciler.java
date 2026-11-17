package com.cayleywcs.program;

import static com.cayleywcs.program.ProgramJson.*;
import com.cayleywcs.adapter.seer.SeerNavigationTracker;
import com.cayleywcs.adapter.seer.SeerTcpAdapter;
import com.cayleywcs.application.entity.ApplicationEntity;
import com.cayleywcs.common.exception.WcsException;
import com.cayleywcs.common.support.ResourceLifecycleGuard;
import com.cayleywcs.connection.ConnectionManager;
import com.cayleywcs.connection.DeviceExecutionCoordinator;
import java.util.*;
import java.util.function.Consumer;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Explicit program restart and manual navigation share fresh-feedback reconciliation. */
@Component
public class ProgramNavigationReconciler {
    private static final long ORPHAN_SETTLE_MS=2000;
    private final ProgramApplicationLease leases;
    private final ConnectionManager connections;
    private final DeviceExecutionCoordinator coordinator;
    private final ResourceLifecycleGuard lifecycle;
    private final JdbcTemplate jdbc;
    public ProgramNavigationReconciler(ProgramApplicationLease leases,ConnectionManager connections,
            DeviceExecutionCoordinator coordinator,ResourceLifecycleGuard lifecycle,JdbcTemplate jdbc) {
        this.leases=leases;this.connections=connections;this.coordinator=coordinator;this.lifecycle=lifecycle;this.jdbc=jdbc;
    }
    public Map<String,Object> reconcile(ApplicationEntity app,String previousRun,Consumer<String> acknowledge,String manualRequest) {
        return coordinator.exclusive(app.getId(),()->reconcileLocked(app,previousRun,acknowledge,manualRequest));
    }
    public Map<String,Object> reconcilePending(ApplicationEntity app,Consumer<String> acknowledge) {
        return coordinator.exclusive(app.getId(),()->{
            long appId=app.getId();
            var pending=jdbc.queryForList("select request_id,station_name,configuration_epoch,created_at,received_at from wcs_agv_navigation_command where app_id=? and tenant_id=? and status in ('sending','accepted','unknown') and acknowledged_at is null order by created_at desc,id desc limit 2",appId,app.getTenant_id());
            if(pending.isEmpty())return Map.of();
            requireReady(app);leases.assertAvailable(appId);
            if(pending.size()!=1)throw new WcsException(409,"存在多条待核对导航，无法唯一关联车辆状态");
            var command=pending.getFirst();String request=text(command,"request_id"),station=text(command,"station_name");
            long lastAdmission=Math.max(number(command.get("created_at")),command.get("received_at")==null?0:number(command.get("received_at")));
            if(System.currentTimeMillis()-lastAdmission<ORPHAN_SETTLE_MS)throw new WcsException(409,"导航刚下发，需等待车辆状态更新后再核对");
            var latest=jdbc.queryForList("select request_id from wcs_agv_navigation_command where app_id=? order by created_at desc,id desc limit 1",appId);
            if(!request.equals(latest.getFirst().get("request_id")) || number(command.get("configuration_epoch"))!=app.getConfiguration_epoch())
                throw new WcsException(409,"待核对导航不是当前配置的最近指令，需人工核对");
            // An owning program may retire an older command, never one issued during its own run.
            var holders=jdbc.queryForList("select r.started_at,r.finished_at from wcs_program_app_lease l join wcs_program_run r on r.id=l.run_id where l.app_id=?",appId);
            if(!holders.isEmpty() && (holders.getFirst().get("finished_at")!=null || number(command.get("created_at"))>=number(holders.getFirst().get("started_at"))))
                throw new WcsException(409,"导航仍属于当前或未核对的程序运行，不能自动解除");
            if(jdbc.queryForObject("select count(*) from wcs_task where app_id=? and is_valid=true and (status not in ('completed','failed','cancelled') or (physical_started=true and status in ('failed','cancelled')))",Long.class,appId)>0
                    || jdbc.queryForObject("select count(*) from wcs_device_task_number_lease where app_id=?",Long.class,appId)>0)
                throw new WcsException(409,"设备还有活动任务或未核对任务号，不能自动解除导航锁");
            var feedback=confirmIdle(appId,station);
            acknowledge.accept(request);
            return Map.of("appId",appId,"requestId",request,"stationName",station,"source","navigation_command",
                    "feedback",feedback.evidence(),"historyPreserved",true,"automaticResend",false);
        });
    }
    private void requireReady(ApplicationEntity app) {
        if(!Boolean.TRUE.equals(app.getEnabled()) || !"normal".equals(app.getWork_mode()) || !connections.matchesConfiguration(app))
            throw new WcsException(409,"应用未就绪或连接配置已变化");
    }
    private Map<String,Object> reconcileLocked(ApplicationEntity app,String previousRun,Consumer<String> acknowledge,String manualRequest) {
        long appId=app.getId();
        requireReady(app);
        var holders=jdbc.queryForList("select l.node_id,l.invocation_id,r.state,r.started_at,r.finished_at from wcs_program_app_lease l join wcs_program_run r on r.id=l.run_id where l.app_id=? and l.run_id=? and r.tenant_id=?",appId,previousRun,app.getTenant_id());
        if(holders.isEmpty())return Map.of();
        var holder=holders.getFirst();
        if(holder.get("finished_at")==null || !Set.of("failed","cancelled","interrupted").contains(holder.get("state")) || holder.get("invocation_id")!=null)
            throw new WcsException(409,"原运行尚未结束或并非可核对的导航运行");
        var commands=jdbc.queryForList("select request_id,station_name,configuration_epoch,created_at from wcs_agv_navigation_command where app_id=? order by created_at desc,id desc limit 1",appId);
        if(commands.isEmpty())throw new WcsException(409,"缺少原导航记录，需人工核对");
        var command=commands.getFirst();long created=number(command.get("created_at"));
        if(created<number(holder.get("started_at")) || created>number(holder.get("finished_at"))
                || number(command.get("configuration_epoch"))!=app.getConfiguration_epoch())
            throw new WcsException(409,"导航记录或配置与原运行不一致，需人工核对");
        String request=String.valueOf(command.get("request_id")),station=String.valueOf(command.get("station_name"));
        if(jdbc.queryForObject("select count(*) from wcs_agv_navigation_command where app_id=? and status in ('sending','accepted','unknown') and acknowledged_at is null and request_id<>?",Long.class,appId,request)>0)
            throw new WcsException(409,"还有其他待核对导航，需人工核对");
        var second=confirmIdle(appId,station);
        acknowledge.accept(request);
        var evidence=new LinkedHashMap<String,Object>();
        evidence.put("appId",appId);evidence.put("previousRunId",previousRun);evidence.put("previousNodeId",holder.get("node_id"));
        evidence.put("requestId",request);evidence.put("feedback",second.evidence());evidence.put("historyPreserved",true);evidence.put("automaticResend",false);
        if(manualRequest!=null)evidence.put("manualRequestId",manualRequest);
        lifecycle.referenceWrite(()->{
            leases.reconcileIdle(appId,previousRun,null);
            if(manualRequest!=null) {
                jdbc.queryForObject("select id from wcs_program_run where id=? for update",String.class,previousRun);
                Long seq=jdbc.queryForObject("select coalesce(max(seq),0)+1 from wcs_program_event where run_id=?",Long.class,previousRun);
                jdbc.update("insert into wcs_program_event(run_id,seq,node_id,event_type,detail,created_at) values(?,?,?,?,?,?)",
                        previousRun,seq,holder.get("node_id"),"manualNavigationReconciled",encode(evidence),System.currentTimeMillis());
            }
            return null;
        });
        return evidence;
    }
    private SeerNavigationTracker.Feedback confirmIdle(long appId,String station) {
        var first=connections.withSeerNavigation(appId,SeerTcpAdapter::navigationFeedback);
        if(!idle(first,station))throw new WcsException(409,"车辆仍在导航、未停稳、有故障或反馈与原目标不一致");
        try {Thread.sleep(200);}catch(InterruptedException e){Thread.currentThread().interrupt();throw new WcsException(409,"历史导航核对已中断，本次导航未发送");}
        var second=connections.withSeerNavigation(appId,SeerTcpAdapter::navigationFeedback);
        if(first.connection()!=second.connection() || !idle(second,station)
                || !Objects.equals(first.navigation().get("task_status"),second.navigation().get("task_status"))
                || !Objects.equals(first.navigation().get("target_id"),second.navigation().get("target_id"))
                || !Objects.equals(first.location().get("current_station"),second.location().get("current_station")))
            throw new WcsException(409,"车辆状态仍在变化，待停稳后重新操作");
        return second;
    }
    private static boolean idle(SeerNavigationTracker.Feedback feedback,String station) {
        return SeerNavigationTracker.canReconcile(feedback,station) && SeerNavigationTracker.faults(feedback.alarms()).isEmpty();
    }
}
