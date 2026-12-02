package com.cayleywcs.program;

import static com.cayleywcs.program.ProgramJson.*;
import com.cayleywcs.application.entity.ApplicationEntity;
import com.cayleywcs.application.mapper.ApplicationMapper;
import com.cayleywcs.adapter.ExecutionPause;
import com.cayleywcs.adapter.ExecutionStop;
import com.cayleywcs.adapter.ProtocolAdapter;
import com.cayleywcs.adapter.seer.*;
import com.cayleywcs.common.exception.WcsException;
import com.cayleywcs.connection.*;
import com.cayleywcs.device.DeviceHandlerRegistry;
import com.cayleywcs.device.agv.AgvNavigationService;
import com.cayleywcs.protocol.contract.ProtocolContractService;
import com.cayleywcs.task.*;
import com.cayleywcs.task.entity.TaskEntity;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
public class ProgramProtocolExecutor {
    public static class Failure extends RuntimeException {
        public final String code,source;
        public final Map<String,Object> details;
        public Failure(String code,String source,String message){this(code,source,message,Map.of());}
        public Failure(String code,String source,String message,Map<String,Object> details){super(message);this.code=code;this.source=source;this.details=details;}
    }
    public interface Control {
        void checkpoint();
        default void checkStopping() { }
        void progress(String step);
        default void motionCheckpoint(ExecutionStop.Scope scope,java.util.function.Function<Boolean,ExecutionPause.Result> command) { }
        default void reconciled(Map<String,Object> evidence) { }
    }
    private final ApplicationMapper apps;
    private final ProtocolContractService contracts;
    private final ConnectionManager connections;
    private final DeviceExecutionCoordinator coordinator;
    private final DeviceHandlerRegistry handlers;
    private final TaskService tasks;
    private final TaskExecutionService execution;
    private final ProgramApplicationLease leases;
    private final AgvNavigationService navigation;
    private final JdbcTemplate jdbc;
    private final ProgramNavigationReconciler navigationReconciler;
    @org.springframework.beans.factory.annotation.Autowired private com.cayleywcs.device.agv.SeerProtocolService seerProtocols;
    public ProgramProtocolExecutor(ApplicationMapper apps,ProtocolContractService contracts,ConnectionManager connections,
            DeviceExecutionCoordinator coordinator,DeviceHandlerRegistry handlers,TaskService tasks,TaskExecutionService execution,
            ProgramApplicationLease leases,AgvNavigationService navigation,JdbcTemplate jdbc,ProgramNavigationReconciler navigationReconciler) {
        this.apps=apps;this.contracts=contracts;this.connections=connections;this.coordinator=coordinator;
        this.handlers=handlers;this.tasks=tasks;this.execution=execution;this.leases=leases;this.navigation=navigation;this.jdbc=jdbc;this.navigationReconciler=navigationReconciler;
    }
    public List<Map<String,Object>> catalog(long tenant) {
        var rows=jdbc.queryForList("select a.id as app_id,a.app_name,a.merged_into_app_id,a.direction,a.device_type,a.enabled,a.protocol_revision_id as active_revision_id,p.id as protocol_id,p.protocol_name,p.version,p.lifecycle_state,p.status,p.function_api,p.published_revision_id as revision_id from wcs_application a join wcs_protocol p on p.app_id=a.id where a.tenant_id=? and a.is_valid=true and p.is_valid=true and p.superseded=false order by a.id,p.id",tenant);
        for(var row:rows) {
            row.put("revision_ids",jdbc.queryForList("select id from wcs_protocol_revision where protocol_id=? and tenant_id=? and is_valid=true",Long.class,row.get("protocol_id"),tenant));
            var app=apps.selectById(number(row.get("app_id")));String reason="";
            var revision=row.get("revision_id");
            boolean current=revision!=null && Objects.equals(number(revision),app.getProtocol_revision_id());
            if(!"downstream".equals(app.getDirection()))reason="上位入站协议不可作为设备执行节点";
            else if(!Boolean.TRUE.equals(app.getEnabled()))reason="应用已停用";
            else if(revision==null)reason="协议点位尚未配置完整";
            else if(!"enabled".equals(row.get("status")))reason="协议已停用";
            else if(!current && !Set.of("seer_agv","robot_manager").contains(app.getAdapter_type()))reason="不是应用当前选用的协议";
            if(revision!=null)try {
                var snap=contracts.resolveRevision(number(revision),com.cayleywcs.protocol.contract.DevicePointTemplates.template(app.getDevice_type()));
                var inputs=snap.points().stream().filter(p->"business".equals(p.getPoint_scope()) && "request".equals(p.getDirection())).toList();
                var outputs=snap.points().stream().filter(p->"business".equals(p.getPoint_scope()) && "response".equals(p.getDirection())).toList();
                boolean seer="seer_agv".equals(app.getAdapter_type());
                if("robot_manager".equals(app.getAdapter_type())) {
                    row.put("adapter_type","robot_manager");
                    String action=com.cayleywcs.adapter.rm.RmProtocolCatalog.operation(snap.points());String operation=action.equals("collect")?"read":"execute";
                    row.put("operations",List.of(operation));row.put("inputs",inputs);row.put("outputs",outputs);
                    row.put("operation_schemas",Map.of(operation,Map.of("label",action.equals("collect")?"采集RM机器人":action.equals("navigate")?"导航并等待到位":"顶升并等待到位","inputs",inputs,"outputs",outputs,"description",action.equals("collect")?"经RM采集所选设备的实时点位。":"RM只下发一次，等待到位或原生错误后返回。")));
                    row.put("reason",reason);row.put("available",reason.isEmpty());continue;
                }
                if(seer) {
                    var selected=seerProtocols.selected(app,number(revision));int api=SeerFunctionCatalog.api(selected.points());
                    String operation=api==3051?"execute":"read";
                    row.put("function_api",api);row.put("operations",List.of(operation));row.put("inputs",inputs);row.put("outputs",outputs);
                    row.put("operation_schemas",Map.of(operation,Map.of("label",api==3051?"导航并等待到站":"查询一次","inputs",inputs,"outputs",outputs,
                            "description",api==3051?"3051只负责下发。节点内部查询导航、定位、速度与故障，直到本次到站或报错。":"仅发送 "+api+" 查询，返回该功能的状态字段。",
                            "completion_outputs",api==3051?ProgramProtocolSchema.navigationCompletion():List.of())));
                    row.put("reason",reason);row.put("available",reason.isEmpty());continue;
                }
                boolean executable=!com.cayleywcs.telemetry.profile.SensorPointCatalog.isSensor(app.getDevice_type()) && (!seer || inputs.stream().anyMatch(p->SeerPointCatalog.NAV_STATION.equals(p.getField_name())));
                var schemas=new LinkedHashMap<String,Object>();
                schemas.put("read",Map.of("label","读取应用状态","inputs",List.of(),"outputs",outputs,"description","读取状态查询字段，不发送导航命令。"));
                Object executionOutputs=seer?ProgramProtocolSchema.SEER_NAVIGATION_OUTPUTS:outputs;
                if(executable)schemas.put("execute",Map.of("label",seer?"3051 导航并等待到站":"执行完整协议","inputs",inputs,"outputs",executionOutputs,
                        "description",seer?"13051仅为下发回执。节点持续等待1020导航终态，并核对1004站点、1005停稳；失败查询1050原生故障。":"协议完成后返回设备输出。"));
                row.put("operation_schemas",schemas);row.put("operations",executable?List.of("read","execute"):List.of("read"));
                row.put("inputs",executable?inputs:List.of());row.put("outputs",executable?executionOutputs:outputs);
            } catch(Exception ex){reason=ex.getMessage();}
            row.put("reason",reason);row.put("available",reason.isEmpty());
            row.putIfAbsent("operations",List.of("read"));
        }
        return rows;
    }
    public void validateNode(Map<String,Object> node,long tenant) {
        var app=required(number(node.get("appId")),tenant);
        if(!"downstream".equals(app.getDirection()))throw new WcsException(4223,"节点必须选下位应用协议");
        var contract=selected(app,node);
        if("robot_manager".equals(app.getAdapter_type())) {
            String action=com.cayleywcs.adapter.rm.RmProtocolCatalog.operation(contract.points());
            if(!(action.equals("collect")?"read":"execute").equals(node.get("operation")))throw new WcsException(4223,"RM协议执行方式不匹配");
            var fields=contract.points().stream().filter(p->"response".equals(p.getDirection())&&"business".equals(p.getPoint_scope())).map(p->p.getField_name()).collect(java.util.stream.Collectors.toSet());
            if(!fields.containsAll(object(node.get("outputs")).keySet())||!object(node.get("completionOutputs")).isEmpty())throw new WcsException(4223,"RM返回映射必须使用所选协议的响应点位");
        }
        if("seer_agv".equals(app.getAdapter_type())) {
            int api=SeerFunctionCatalog.api(contract.points());
            if(!(api==3051?"execute":"read").equals(node.get("operation")))throw new WcsException(4223,"独立协议功能与执行方式不匹配");
            var fields=contract.points().stream().filter(p->"response".equals(p.getDirection()) && ("business".equals(p.getPoint_scope()) || Boolean.TRUE.equals(node.get("includeRaw")))).map(p->p.getField_name()).collect(java.util.stream.Collectors.toSet());
            if(api==1020 && Boolean.TRUE.equals(node.get("includeLastNavigationReceipt")))fields.add("nav_send_success");
            if(!fields.containsAll(object(node.get("outputs")).keySet()))throw new WcsException(4223,"返回映射含其他协议字段，请选择对应独立查询协议");
            if(!(api==3051?ProgramProtocolSchema.completionNames():Set.of()).containsAll(object(node.get("completionOutputs")).keySet()))throw new WcsException(4223,"到站结果映射只用于导航节点");
            if(api==3051 && (Boolean.TRUE.equals(node.get("includeRaw")) || Boolean.TRUE.equals(node.get("includeLastNavigationReceipt"))))throw new WcsException(4223,"导航节点不能附带其他状态字段");
        }
        if("execute".equals(node.get("operation")) && com.cayleywcs.telemetry.profile.SensorPointCatalog.isSensor(app.getDevice_type()))throw new WcsException(4223,"传感器协议仅支持读取");
    }
    private ProtocolContractService.Snapshot selected(ApplicationEntity app,Map<String,Object> node) {
        // Existing program files carry snapshot IDs. Resolve their stable protocol identity,
        // then use that protocol's current definition without rewriting the saved project.
        var rows=jdbc.queryForList("select p.id,p.published_revision_id from wcs_protocol_revision r join wcs_protocol p on p.id=r.protocol_id where r.id=? and r.tenant_id=? and r.is_valid=true and p.app_id=? and p.tenant_id=? and p.is_valid=true and p.superseded=false",number(node.get("revisionId")),app.getTenant_id(),app.getId(),app.getTenant_id());
        if(rows.isEmpty())throw new WcsException(4223,"任务节点的协议不存在或不属于该应用");
        var protocol=rows.getFirst();
        if("seer_agv".equals(app.getAdapter_type()))return seerProtocols.selected(app,number(protocol.get("published_revision_id")));
        if("robot_manager".equals(app.getAdapter_type()))return contracts.resolveRevision(number(protocol.get("published_revision_id")),"agv");
        if(!Objects.equals(app.getProtocol_id(),number(protocol.get("id"))))throw new WcsException(409,"任务节点的协议不是应用当前选用的协议");
        return contracts.resolve(app);
    }
    private ApplicationEntity required(long app,long tenant) {
        var a=apps.selectById(app);if(a==null || !Boolean.TRUE.equals(a.getIs_valid()) || !Objects.equals(a.getTenant_id(),tenant))throw new WcsException(404,"应用不存在");return a;
    }
    public Map<String,Object> execute(String run,long tenant,Map<String,Object> node,Map<String,Object> payload,Control control,ExecutionStop.Scope stop) {
        long appId=number(node.get("appId"));long deadline=System.nanoTime()+number(node.getOrDefault("timeoutMs",60000))*1000000;
        long leaseAppId=Optional.ofNullable(required(appId,tenant).getMerged_into_app_id()).orElse(appId);
        while(true) {
            long before=System.nanoTime();control.checkpoint();deadline+=System.nanoTime()-before;
            if(coordinator.exclusive(leaseAppId,()->acquire(leaseAppId,run,tenant,node,control)))break;
            control.progress("waiting_application");sleep();
            if(System.nanoTime()>deadline)throw new Failure("APPLICATION_WAIT_TIMEOUT","engine","等待其他运行释放应用超时，本次协议未发送",Map.of("appId",appId,"sent",false));
        }
        leases.enter(run);var safe=new AtomicBoolean(true);
        String navigationRequest=null;
        Long invocationId=null;
        try {
            validateNode(node,tenant);var app=required(appId,tenant);
            if(!Boolean.TRUE.equals(app.getEnabled()) || !"normal".equals(app.getWork_mode()))throw new WcsException(409,"应用停用或处于维护/暂停状态");
            if(app.getMerged_into_app_id()!=null && "read".equals(node.get("operation"))) {
                var shared=required(app.getMerged_into_app_id(),tenant);
                if(!Boolean.TRUE.equals(shared.getEnabled()) || !"normal".equals(shared.getWork_mode()) || !connections.matchesConfiguration(shared))throw new WcsException(409,"共享网关连接未就绪，请先启动共享网关采集");
                if(!payload.isEmpty())throw new WcsException(4223,"读取协议不接受写参数");
                control.checkpoint();control.progress("executing_protocol");
                var grouped=connections.responsePayload(shared.getId());var flattened=new LinkedHashMap<String,Object>();
                for(var p:selected(app,node).points())if("response".equals(p.getDirection()) && "business".equals(p.getPoint_scope())) {
                    Object value=null;
                    for(var group:grouped.values())if(group instanceof Map<?,?> m && m.get("values") instanceof Map<?,?> values && values.containsKey(p.getField_name()))value=values.get(p.getField_name());
                    flattened.put(p.getField_name(),value);
                }
                timeout(deadline);return contracts.validateResponse(app,flattened);
            }
            if(!connections.matchesConfiguration(app))throw new WcsException(409,"应用连接未就绪或配置代次不匹配");
            control.checkpoint();deadline=System.nanoTime()+number(node.getOrDefault("timeoutMs",60000))*1000000;control.progress("executing_protocol");
            var selected=selected(app,node);
            if("robot_manager".equals(app.getAdapter_type())) {
                if("read".equals(node.get("operation")))return contracts.validateResponse(selected,connections.withRobotManager(appId,a->a.readDevice(selected.points())));
                var normalized=contracts.validatePayload(selected,payload);String action=com.cayleywcs.adapter.rm.RmProtocolCatalog.operation(selected.points());
                long wait=number(node.getOrDefault("navigationTimeoutMs",0));if(wait<=0)wait=300000;
                long duration=wait;
                var adapter=connections.withRobotManager(appId,a->a);
                var request=new ExecutionPause.Request(action,UUID.randomUUID().toString(),Objects.toString(normalized.get("station"),""));
                var result=adapter.execute(action,normalized,request.requestId(),duration,stop);
                while (!result.isDone()) {
                    stop.checkpoint();
                    control.checkStopping();
                    control.progress(action.equals("navigate")?"agv_rm_navigation":"rm_waiting_lift");
                    if (stop.attempted()) motionCheckpoint(control,stop,adapter,request);
                    sleep();
                }
                safe.set(true);
                try{return contracts.validateResponse(selected,result.join());}
                catch(java.util.concurrent.CompletionException ex){if(ex.getCause() instanceof com.cayleywcs.adapter.rm.RobotManagerAdapter.RmFailure failure)throw new Failure(failure.code,failure.source,failure.getMessage());throw ex;}
            }
            if("read".equals(node.get("operation"))) {
                if(!payload.isEmpty())throw new WcsException(4223,"读取协议不接受写参数");
                if("seer_agv".equals(app.getAdapter_type())) {
                    var raw=connections.withSeerNavigation(appId,adapter->adapter.readAll(selected.points()));
                    timeout(deadline);
                    var business=new LinkedHashMap<String,Object>();
                    for(var p:selected.points())if("business".equals(p.getPoint_scope()))business.put(p.getField_name(),raw.get(p.getField_name()));
                    var values=new LinkedHashMap<>(contracts.validateResponse(selected,business));
                    if(Boolean.TRUE.equals(node.get("includeRaw")))for(var p:selected.points())if("internal".equals(p.getPoint_scope()))values.put(p.getField_name(),raw.get(p.getField_name()));
                    if(Boolean.TRUE.equals(node.get("includeLastNavigationReceipt"))) {
                        var command=object(navigation.state(appId).get("lastCommand"));
                        values.put("nav_send_success",command.isEmpty() || Set.of("sending","unknown").contains(command.get("status"))?null:command.get("sent"));
                    }
                    return values;
                }
                return contracts.validateResponse(app,connections.responsePayload(appId));
            }
            var normalized=contracts.validatePayload(selected,payload);
            if("agv".equals(app.getDevice_type())) {
                if(!"seer_agv".equals(app.getAdapter_type()))throw new WcsException(4223,"该AGV执行适配器未实现");
                String station=String.valueOf(normalized.get(com.cayleywcs.adapter.seer.SeerPointCatalog.NAV_STATION));
                var adapter=connections.withSeerNavigation(appId,a->a);
                var baseline=connections.withSeerNavigation(appId,SeerTcpAdapter::navigationFeedback);
                if(!baseline.consistent())throw new Failure("AGV_STATE_CHANGING","engine","导航前状态正在变化，请核对后重新启动");
                var oldFaults=SeerNavigationTracker.faults(baseline.alarms());
                if(!oldFaults.isEmpty())throw new Failure(oldFaults.getFirst(),"application","设备存在故障，未发送导航",baseline.evidence());
                var tracker=new SeerNavigationTracker(station,baseline);
                String request=UUID.randomUUID().toString();
                navigationRequest=request;
                var result=navigation.send(new AgvNavigationService.Command(appId,selected.id(),app.getConfiguration_epoch(),request,station),()->safe.set(false),stop);
                if(!object(result.get("reconciliation")).isEmpty())control.reconciled(object(result.get("reconciliation")));
                if(!"accepted".equals(result.get("status"))) {
                    safe.set(Set.of("rejected","failed").contains(result.get("status")));
                    throw new Failure(Objects.toString(result.get("retCode"),"AGV_SEND_UNKNOWN"),result.get("retCode")==null?"engine":"application",Objects.toString(result.get("message"),"导航未受理"),result);
                }
                long arrivalTimeout=number(node.getOrDefault("navigationTimeoutMs",0));
                long arrivalDeadline=stop.activeTime()+arrivalTimeout*1000000;
                var pauseRequest=new ExecutionPause.Request("navigate",request,station);
                Map<String,Object> last=Map.of();
                while(true) {
                    stop.checkpoint();
                    control.checkStopping();
                    if(arrivalTimeout>0 && stop.activeTime()>arrivalDeadline)throw new Failure(tracker.observed()?"AGV_NAV_TIMEOUT":"AGV_NAV_UNCONFIRMED","engine",
                            tracker.observed()?"导航等待到站超时，保留占用，请核对车辆":"未观察到可关联本次导航的新状态，不能把上次到站当成本次成功",Map.of("acknowledgement",result,"feedback",last));
                    var feedback=connections.withSeerNavigation(appId,SeerTcpAdapter::navigationFeedback);last=feedback.evidence();
                    stop.checkpoint();
                    if(arrivalTimeout>0 && stop.activeTime()>arrivalDeadline)continue;
                    var outcome=tracker.observe(feedback,System.nanoTime());
                    if(outcome.errorCode()!=null) {
                        var evidence=new LinkedHashMap<String,Object>();evidence.put("acknowledgement",result);evidence.put("feedback",last);
                        if(tracker.confirmedFailure(feedback)) {
                            try {
                                navigation.acknowledge(new AgvNavigationService.Acknowledge(appId,request));
                                safe.set(true);evidence.put("navigationAcknowledged",true);
                            } catch(RuntimeException releaseFailure) {
                                evidence.put("releaseFailure",Objects.toString(releaseFailure.getMessage(),releaseFailure.getClass().getSimpleName()));
                            }
                        }
                        throw new Failure(outcome.errorCode(),outcome.errorSource(),outcome.message()
                                +(safe.get()?"；导航锁和应用占用已释放，可重新运行":"；车辆状态待核对，保留锁定"),evidence);
                    }
                    control.progress("agv_"+outcome.phase());
                    if(outcome.arrived()) {
                        navigation.acknowledge(new AgvNavigationService.Acknowledge(appId,request));safe.set(true);
                        var ack=object(result.get("response"));
                        return Map.of("ret_code",ack.get("ret_code"),"err_msg",Objects.toString(ack.get("err_msg"),""),"arrived",true,"task_status",4,
                                "target_id",station,"current_station",feedback.location().get("current_station"),"is_stop",true);
                    }
                    if (tracker.observed()) motionCheckpoint(control,stop,adapter,pauseRequest);
                    sleep();
                }
            }
            var t=new TaskEntity();t.setApp_id(appId);t.setTask_no("program-"+UUID.randomUUID());t.setPayload(normalized);
            stop.checkpoint();
            t=tasks.create(t);invocationId=t.getId();leases.invocation(appId,t.getId());TaskEntity invocation=t;safe.set(false);
            stop.onStop(connections.programStop(appId,new ExecutionStop.Request("execute",t.getTask_no())));
            while(true) {
                stop.checkpoint();
                timeout(deadline);
                coordinator.runTask(invocation,stop::beginDispatch,()->{
                    stop.checkpoint();
                    if(!execution.prepare(invocation))throw new WcsException(409,invocation.getHeld_reason());
                    handlers.find(app.getDevice_type()).orElseThrow(()->new WcsException(4223,"应用执行器未实现")).advance(invocation);
                    if(!tasks.save(invocation))throw new WcsException(409,"协议执行记录版本冲突");
                    execution.releaseIfCompleted(invocation);
                });
                control.progress(invocation.getHandshake_step());
                if(TaskStatus.FAILED.equals(invocation.getStatus()))throw new Failure(String.valueOf(invocation.getError_code()),invocation.getError_code()<0?"engine":"application","应用协议失败，错误码="+invocation.getError_code());
                if(TaskStatus.COMPLETED.equals(invocation.getStatus())) {safe.set(true);return object(invocation.getResult().get("payload"));}
                sleep();
            }
        } catch(com.cayleywcs.adapter.rm.RobotManagerAdapter.RmFailure ex) {
            throw new Failure(ex.code,ex.source,ex.getMessage());
        } catch(com.cayleywcs.adapter.ProtocolException ex) {
            throw new Failure(String.valueOf(ex.getCode()),ex.getCause() instanceof SeerQuerySession.RemoteError?"application":"protocol",ex.getMessage(),ex.details());
        } finally {
            try {
                var outcome=stop.finish();
                if (outcome!=null) {
                    safe.set(false);
                    var evidence=new LinkedHashMap<>(outcome.evidence());
                    evidence.put("appId",appId);
                    evidence.put("stopConfirmed",outcome.confirmed());
                    if (!outcome.confirmed()) throw new Failure(outcome.code(),outcome.source(),outcome.message()+"，停止结果待核对",evidence);
                    if (navigationRequest!=null && !Boolean.FALSE.equals(outcome.evidence().get("dispatched"))) {
                        navigation.acknowledgeStopped(new AgvNavigationService.Acknowledge(appId,navigationRequest));
                    }
                    if (invocationId!=null) leases.releaseStopped(leaseAppId,run,invocationId);
                    safe.set(true);
                    throw new Failure("CANCELLED","engine",outcome.message(),evidence);
                }
            } finally {
                if(safe.get())leases.release(leaseAppId,run);else leases.uncertain(leaseAppId,run);
                leases.leave();
            }
        }
    }
    private static void motionCheckpoint(Control control,ExecutionStop.Scope scope,ProtocolAdapter adapter,ExecutionPause.Request request) {
        if (adapter.supportsPause(request.operation())) {
            control.motionCheckpoint(scope,pause->pause?adapter.pauseExecution(request,scope::dispatchControl):adapter.resumeExecution(request,scope::dispatchControl));
        }
    }
    private boolean acquire(long appId,String run,long tenant,Map<String,Object> node,Control control) {
        try {return leases.acquire(appId,run,text(node,"id"));}
        catch(Failure blocked) {
            if(!"APPLICATION_RECONCILIATION_REQUIRED".equals(blocked.code))throw blocked;
            var app=required(appId,tenant);
            if(!"execute".equals(node.get("operation")))throw blocked;
            validateNode(node,tenant);
            try {
                control.progress("reconciling_application");
                if("seer_agv".equals(app.getAdapter_type()))reconcileNavigation(app,Objects.toString(blocked.details.get("blockingRunId")),control);
                else reconcileIdleLease(app,Objects.toString(blocked.details.get("blockingRunId")),control);
            } catch(RuntimeException ex) {
                var evidence=new LinkedHashMap<>(blocked.details);
                evidence.put("reconciliationError",Objects.toString(ex.getMessage(),ex.getClass().getSimpleName()));
                if(ex instanceof com.cayleywcs.adapter.ProtocolException protocol)evidence.put("reconciliationEvidence",protocol.details());
                throw new Failure(blocked.code,blocked.source,"历史运行暂不能自动释放："+ex.getMessage()+"；本次协议未发送",evidence);
            }
            return leases.acquire(appId,run,text(node,"id"));
        }
    }
    private void reconcileNavigation(ApplicationEntity app,String previousRun,Control control) {
        var evidence=navigationReconciler.reconcile(app,previousRun,
                request->navigation.acknowledge(new AgvNavigationService.Acknowledge(app.getId(),request)),null);
        if(!evidence.isEmpty())control.reconciled(evidence);
    }
    private void reconcileIdleLease(ApplicationEntity app,String previousRun,Control control) {
        if(!Boolean.TRUE.equals(app.getEnabled()) || !"normal".equals(app.getWork_mode()) || !connections.matchesConfiguration(app))throw new WcsException(409,"应用连接或配置未就绪");
        var holders=jdbc.queryForList("select l.node_id,l.invocation_id,r.state,r.finished_at from wcs_program_app_lease l join wcs_program_run r on r.id=l.run_id where l.app_id=? and l.run_id=? and r.tenant_id=?",app.getId(),previousRun,app.getTenant_id());
        if(holders.isEmpty())return;var holder=holders.getFirst();
        if(holder.get("finished_at")==null || !Set.of("failed","cancelled","interrupted").contains(holder.get("state")))throw new WcsException(409,"原运行尚未结束，不能解除当前运行占用");
        var feedback=connections.confirmExecutionIdle(app.getId());
        Object invocation=holder.get("invocation_id");leases.reconcileIdle(app.getId(),previousRun,invocation==null?null:number(invocation));
        control.reconciled(Map.of("appId",app.getId(),"previousRunId",previousRun,"previousNodeId",holder.get("node_id"),"feedback",feedback.evidence(),"historyPreserved",true,"automaticResend",false));
    }
    public void release(long appId,String run,long tenant) {
        coordinator.exclusive(appId,()->{
            var app=required(appId,tenant);
            var rows=jdbc.queryForList("select r.finished_at,l.invocation_id from wcs_program_app_lease l join wcs_program_run r on r.id=l.run_id where l.app_id=? and l.run_id=?",appId,run);
            if(rows.isEmpty())return null;if(rows.getFirst().get("finished_at")==null)throw new WcsException(409,"运行未结束，不能释放应用");
            if("seer_agv".equals(app.getAdapter_type())) {
                reconcileNavigation(app,run,new Control(){public void checkpoint(){}public void progress(String step){}});return null;
            }
            connections.confirmExecutionIdle(appId);
            Object invocation=rows.getFirst().get("invocation_id");leases.reconcileIdle(appId,run,invocation==null?null:number(invocation));return null;
        });
    }
    private static void sleep(){try{Thread.sleep(100);}catch(InterruptedException e){Thread.currentThread().interrupt();throw new Failure("INTERRUPTED","engine","协议执行被中断，需核对实物");}}
    private static void timeout(long deadline){if(System.nanoTime()>deadline)throw new Failure("PROTOCOL_TIMEOUT","engine","协议执行/应用等待超时，禁止自动重发");}
}
