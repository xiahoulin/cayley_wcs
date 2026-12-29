package com.cayleywcs.program;

import static com.cayleywcs.program.ProgramJson.*;
import com.cayleywcs.application.entity.ApplicationEntity;
import com.cayleywcs.application.mapper.ApplicationMapper;
import com.cayleywcs.adapter.ExecutionPause;
import com.cayleywcs.adapter.ProtocolRecovery;
import com.cayleywcs.adapter.ProtocolTimeout;
import com.cayleywcs.adapter.ExecutionStop;
import com.cayleywcs.adapter.ProtocolAdapter;
import com.cayleywcs.adapter.seer.*;
import com.cayleywcs.common.exception.WcsException;
import com.cayleywcs.connection.*;
import com.cayleywcs.device.DeviceHandlerRegistry;
import com.cayleywcs.device.agv.AgvNavigationService;
import com.cayleywcs.faultcode.FaultCodeResolver;
import com.cayleywcs.faultcode.FaultInfo;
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
        default boolean mayRestartNavigation(long appId,String previousRun) {return false;}
        default Map<String,Object> confirmedNavigationRestart(){return Map.of();}
        void progress(String step);
        default void motionCheckpoint(ExecutionStop.Scope scope,java.util.function.Function<Boolean,ExecutionPause.Result> command) { }
        default void reconciled(Map<String,Object> evidence) { }
        default void beforeMovement() { }
        default void completedMovement(Map<String,Object> evidence) { }
    }
    @org.springframework.beans.factory.annotation.Autowired private ProgramExecutionOwner executorOwner;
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
    private final FaultCodeResolver faultCodes;
    @org.springframework.beans.factory.annotation.Autowired private com.cayleywcs.device.agv.SeerProtocolService seerProtocols;
    @org.springframework.beans.factory.annotation.Autowired private com.cayleywcs.binding.BindingService bindings;
    public ProgramProtocolExecutor(ApplicationMapper apps,ProtocolContractService contracts,ConnectionManager connections,
            DeviceExecutionCoordinator coordinator,DeviceHandlerRegistry handlers,TaskService tasks,TaskExecutionService execution,
            ProgramApplicationLease leases,AgvNavigationService navigation,JdbcTemplate jdbc,ProgramNavigationReconciler navigationReconciler,
            FaultCodeResolver faultCodes) {
        this.apps=apps;this.contracts=contracts;this.connections=connections;this.coordinator=coordinator;
        this.handlers=handlers;this.tasks=tasks;this.execution=execution;this.leases=leases;this.navigation=navigation;this.jdbc=jdbc;this.navigationReconciler=navigationReconciler;
        this.faultCodes=faultCodes;
    }
    public List<Map<String,Object>> catalog(long tenant) {
        var rows=jdbc.queryForList("select a.id as app_id,a.app_name,a.merged_into_app_id,a.direction,a.device_type,a.enabled,a.protocol_id as active_protocol_id,p.id as protocol_id,p.timeout_ms,p.protocol_name,p.timeout_ms,p.lifecycle_state,p.status,p.function_api from wcs_application a join wcs_protocol p on p.app_id=a.id where a.tenant_id=? and a.is_valid=true and p.is_valid=true and p.superseded=false order by a.id,p.id",tenant);
        for(var row:rows) {

            var app=apps.selectById(number(row.get("app_id")));String reason="";
            var protocol=row.get("protocol_id");
            boolean current=Objects.equals(number(protocol),app.getProtocol_id());
            if(!"downstream".equals(app.getDirection()))reason="上位入站协议不可作为设备执行节点";
            else if(!Boolean.TRUE.equals(app.getEnabled()))reason="应用已停用";
            else if(!"published".equals(row.get("lifecycle_state")))reason="协议点位尚未配置完整";
            else if(!"enabled".equals(row.get("status")))reason="协议已停用";
            else if(!current && !Set.of("seer_agv","robot_manager").contains(app.getAdapter_type()))reason="不是应用当前选用的协议";
            if("published".equals(row.get("lifecycle_state")))try {
                var snap=contracts.resolveProtocol(number(protocol),com.cayleywcs.protocol.contract.DevicePointTemplates.template(app.getDevice_type()));
                var inputs=snap.points().stream().filter(p->"business".equals(p.getPoint_scope()) && "request".equals(p.getDirection())).toList();
                var outputs=snap.points().stream().filter(p->"business".equals(p.getPoint_scope()) && "response".equals(p.getDirection())).toList();
                boolean seer="seer_agv".equals(app.getAdapter_type());
                if("robot_manager".equals(app.getAdapter_type())) {
                    row.put("adapter_type","robot_manager");
                    String action=com.cayleywcs.adapter.rm.RmProtocolCatalog.operation(snap.points());String operation=action.equals("collect")?"read":"execute";
                    row.put("operations",List.of(operation));row.put("inputs",inputs);row.put("outputs",outputs);
                    String description=switch(action){
                        case "collect" -> "经RM采集所选设备的实时点位。";
                        case "navigate" -> "重连后 RM 自动核对原导航。确认到站后继续下一步，在途时继续等待，仅确认未执行且通过安全检查后自动重发。";
                        default -> "RM只下发一次，等待到位或原生错误后返回。";
                    };
                    row.put("operation_schemas",Map.of(operation,Map.of("label",action.equals("collect")?"采集RM机器人":action.equals("navigate")?"导航并等待到位":"顶升并等待到位","inputs",inputs,"outputs",outputs,"description",description)));
                    row.put("reason",reason);row.put("available",reason.isEmpty());continue;
                }
                if(seer) {
                    var selected=seerProtocols.selected(app,number(protocol));int api=SeerFunctionCatalog.api(selected.points());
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
        long id=number(node.get("protocolId"));
        if(jdbc.queryForList("select id from wcs_protocol where id=? and app_id=? and tenant_id=? and is_valid=true and superseded=false and lifecycle_state='published' and status='enabled'",Long.class,id,app.getId(),app.getTenant_id()).isEmpty())
            throw new WcsException(4223,"任务节点的协议不可用或不属于该应用");
        if("seer_agv".equals(app.getAdapter_type()))return seerProtocols.selected(app,id);
        if("robot_manager".equals(app.getAdapter_type()))return contracts.resolveProtocol(id,"agv");
        if(!Objects.equals(app.getProtocol_id(),id))throw new WcsException(409,"任务节点的协议不是应用当前选用的协议");
        return contracts.resolve(app);
    }
    private ApplicationEntity required(long app,long tenant) {
        var a=apps.selectById(app);if(a==null || !Boolean.TRUE.equals(a.getIs_valid()) || !Objects.equals(a.getTenant_id(),tenant))throw new WcsException(404,"应用不存在");return a;
    }
    private void assertOpenNode(long tenant, OpenProgramRepository.Work work, Map<String,Object> node) {
        var app=required(number(node.get("appId")), tenant);
        var upstream=required(work.owner(),tenant);
        if (work.tenant()!=tenant || !Boolean.TRUE.equals(upstream.getEnabled()) || !"upstream".equals(upstream.getDirection()))
            throw new Failure("STEP_CALLER_UNAVAILABLE","engine","任务调用应用不可用");
        boolean read="read".equals(node.get("operation"));
        if (!"PROGRAM".equals(work.mode()) && (read
                ? !bindings.isGranted(work.owner(),app.getId(),tenant)
                : !bindings.isAllowed(work.owner(),app.getId(),tenant)))
            throw new Failure("STEP_ACCESS_REVOKED","engine","当前应用无权运行此设备步骤");
        var selected=selected(app,node);
        if (!Objects.equals(selected.protocolId(),number(node.get("protocolId"))))
            throw new Failure("STEP_PROTOCOL_CHANGED","engine","设备当前选用的协议与任务不符");
        if (!read && node.get("bindingFingerprint")!=null
                && !Objects.equals(node.get("bindingFingerprint"),contracts.requireMatch(upstream,app).fingerprint()))
            throw new Failure("STEP_BINDING_CHANGED","engine","受理后设备点位已变更");
        if (read && Boolean.TRUE.equals(node.get("includeRaw")))
            throw new Failure("STEP_RAW_READ_DENIED","engine","应用任务仅能读取业务点位");
    }

    public boolean supportsMidStepControl(long tenant, Map<String,Object> node, String action) {
        if (!"execute".equals(node.get("operation"))) return false;
        var app=required(number(node.get("appId")),tenant);
        if ("seer_agv".equals(app.getAdapter_type()))return true;
        var contract=selected(app,node);
        if ("robot_manager".equals(app.getAdapter_type()))
            return "stop".equals(action) || "navigate".equals(com.cayleywcs.adapter.rm.RmProtocolCatalog.operation(contract.points()));
        if (!"stop".equals(action)) return false;
        return "sim".equals(contract.protocolType()) || contract.points().stream().anyMatch(p->
                "cmd_Stop".equals(p.getField_name()) && "request".equals(p.getDirection())
                        && "internal".equals(p.getPoint_scope()) && p.getConstraints()!=null
                        && p.getConstraints().containsKey("stop_value"));
    }
    public Map<String,Object> execute(String run,long tenant,Map<String,Object> node,Map<String,Object> payload,Control control,ExecutionStop.Scope stop) {
        return execute(run,tenant,node,payload,control,stop,null,null);
    }
    public Map<String,Object> execute(String run,long tenant,Map<String,Object> node,Map<String,Object> payload,
            Control control,ExecutionStop.Scope stop,OpenProgramRepository.Work work,Long directId) {
        long appId=number(node.get("appId"));
        var app=required(appId,tenant);var contract=selected(app,node);
        if("execute".equals(node.get("operation"))){
            try{leases.assertWritableRoute(appId);}
            catch(ProgramApplicationLease.RouteConflict e){
                throw new Failure(e.code,"engine",e.getMessage(),Map.of("appId",appId,"sent",false));
            }
        }
        boolean direct=directId!=null && work!=null && "DIRECT".equals(work.mode());
        Integer configured=direct && node.get("acceptedProtocolTimeoutMs") instanceof Number n ? n.intValue()
                :jdbc.queryForObject("select timeout_ms from wcs_protocol where id=? and app_id=? and tenant_id=? and is_valid=true",Integer.class,number(node.get("protocolId")),appId,tenant);
        Integer override=!direct && node.get("timeoutMs") instanceof Number n?n.intValue():null;
        int timeoutMs=ProtocolTimeout.resolve(configured,override);stop.protocolBudget(timeoutMs);
        String operationId=UUID.randomUUID().toString();
        var base=new LinkedHashMap<String,Object>();
        base.put("operationId",operationId);base.put("appId",appId);base.put("configurationEpoch",app.getConfiguration_epoch());base.put("nodeId",text(node,"id"));
        base.put("protocolId",node.get("protocolId"));base.put("timeoutMs",timeoutMs);base.put("timeoutSource",override==null?"PROTOCOL":"STEP");
        if("robot_manager".equals(app.getAdapter_type()) && "execute".equals(node.get("operation"))){
            base.put("rmRecovery",Map.of("action",com.cayleywcs.adapter.rm.RmProtocolCatalog.operation(contract.points()),
                    "inputs",contracts.validatePayload(contract,payload),"configurationEpoch",app.getConfiguration_epoch()));
        }
        java.util.function.Consumer<Map<String,Object>> record=state->{
            var detail=new LinkedHashMap<String,Object>(base);detail.putAll(state);
            if(jdbc.update("update wcs_program_run set protocol_operation=?,state_version=state_version+1,updated_at=? where id=? and tenant_id=? and finished_at is null",encode(detail),System.currentTimeMillis(),run,tenant)!=1)
                throw new Failure("OPERATION_OWNER_LOST","engine","当前执行不再持有运行记录，禁止设备写入");
        };
        record.accept(Map.of("phase","IN_PROGRESS"));
        var recovery=new ProtocolRecovery(timeoutMs,record);
        boolean motion="execute".equals(node.get("operation"));
        recovery.allowAutoContinue(!motion || "sim".equals(contract.protocolType()) || "robot_manager".equals(app.getAdapter_type())
                || Boolean.TRUE.equals(object(app.getConn_params()).get("recoverySiteAccepted")) && !text(object(app.getConn_params()),"recoverySiteEvidence").isBlank());
        try(var binding=ProtocolRecovery.classifier(code->{var info=faultCodes.resolveApplication(appId,code);return info.known()?info.level():"unknown";})){
            return ProtocolTimeout.withValue(timeoutMs,()->executeManaged(run,tenant,node,payload,control,stop,work,directId,appId,timeoutMs,operationId,recovery,record,base));
        }
    }
    private Map<String,Object> executeManaged(String run,long tenant,Map<String,Object> node,Map<String,Object> payload,Control control,ExecutionStop.Scope stop,
            OpenProgramRepository.Work work,Long directId,long appId,int timeoutMs,String operationId,ProtocolRecovery recovery,java.util.function.Consumer<Map<String,Object>> record,Map<String,Object> identity){
        executorOwner.assertLive();var protectiveStop=new AtomicBoolean(false);
        long leaseAppId=Optional.ofNullable(required(appId,tenant).getMerged_into_app_id()).orElse(appId);
        while(true) {
            control.checkpoint();
            if(coordinator.exclusive(leaseAppId,()->acquire(leaseAppId,run,tenant,node,control,stop)))break;
            control.progress("waiting_application");sleep();
            // Queuing behind healthy work does not consume the device exception budget.
        }
        leases.enter(run);var safe=new AtomicBoolean(true);
        String navigationRequest=null;
        Long invocationId=null;
        try {
            validateNode(node,tenant);var app=required(appId,tenant);
            if (work != null) assertOpenNode(tenant,work,node);
            if(!Boolean.TRUE.equals(app.getEnabled()) || !"normal".equals(app.getWork_mode()))throw new WcsException(409,"应用停用或处于维护/暂停状态");
            if(app.getMerged_into_app_id()!=null && "read".equals(node.get("operation"))) {
                var shared=required(app.getMerged_into_app_id(),tenant);
                if(!Boolean.TRUE.equals(shared.getEnabled()) || !"normal".equals(shared.getWork_mode()))throw new WcsException(409,"共享网关应用已停用或维护");
                if(!payload.isEmpty())throw new WcsException(4223,"读取协议不接受写参数");
                control.checkpoint();control.progress("executing_protocol");
                return observe(recovery,control,stop,()->{if(!connections.matchesConfiguration(shared))ProtocolRecovery.anomaly("CONNECTION_UNAVAILABLE","共享网关连接未就绪");
                var grouped=connections.responsePayload(shared.getId());var flattened=new LinkedHashMap<String,Object>();
                for(var p:selected(app,node).points())if("response".equals(p.getDirection()) && "business".equals(p.getPoint_scope())) {
                    Object value=null;
                    for(var group:grouped.values())if(group instanceof Map<?,?> m && m.get("values") instanceof Map<?,?> values && values.containsKey(p.getField_name()))value=values.get(p.getField_name());
                    if(value==null)ProtocolRecovery.anomaly("REQUIRED_FEEDBACK_MISSING","缺少 "+p.getField_name());
                    flattened.put(p.getField_name(),value);
                }
                return contracts.validateResponse(app,flattened);});
            }
            observe(recovery,control,stop,false,()->{if(!connections.matchesConfiguration(app))ProtocolRecovery.anomaly("CONNECTION_UNAVAILABLE","应用连接未就绪或配置代次不匹配");return true;});
            control.checkpoint();control.progress("executing_protocol");
            var selected=selected(app,node);
            if("robot_manager".equals(app.getAdapter_type())) {
                if("read".equals(node.get("operation")))return observe(recovery,control,stop,()->contracts.validateResponse(selected,connections.withRobotManager(appId,a->a.readDevice(selected.points()))));
                var normalized=contracts.validatePayload(selected,payload);String action=com.cayleywcs.adapter.rm.RmProtocolCatalog.operation(selected.points());
                long duration=timeoutMs;
                var adapter=observe(recovery,control,stop,()->{checkConfiguredFeedback(appId);return connections.withRobotManager(appId,a->a);});
                var request=new ExecutionPause.Request(action,operationId,Objects.toString(normalized.get("station"),""));
                executorOwner.assertLive();control.beforeMovement();
                safe.set(false);
                var result=adapter.executeTracked(action,normalized,request.requestId(),duration,stop);
                Map<String,Object> lastRemote=Map.of();
                while (!result.isDone()) {
                    stop.checkpoint();
                    control.checkStopping();
                    var remote=adapter.recoveryStatus(operationId);
                    if(!remote.isEmpty() && (!Objects.equals(lastRemote.get("phase"),remote.get("phase"))
                            || !Objects.equals(lastRemote.get("attempt"),remote.get("attempt"))
                            || !Objects.equals(lastRemote.get("reason"),remote.get("reason"))
                            || !Objects.equals(lastRemote.get("rmError"),remote.get("rmError")))){
                        var view=new LinkedHashMap<String,Object>();view.put("phase",remote.get("phase"));
                        if(remote.get("attempt")!=null)view.put("attempt",remote.get("attempt"));
                        if(remote.get("reason")!=null)view.put("reason",remote.get("reason"));
                        if(remote.get("rmError") instanceof Map<?,?> error&&!error.isEmpty())view.put("rmError",error);
                        if("WAITING_RECOVERY".equals(remote.get("phase")) && remote.get("remaining_ms") instanceof Number left){
                            long now=System.currentTimeMillis(),end=now+Math.min(timeoutMs,Math.max(0,left.longValue()));
                            if("WAITING_RECOVERY".equals(lastRemote.get("phase")) && lastRemote.get("deadlineAt") instanceof Number previous)end=Math.min(end,previous.longValue());
                            view.put("startedAt",end-timeoutMs);view.put("deadlineAt",end);
                        }
                        record.accept(view);lastRemote=view;
                    }
                    control.progress("WAITING_RECOVERY".equals(remote.get("phase"))?"waiting_recovery":action.equals("navigate")?"agv_rm_navigation":"rm_waiting_lift");
                    if (stop.attempted()) motionCheckpoint(control,stop,adapter,request);
                    sleep();
                }
                try {
                    var confirmed=result.join();
                    var response=contracts.validateResponse(selected,confirmed.response());
                    if(confirmed.attempt()!=null)record.accept(Map.of("phase","SUCCEEDED","attempt",confirmed.attempt()));
                    control.completedMovement(response);safe.set(true);return response;
                }
                catch(java.util.concurrent.CompletionException ex){
                    if(!(ex.getCause() instanceof com.cayleywcs.adapter.rm.RobotManagerAdapter.RmFailure failure))throw ex;
                    throw rmFailure(failure,operationId,lastRemote,record);
                }
            }
            if("read".equals(node.get("operation"))) {
                if(!payload.isEmpty())throw new WcsException(4223,"读取协议不接受写参数");
                if("seer_agv".equals(app.getAdapter_type())) {
                    var raw=observe(recovery,control,stop,()->{checkConfiguredFeedback(appId);return connections.withSeerNavigation(appId,adapter->adapter.readAll(selected.points()));});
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
                return observe(recovery,control,stop,()->{checkConfiguredFeedback(appId);return contracts.validateResponse(app,connections.responsePayload(appId));});
            }
            var normalized=contracts.validatePayload(selected,payload);
            if("agv".equals(app.getDevice_type())) {
                if(!"seer_agv".equals(app.getAdapter_type()))throw new WcsException(4223,"该AGV执行适配器未实现");
                String station=String.valueOf(normalized.get(com.cayleywcs.adapter.seer.SeerPointCatalog.NAV_STATION));
                var baseline=observe(recovery,control,stop,()->{var f=connections.withSeerNavigation(appId,SeerTcpAdapter::navigationPreflight);if(!f.consistent())ProtocolRecovery.anomaly("AGV_STATE_CHANGING","导航前状态正在变化");return f;});
                var adapter=connections.withSeerNavigation(appId,a->a);
                var tracker=new SeerNavigationTracker(station,baseline);
                String request=operationId;
                navigationRequest=request;
                long requestStart=recovery.now();
                var result=navigation.send(new AgvNavigationService.Command(appId,selected.id(),app.getConfiguration_epoch(),request,station),()->{executorOwner.assertLive();control.beforeMovement();safe.set(false);},stop);
                if(!object(result.get("reconciliation")).isEmpty())control.reconciled(object(result.get("reconciliation")));
                boolean uncertainAck="unknown".equals(result.get("status"));
                if(uncertainAck)recovery.signal(new ProtocolRecovery.Observation("AGV_SEND_UNKNOWN","unknown","原导航应答不明，只读核对"),requestStart);
                if(!"accepted".equals(result.get("status")) && !uncertainAck) {
                    safe.set(Set.of("rejected","failed").contains(result.get("status")));
                    throw new Failure(Objects.toString(result.get("retCode"),"AGV_SEND_UNKNOWN"),result.get("retCode")==null?"engine":"application",Objects.toString(result.get("message"),"导航未受理"),result);
                }
                // Healthy navigation has no total execution deadline.
                var pauseRequest=new ExecutionPause.Request("navigate",request,station);
                Map<String,Object> last=Map.of();
                String observedTaskId="";
                while(true) {
                    stop.checkpoint();
                    control.checkStopping();
                    final String original=observedTaskId;
                    var assessment=new java.util.concurrent.atomic.AtomicReference<SeerNavigationTracker.Outcome>();
                    var feedback=observe(recovery,control,stop,()->{
                        var f=connections.withSeerNavigation(appId,SeerTcpAdapter::navigationPreflight);
                        if(uncertainAck && (!tracker.observed() && (!f.matchesRoute(station) || !Set.of(1,2,3).contains(f.status()) || !(f.navigation().get("task_id") instanceof String id) || id.isBlank() || Set.of("0","-1").contains(id) || id.equals(baseline.navigation().get("task_id")))))
                            ProtocolRecovery.anomaly("AGV_SEND_UNKNOWN","应答丢失且无法核实本次原生导航编号");
                        if(!f.consistent() || recovery.waiting() && !f.matchesRoute(station) || !tracker.recognizesGeneration(f,original))
                            ProtocolRecovery.anomaly("AGV_OWNER_UNCONFIRMED","原导航反馈或归属未确认");
                        if(Set.of(5,6).contains(f.status()) && f.matchesRoute(station))ProtocolRecovery.anomaly("AGV_TERMINAL_UNCONFIRMED","设备报告原导航已失败或取消，等待核对");
                        var sample=tracker.observe(f,recovery.now());
                        if("confirming".equals(sample.phase()))ProtocolRecovery.anomaly("AGV_NAV_UNCONFIRMED","尚未取得本次导航受理后的变化，不能以旧到站反馈完成");
                        assessment.set(sample);return f;
                    });
                    last=feedback.evidence();stop.checkpoint();
                    var outcome=assessment.get();
                    if(observedTaskId.isEmpty() && tracker.observed() && feedback.matchesRoute(station)
                            && Set.of(1,2,3).contains(feedback.status()) && feedback.navigation().get("task_id") instanceof String nativeId && !nativeId.isBlank() && !Set.of("0","-1").contains(nativeId))
                        {observedTaskId=nativeId;identity.put("nativeNavigationId",nativeId);identity.put("station",station);record.accept(Map.of("phase","IN_PROGRESS"));}
                    if(outcome.errorCode()!=null) {
                        var evidence=new LinkedHashMap<String,Object>();evidence.put("acknowledgement",result);evidence.put("feedback",last);
                        evidence.put("observedTaskId",observedTaskId);
                        evidence.put("navigationObserved",tracker.observed());
                        if(tracker.confirmedFailure(feedback)) {
                            try {
                                navigation.acknowledge(new AgvNavigationService.Acknowledge(appId,request));
                                safe.set(true);evidence.put("navigationAcknowledged",true);
                            } catch(RuntimeException releaseFailure) {
                                evidence.put("releaseFailure",Objects.toString(releaseFailure.getMessage(),releaseFailure.getClass().getSimpleName()));
                            }
                        }
                        String status=safe.get()?"导航锁和应用占用已释放，可重新运行":"车辆状态待核对，保留锁定";
                        if("application".equals(outcome.errorSource()))
                            throw navigationFailure(appId,outcome.errorCode(),"application","导航期间设备报警",
                                    SeerNavigationTracker.faults(feedback.alarms()),status,evidence);
                        throw new Failure(outcome.errorCode(),outcome.errorSource(),outcome.message()+"；"+status,evidence);
                    }
                    control.progress("agv_"+outcome.phase());
                    if(outcome.arrived()) {
                        navigation.acknowledge(new AgvNavigationService.Acknowledge(appId,request));safe.set(true);
                        var ack=object(result.get("response"));
                        var response=new LinkedHashMap<String,Object>();
                        response.put("ret_code",ack.get("ret_code"));response.put("err_msg",Objects.toString(ack.get("err_msg"),""));
                        response.put("arrived",true);response.put("task_status",4);response.put("target_id",station);
                        response.put("current_station",feedback.location().get("current_station"));response.put("is_stop",true);
                        control.completedMovement(response);
                        return response;
                    }
                    if (tracker.observed()) motionCheckpoint(control,stop,adapter,pauseRequest);
                    sleep();
                }
            }
            var t=new TaskEntity();t.setApp_id(appId);t.setTask_no("program-"+UUID.randomUUID());t.setPayload(normalized);
            if (work!=null && node.get("bindingFingerprint")!=null)t.setContract_fingerprint(text(node,"bindingFingerprint"));
            stop.checkpoint();
            if (directId != null) t=tasks.getById(directId);
            else if (work == null) {t.setIdempotency_scope("operator:run:"+run);t=tasks.create(t);}
            else t=tasks.createForProgramStep(t,work.owner(),tenant,work.runId());
            invocationId=t.getId();leases.invocation(appId,t.getId());identity.put("invocationId",invocationId);
            if(t.getNative_task_num()!=null)identity.put("nativeTaskNum",t.getNative_task_num());record.accept(Map.of("phase","IN_PROGRESS"));TaskEntity invocation=t;safe.set(false);
            var wrote=new AtomicBoolean(false);safe.set(true);
            stop.onStop(connections.programStop(appId,new ExecutionStop.Request("execute",t.getTask_no())));
            while(true) {
                stop.checkpoint();
                observe(recovery,control,stop,()->{
                checkConfiguredFeedback(appId);
                recovery.guardAutomaticContinuation();
                coordinator.runTask(invocation,()->{executorOwner.assertLive();recovery.check();recovery.guardAutomaticContinuation();stop.beginDispatch();if(wrote.compareAndSet(false,true)){control.beforeMovement();safe.set(false);}},()->{
                    stop.checkpoint();
                    if(!execution.prepare(invocation))throw new WcsException(409,invocation.getHeld_reason());
                    handlers.find(app.getDevice_type()).orElseThrow(()->new WcsException(4223,"应用执行器未实现")).advance(invocation);
                    if(!tasks.save(invocation))throw new WcsException(409,"协议执行记录版本冲突");
                    execution.releaseIfCompleted(invocation);
                });return true;});
                control.progress(invocation.getHandshake_step());
                if(TaskStatus.FAILED.equals(invocation.getStatus()))throw invocationFailure(app,selected,invocation);
                if(TaskStatus.COMPLETED.equals(invocation.getStatus())) {
                    safe.set(true);
                    var response=object(invocation.getResult().get("payload"));
                    control.completedMovement(Map.of("deviceAppId",appId,"taskId",invocation.getId(),
                            "quality","good","payload",response,"request",normalized,"nativeTaskNum",invocation.getNative_task_num()));
                    return response;
                }
                sleep();
            }
        } catch(ProtocolRecovery.Expired | ProtocolRecovery.Abnormal ex){
            var cause=ex instanceof ProtocolRecovery.Expired x?x.observation:((ProtocolRecovery.Abnormal)ex).observation;
            protectiveStop.set(true);
            if(stop.attempted()){safe.set(false);stop.request();leases.uncertain(leaseAppId,run);}
            recovery.terminal(ex instanceof ProtocolRecovery.Expired?"EXCEPTION_TIMEOUT":"SERIOUS_FAULT",stop.attempted() || !safe.get());
            if(invocationId!=null && !stop.attempted())leases.failUnsent(leaseAppId,run,invocationId,ex.getMessage(),cause.code().matches("[0-9]+")?Long.valueOf(cause.code()):-1L);
            throw new Failure(ex instanceof ProtocolRecovery.Expired?"PROTOCOL_EXCEPTION_TIMEOUT":cause.code(),ex instanceof ProtocolRecovery.Expired?"engine":"application",ex.getMessage(),Map.of("rawCode",cause.code(),"severity",cause.severity(),"sent",stop.attempted(),"operationId",operationId));
        } catch(SeerTcpAdapter.NavigationSafetyFailure ex) {
            throw navigationSafetyFailure(appId,ex);
        } catch(com.cayleywcs.adapter.rm.RobotManagerAdapter.RmFailure ex) {
            throw rmFailure(ex,operationId,Map.of(),record);
        } catch(com.cayleywcs.adapter.ProtocolException ex) {
            throw new Failure(String.valueOf(ex.getCode()),ex.getCause() instanceof SeerQuerySession.RemoteError?"application":"protocol",ex.getMessage(),ex.details());
        } finally {
            try {
                var outcome=stop.finish();
                if(outcome!=null && !protectiveStop.get() && stop.requestedAtNanos()!=null && recovery.expiredAt(stop.requestedAtNanos())){
                    safe.set(!stop.attempted());recovery.terminal("EXCEPTION_TIMEOUT",stop.attempted());
                    throw new Failure("PROTOCOL_EXCEPTION_TIMEOUT","engine","停止受理时原异常段已超时",Map.of("stopConfirmed",outcome.confirmed(),"rawCode",recovery.reason().code(),"sent",stop.attempted()));
                }
                if (outcome!=null && !protectiveStop.get()) {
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
    static Failure rmFailure(com.cayleywcs.adapter.rm.RobotManagerAdapter.RmFailure failure,String operationId,
            Map<String,Object> previous,java.util.function.Consumer<Map<String,Object>> record) {
        var view=new LinkedHashMap<>(failure.recovery);
        view.putIfAbsent("phase","FAILED");
        // Preserve the first deadline and the final RM response even if both polls reported the same code.
        if(view.get("deadlineAt") instanceof Number end && previous.get("deadlineAt") instanceof Number first
                && first.longValue()<end.longValue()){
            view.put("deadlineAt",first);
            view.put("startedAt",previous.get("startedAt"));
        }
        view.put("rmError",failure.rmError);
        record.accept(view);
        var evidence=new LinkedHashMap<String,Object>();
        evidence.put("operationId",operationId);
        if(view.get("attempt")!=null)evidence.put("attempt",view.get("attempt"));
        evidence.put("rmError",failure.rmError);
        if(view.get("reason")!=null)evidence.put("PROTOCOL_EXCEPTION_TIMEOUT".equals(failure.code)?"rawCode":"recoveryReason",view.get("reason"));
        return new Failure(failure.code,failure.source,failure.getMessage(),evidence);
    }
    private Failure navigationSafetyFailure(long appId,SeerTcpAdapter.NavigationSafetyFailure failure) {
        String source=failure.nativeCodes.contains(failure.code)?"application":"engine";
        var evidence=new LinkedHashMap<>(failure.evidence);
        evidence.put("sent",false);
        return navigationFailure(appId,failure.code,source,failure.getMessage(),failure.nativeCodes,"本次导航未下发",evidence);
    }
    private Failure navigationFailure(long appId,String code,String source,String cause,List<String> nativeCodes,
            String status,Map<String,Object> evidence) {
        var details=new LinkedHashMap<>(evidence);
        details.put("appId",appId);
        String message=cause+"；"+status;
        if(!nativeCodes.isEmpty()) {
            var faults=nativeCodes.stream().map(value->faultCodes.resolveApplication(appId,Long.parseLong(value))).toList();
            details.put("deviceFaults",faults);
            var labels=faults.stream().map(f->f.code()+" "+f.name()).toList();
            message=cause+"（"+String.join("、",labels)+"）；"+status;
            var suggestions=faults.stream().map(FaultInfo::suggestion).filter(s->s!=null && !s.isBlank()).distinct().toList();
            if(!suggestions.isEmpty())message+="。"+String.join(" ",suggestions);
        }
        return new Failure(code,source,message,details);
    }
    static Failure invocationFailure(ApplicationEntity app,ProtocolContractService.Snapshot contract,TaskEntity task) {
        long raw=task.getError_code()==null?0:task.getError_code();
        boolean h5u=com.cayleywcs.adapter.ApplicationAdapterCatalog.H5U_STACKER.equals(app.getAdapter_type())
                && "opcua".equals(contract.protocolType()) && contract.points().stream().anyMatch(point->
                "status_ErrorCode".equals(point.getField_name()) && com.cayleywcs.adapter.plc4x.H5uStackerContract.isH5u(point));
        var details=Map.<String,Object>of("sent",Boolean.TRUE.equals(task.getPhysical_started()),"taskId",task.getId());
        if (h5u && raw==0)
            return new Failure("STACKER_HANDSHAKE_FAILED","engine","汇川任务握手失败，设备未返回故障码",details);
        String source=h5u || raw>=0?"application":"engine";
        return new Failure(Long.toString(raw),source,"应用协议失败，错误码="+raw,details);
    }
    private static void motionCheckpoint(Control control,ExecutionStop.Scope scope,ProtocolAdapter adapter,ExecutionPause.Request request) {
        if (adapter.supportsPause(request.operation())) {
            control.motionCheckpoint(scope,pause->pause?adapter.pauseExecution(request,scope::dispatchControl):adapter.resumeExecution(request,scope::dispatchControl));
        }
    }
    private boolean acquire(long appId,String run,long tenant,Map<String,Object> node,Control control,ExecutionStop.Scope stop) {
        var confirmation=control.confirmedNavigationRestart();
        boolean confirming=!confirmation.isEmpty() && number(confirmation.get("appId"))==appId;
        if(confirming && !Objects.equals(confirmation.get("nodeId"),node.get("id")))
            throw new WcsException(409,"程序执行步骤已变化，请重新核对导航取消确认");
        try {
            boolean acquired=leases.acquire(appId,run,text(node,"id"));
            if(confirming) {
                if(acquired)leases.release(appId,run);
                throw new WcsException(409,"原导航占用已变化，请重新核对现场");
            }
            return acquired;
        }
        catch(Failure blocked) {
            if(!"APPLICATION_RECONCILIATION_REQUIRED".equals(blocked.code))throw blocked;
            if(confirming && !Objects.equals(confirmation.getOrDefault("leaseRunId",confirmation.get("previousRunId")),blocked.details.get("blockingRunId")))
                throw new WcsException(409,"原导航占用已变化，请重新核对现场");
            var app=required(appId,tenant);
            if(!"execute".equals(node.get("operation")))throw blocked;
            validateNode(node,tenant);
            try {
                control.progress("reconciling_application");
                String previousRun=Objects.toString(blocked.details.get("blockingRunId"));
                if("seer_agv".equals(app.getAdapter_type()) && control.mayRestartNavigation(appId,previousRun)) {
                    var evidence=navigationReconciler.restart(app,previousRun,run,text(node,"id"),control.confirmedNavigationRestart(),
                            request->navigation.acknowledge(new AgvNavigationService.Acknowledge(appId,request)),stop);
                    if(!evidence.isEmpty()) {
                        try {control.reconciled(evidence);}
                        catch(RuntimeException ex){leases.release(appId,run);throw ex;}
                        return true;
                    }
                } else if("seer_agv".equals(app.getAdapter_type()))reconcileNavigation(app,previousRun,control);
                else reconcileIdleLease(app,Objects.toString(blocked.details.get("blockingRunId")),control);
            } catch(RuntimeException ex) {
                control.checkStopping();
                if(ex instanceof SeerTcpAdapter.NavigationSafetyFailure safety)throw navigationSafetyFailure(appId,safety);
                if(ex instanceof Failure challenge && "NAVIGATION_CANCEL_CONFIRMATION_REQUIRED".equals(challenge.code))throw challenge;
                var evidence=new LinkedHashMap<>(blocked.details);
                evidence.put("reconciliationError",Objects.toString(ex.getMessage(),ex.getClass().getSimpleName()));
                if(ex instanceof Failure failure)evidence.putAll(failure.details);
                if(ex instanceof com.cayleywcs.adapter.ProtocolException protocol)evidence.put("reconciliationEvidence",protocol.details());
                if(run.equals(leases.blocking(appId).get("run_id"))) {
                    evidence.put("leaseRunId",run);
                    throw new Failure(blocked.code,blocked.source,"本次运行已接管设备占用，车辆导航待核对："+ex.getMessage()+"；本次导航未下发",evidence);
                }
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
    private void checkConfiguredFeedback(long appId){
        var f=connections.executionFaults(appId);
        if(f==null || !f.supported())return;
        ProtocolRecovery.assess(f.signals());
        if(!f.valid())ProtocolRecovery.anomaly("REQUIRED_FEEDBACK_MISSING","必需反馈不完整或连接中断");
    }
    private static <T> T observe(ProtocolRecovery recovery,Control control,ExecutionStop.Scope stop,java.util.function.Supplier<T> read){
        return observe(recovery,control,stop,true,read);
    }
    private static <T> T observe(ProtocolRecovery recovery,Control control,ExecutionStop.Scope stop,boolean confirming,java.util.function.Supplier<T> read){
        for(;;){
            stop.checkpoint();control.checkStopping();long start=recovery.now();
            try{
                T result=ProtocolTimeout.withRemaining(recovery.remaining(),read);
                if(confirming)recovery.healthy();else recovery.check();return result;
            }catch(ProtocolRecovery.Abnormal e){String severity=e.observation.severity();recovery.signal(e.observation,"unknown".equals(severity) || e.observation.code().contains("MISSING")?start:recovery.now());}
            catch(SeerTcpAdapter.NavigationSafetyFailure e){
                boolean fatal="AGV_EMERGENCY_STOP".equals(e.code);
                recovery.signal(new ProtocolRecovery.Observation(e.code,fatal?"fatal":"error",e.getMessage()),recovery.now());
            }catch(WcsException e){
                if(!Set.of(4292,4293,4294,4222,4225).contains(e.getCode()))throw e;
                recovery.signal(new ProtocolRecovery.Observation(Integer.toString(e.getCode()),"unknown",e.getMessage()),start);
            }
            control.progress("waiting_recovery");sleep();
        }
    }
}
