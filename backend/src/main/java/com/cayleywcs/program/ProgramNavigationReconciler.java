package com.cayleywcs.program;

import static com.cayleywcs.program.ProgramJson.*;
import com.cayleywcs.adapter.ExecutionStop;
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
        return coordinator.exclusive(app.getId(),()->reconcileLocked(app,previousRun,acknowledge,manualRequest,null));
    }
    private record Restart(String run,String node,Map<String,Object> confirmation,ExecutionStop.Scope stop) {}
    Map<String,Object> restart(ApplicationEntity app,String previousRun,String run,String node,Map<String,Object> confirmation,Consumer<String> acknowledge,ExecutionStop.Scope stop) {
        return coordinator.exclusive(app.getId(),()->reconcileLocked(app,previousRun,acknowledge,null,new Restart(run,node,confirmation,stop)));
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
    private Map<String,Object> reconcileLocked(ApplicationEntity app,String leaseRun,Consumer<String> acknowledge,String manualRequest,Restart restart) {
        long appId=app.getId();
        requireReady(app);
        var holders=jdbc.queryForList("select l.run_id,l.node_id,l.invocation_id,r.program_id,r.snapshot,r.state,r.started_at,r.finished_at from wcs_program_app_lease l join wcs_program_run r on r.id=l.run_id where l.app_id=? and l.run_id=? and r.tenant_id=?",appId,leaseRun,app.getTenant_id());
        if(holders.isEmpty())return Map.of();
        var holder=holders.getFirst();
        if(holder.get("finished_at")==null || !Set.of("failed","cancelled","interrupted").contains(holder.get("state")) || holder.get("invocation_id")!=null)
            throw new WcsException(409,"原运行尚未结束或并非可核对的导航运行");
        var commands=jdbc.queryForList("select request_id,station_name,configuration_epoch,created_at,received_at,status,sent,acknowledged_at from wcs_agv_navigation_command where app_id=? and tenant_id=? order by created_at desc,id desc limit 1",appId,app.getTenant_id());
        if(commands.isEmpty())throw new WcsException(409,"缺少原导航记录，需人工核对");
        var command=commands.getFirst();long created=number(command.get("created_at"));
        if(restart!=null && (!"accepted".equals(command.get("status")) || !Boolean.TRUE.equals(command.get("sent"))))
            throw new WcsException(409,"原导航缺少车端受理回执，当前状态无法证明原指令已结束，保留占用");
        var origin=ProgramRepository.navigationOrigin(holder,String.valueOf(appId),text(command,"request_id"));
        String previousRun=text(origin,"runId"),previousNode=text(origin,"nodeId");
        var originRun=holder;
        boolean inherited=!previousRun.equals(leaseRun);
        if(inherited) {
            var runs=jdbc.queryForList("select started_at,finished_at from wcs_program_run where id=? and tenant_id=? and program_id=? and finished_at is not null",
                    previousRun,app.getTenant_id(),holder.get("program_id"));
            if(runs.isEmpty())throw new WcsException(409,"原始导航所属运行已变化");
            originRun=runs.getFirst();
        }
        if(created<number(originRun.get("started_at")) || created>number(originRun.get("finished_at"))
                || number(command.get("configuration_epoch"))!=app.getConfiguration_epoch())
            throw new WcsException(409,"导航记录或配置与原运行不一致，需人工核对");
        long admission=Math.max(created,command.get("received_at")==null?0:number(command.get("received_at")));
        long settle=ORPHAN_SETTLE_MS-(System.currentTimeMillis()-admission);
        if(settle>0) {
            if(restart==null || settle>ORPHAN_SETTLE_MS)throw new WcsException(409,"导航刚下发或应答刚超时，需等待车辆反馈稳定后再核对");
            try {Thread.sleep(settle);}catch(InterruptedException e){Thread.currentThread().interrupt();throw new WcsException(409,"历史导航核对已中断");}
            restart.stop().checkpoint();
        }
        String request=String.valueOf(command.get("request_id")),station=String.valueOf(command.get("station_name"));
        if(jdbc.queryForObject("select count(*) from wcs_agv_navigation_command where app_id=? and status in ('sending','accepted','unknown') and acknowledged_at is null and request_id<>?",Long.class,appId,request)>0)
            throw new WcsException(409,"还有其他待核对导航，需人工核对");
        if(restart!=null)takeOver(appId,holder,origin,restart);
        boolean cancelSent=restart!=null && prepareRestart(app,previousRun,previousNode,command,restart);
        var second=restart!=null||inherited?connections.confirmProgramRestartIdle(appId):confirmIdle(appId,station);
        acknowledge.accept(request);
        var evidence=new LinkedHashMap<String,Object>();
        evidence.put("appId",appId);evidence.put("previousRunId",previousRun);evidence.put("previousNodeId",previousNode);
        evidence.put("requestId",request);evidence.put("feedback",second.evidence());evidence.put("historyPreserved",true);evidence.put("automaticResend",false);
        if(restart!=null)evidence.put("previousNavigationCancelSent",cancelSent);
        if(manualRequest!=null)evidence.put("manualRequestId",manualRequest);
        lifecycle.referenceWrite(()->{
            if(restart!=null) {
                restart.stop().checkpoint();
                if(jdbc.update("update wcs_program_app_lease set uncertain=false where app_id=? and run_id=? and node_id=? and uncertain",
                        appId,restart.run(),restart.node())!=1)throw new WcsException(409,"核对期间设备占用已变化");
            } else leases.reconcileIdle(appId,leaseRun,null);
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
    private void assertNoOtherTask(long appId) {
        if(jdbc.queryForObject("""
                select count(*) from wcs_task where app_id=? and is_valid=true and
                (status not in ('completed','failed','cancelled') or (physical_started=true and status in ('failed','cancelled')))
                """,Long.class,appId)>0 || jdbc.queryForObject("select count(*) from wcs_device_task_number_lease where app_id=?",Long.class,appId)>0)
            throw new WcsException(409,"设备还有其他任务或待核对的任务号，不能取消导航");
    }
    /** Change the WCS execution owner atomically, leaving the physical command and cancel fence intact. */
    private void takeOver(long appId,Map<String,Object> holder,Map<String,Object> origin,Restart restart) {
        restart.stop().checkpoint();
        lifecycle.referenceWrite(()->{
            jdbc.queryForObject("select id from wcs_application where id=? for update",Long.class,appId);
            var candidates=jdbc.queryForList("select snapshot from wcs_program_run where id=? and program_id=? and finished_at is null",
                    String.class,restart.run(),holder.get("program_id"));
            if(candidates.isEmpty())throw new WcsException(409,"本次运行已结束或程序已变化");
            var snapshot=object(candidates.getFirst());
            String app=String.valueOf(appId);
            if(!Objects.equals(holder.get("run_id"),object(snapshot.get("restartNavigationLeases")).get(app))
                    || !origin.equals(object(object(snapshot.get("restartNavigationOrigins")).get(app))))
                throw new WcsException(409,"点击运行后设备占用或导航指令已变化，请重新核对");
            assertNoOtherTask(appId);
            if(jdbc.update("update wcs_program_app_lease set run_id=?,node_id=?,uncertain=true where app_id=? and run_id=? and node_id=? and invocation_id is null",
                    restart.run(),restart.node(),appId,holder.get("run_id"),holder.get("node_id"))!=1)
                throw new WcsException(409,"设备占用已变化，本次协议未发送");
            return null;
        });
    }
    private boolean prepareRestart(ApplicationEntity app,String previousRun,String previousNode,Map<String,Object> command,Restart restart) {
        long appId=app.getId();
        String station=text(command,"station_name"),request=text(command,"request_id");
        var previousNavigation=acceptedNavigation(previousRun,previousNode,command);
        restart.stop().checkpoint();
        var confirmation=restart.confirmation();
        String signature=null;
        if(!confirmation.isEmpty() && number(confirmation.get("appId"))==appId) {
            if(!previousRun.equals(confirmation.get("previousRunId")) || !request.equals(confirmation.get("requestId"))
                    || !Objects.equals(previousNode,confirmation.get("previousNodeId")) || !restart.node().equals(confirmation.get("nodeId"))
                    || number(confirmation.get("expiresAt"))<=System.currentTimeMillis())
                throw new WcsException(409,"导航取消确认已失效，请重新核对现场");
            signature=text(confirmation,"signature");
        }
        String expectedSignature=signature;
        try {
            return connections.withSeerNavigation(appId,adapter->adapter.prepareNavigationRestart(station,request,previousNavigation,expectedSignature,write->{
                // Serialize with Scope.request() without marking the new movement as dispatched.
                synchronized(restart.stop()) {
                    restart.stop().checkpoint();
                    if(expectedSignature!=null && number(confirmation.get("expiresAt"))<=System.currentTimeMillis())
                        throw new WcsException(409,"导航取消确认已过期，请重新核对现场");
                    recordCancellation(appId,previousRun,previousNode,request,restart);
                    write.send();
                }
            }));
        } catch(SeerTcpAdapter.StationCancelConfirmationRequired ex) {
            assertCancellationNotSent(previousRun);
            long now=System.currentTimeMillis();
            var challenge=new LinkedHashMap<String,Object>();
            challenge.put("token",restart.run()+":"+UUID.randomUUID());challenge.put("appId",appId);challenge.put("appName",app.getApp_name());
            challenge.put("stationName",station);challenge.put("sampledAt",now);challenge.put("expiresAt",now+60_000);
            challenge.put("previousRunId",previousRun);challenge.put("previousNodeId",previousNode);
            challenge.put("leaseRunId",restart.run());
            challenge.put("nodeId",restart.node());challenge.put("requestId",request);challenge.put("signature",ex.signature());
            throw new ProgramProtocolExecutor.Failure("NAVIGATION_CANCEL_CONFIRMATION_REQUIRED","engine",ex.getMessage(),Map.of("navigationRestartConfirmation",challenge));
        }
    }
    /** An accepted command alone does not identify the active vehicle task. Its own node must have observed it. */
    private Map<String,Object> acceptedNavigation(String run,String node,Map<String,Object> command) {
        if(!"accepted".equals(command.get("status")) || !Boolean.TRUE.equals(command.get("sent")) || command.get("acknowledged_at")!=null)
            return Map.of();
        var events=jdbc.queryForList("""
                select detail from wcs_program_event where run_id=? and node_id=? and event_type='protocolFailure'
                order by seq desc limit 1
                """,String.class,run,node);
        if(events.isEmpty())return Map.of();
        var event=object(events.getFirst());
        if(Set.of("AGV_TARGET_CHANGED","AGV_CONNECTION_CHANGED","AGV_NAV_UNCONFIRMED").contains(text(event,"code")))return Map.of();
        var evidence=object(event.get("evidence"));
        var receipt=object(evidence.get("acknowledgement"));
        if(!Objects.equals(command.get("request_id"),receipt.get("requestId")) || !Objects.equals(command.get("station_name"),receipt.get("stationName"))
                || !"accepted".equals(receipt.get("status")) || !Boolean.TRUE.equals(receipt.get("sent")))return Map.of();
        var navigation=object(object(evidence.get("feedback")).get("navigation"));
        if(evidence.containsKey("observedTaskId")) {
            String nativeId=text(evidence,"observedTaskId");
            if(!Boolean.TRUE.equals(evidence.get("navigationObserved")) || !nativeId.equals(text(navigation,"task_id")))return Map.of();
        } else if(!"application".equals(event.get("source"))) {
            // Legacy timeouts can contain a last sample that the tracker never attributed to its movement.
            return Map.of();
        }
        return navigation;
    }
    /** Persist the decision before writing 3003; a lost reply or process restart cannot cause a second cancel. */
    private void recordCancellation(long appId,String previousRun,String node,String request,Restart restart) {
        lifecycle.referenceWrite(()->{
            jdbc.queryForObject("select id from wcs_program_run where id=? for update",String.class,previousRun);
            if(jdbc.queryForObject("select count(*) from wcs_program_app_lease where app_id=? and run_id=? and node_id=? and uncertain",Long.class,appId,restart.run(),restart.node())!=1)
                throw new WcsException(409,"原导航占用已变化，本次取消未发送");
            assertCancellationNotSent(previousRun);
            long seq=jdbc.queryForObject("select coalesce(max(seq),0)+1 from wcs_program_event where run_id=?",Long.class,previousRun);
            jdbc.update("insert into wcs_program_event(run_id,seq,node_id,event_type,detail,created_at) values(?,?,?,'navigationRestartCancel',?,?)",
                    previousRun,seq,node,encode(Map.of("appId",appId,"requestId",request,"newRunId",restart.run())),System.currentTimeMillis());
            return null;
        });
    }
    private void assertCancellationNotSent(String previousRun) {
        if(jdbc.queryForObject("select count(*) from wcs_program_event where run_id=? and event_type='navigationRestartCancel'",Long.class,previousRun)>0)
            throw new WcsException(409,"已经请求取消上次导航，仍未确认车辆停稳，本次不会重复发送取消");
    }
    private com.cayleywcs.adapter.ExecutionIdleFeedback confirmIdle(long appId,String previousStation) {
        try {return connections.confirmExecutionIdle(appId);}
        catch(WcsException ex){throw new WcsException(409,"车辆仍在导航、未停稳、有故障或当前反馈未确认空闲："+ex.getMessage());}
    }
}
