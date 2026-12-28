package com.cayleywcs.program;

import com.cayleywcs.application.entity.ApplicationEntity;
import com.cayleywcs.application.mapper.ApplicationMapper;
import com.cayleywcs.binding.BindingService;
import com.cayleywcs.common.exception.WcsException;
import com.cayleywcs.protocol.contract.DevicePointTemplates;
import com.cayleywcs.protocol.contract.PointContractValidator;
import com.cayleywcs.protocol.contract.ProtocolContractService;
import com.cayleywcs.task.TaskPublicView;
import com.cayleywcs.task.TaskService;
import com.cayleywcs.task.entity.TaskEntity;
import java.util.*;
import org.springframework.stereotype.Service;

import static com.cayleywcs.program.ProgramJson.*;

@Service
public class OpenProgramService {
    public record Caller(long tenant,long app) {}
    private final ProgramService runtime;
    private final ProgramRepository programs;
    private final OpenProgramRepository open;
    private final TaskPublicationService publications;
    private final ApplicationMapper apps;
    private final BindingService bindings;
    private final ProtocolContractService contracts;
    private final TaskService tasks;
    @org.springframework.beans.factory.annotation.Autowired private com.cayleywcs.task.DirectTaskFeedback directViews;
    @org.springframework.beans.factory.annotation.Autowired private com.cayleywcs.protocol.mapper.ProtocolMapper protocolRows;

    public OpenProgramService(ProgramService runtime, ProgramRepository programs, OpenProgramRepository open,
            TaskPublicationService publications,ApplicationMapper apps,BindingService bindings,
            ProtocolContractService contracts,TaskService tasks) {
        this.runtime=runtime;this.programs=programs;this.open=open;this.publications=publications;
        this.apps=apps;this.bindings=bindings;this.contracts=contracts;this.tasks=tasks;
    }

    public Map<String,Object> devices(Caller caller,Map<String,Object> request) {
        long after=optional(request,"cursor")==null?0:number(request.get("cursor"));
        int limit=limit(request);
        var rows=bindings.grantedDownstreamIds(caller.app(),caller.tenant()).stream().sorted()
                .filter(id->id>after).map(apps::selectById).filter(Objects::nonNull)
                .filter(a->"downstream".equals(a.getDirection()) && Boolean.TRUE.equals(a.getEnabled())
                        && Boolean.TRUE.equals(a.getIs_valid()) && Objects.equals(a.getTenant_id(),caller.tenant())
                        && !com.cayleywcs.telemetry.profile.SensorPointCatalog.isSensor(a.getDevice_type())
                        && bindings.isAllowed(caller.app(),a.getId(),caller.tenant()))
                .limit(limit+1L).map(a->Map.<String,Object>of("deviceAppId",a.getId(),"deviceCode",a.getApp_code(),
                        "deviceName",a.getApp_name(),"deviceType",Objects.toString(a.getDevice_type(),""))).toList();
        var result=new LinkedHashMap<>(page(rows,limit,"deviceAppId"));
        result.put("instanceId",open.instanceId());
        return result;
    }

    public Map<String,Object> list(Caller caller,Map<String,Object> request) {
        Long contextId=optionalNumber(request,"deviceAppId");
        String after=text(request,"cursor");int limit=limit(request);
        var rows=publications.list(caller.tenant(),caller.app()).stream()
                .filter(p->p.taskCode().compareTo(after)>0).filter(p->eligible(caller,p))
                .sorted(Comparator.comparing(TaskPublicationService.Publication::taskCode))
                .limit(limit+1L).map(p->identity(p,contextId)).toList();
        return page(rows,limit,"taskCode");
    }

    public Map<String,Object> contract(Caller caller,Map<String,Object> request) {
        var publication=publication(caller,request);
        var result=new LinkedHashMap<>(identity(publication,optionalNumber(request,"deviceAppId")));
        result.put("inputs",publication.inputs());result.put("outputs",publication.outputs());
        return result;
    }

    public Map<String,Object> invoke(Caller caller,Map<String,Object> request) {
        String client=businessNumber(request,"clientTaskNo");
        var params=payload(request,"parameters");
        var existing=open.find(caller.tenant(),caller.app(),client,null);
        if(existing!=null) {
            assertReplay(existing,"PROGRAM",programKey(request,params),params);
            return status(existing,request);
        }
        if(!open.historicalDirectIds(caller.tenant(),caller.app(),client).isEmpty())
            throw new WcsException(409,"该业务号已用于历史直派");
        var task=publication(caller,request);
        String expected=text(request,"expectedProtocolFingerprint");
        if(!expected.isBlank()&&!Objects.equals(expected,task.protocolFingerprint()))
            throw new WcsException(409,"任务协议点位已变更，请重新读取当前点位");
        var normalized=publications.normalizeInputs(task,params);
        var snapshot=new LinkedHashMap<>(task.snapshot());
        snapshot.put("admissionProtocolFingerprint",task.protocolFingerprint());
        var values=new LinkedHashMap<>(object(snapshot.get("parameters")));
        values.putAll(publications.mapInputs(task,normalized));
        snapshot.put("parameters",values);snapshot.put("input",normalized);snapshot.put("taskOutputs",task.outputs());
        snapshot.put("originalInput",params);snapshot.put("publishedName",task.name());
        Long contextId=optionalNumber(request,"deviceAppId");
        var context=contextId==null?null:downstreamDevice(caller.tenant(),contextId);
        snapshot.put("dispatchDeviceContext",true);
        snapshot.put("singleMovement",singleMovement(task));
        snapshot.put("stackerProtocol",task.stackerProtocol() && context!=null
                && "stacker".equals(DevicePointTemplates.template(context.getDevice_type())));
        var work=new OpenProgramRepository.Work(caller.tenant(),caller.app(),client,"PROGRAM",UUID.randomUUID().toString(),
                task.taskCode(),task.taskVersion(),contextId,programKey(request,normalized),null);
        var admitted=runtime.startOpen(work,task.programId(),snapshot,null);
        assertSame(admitted,work);
        return status(admitted,request);
    }

    public Map<String,Object> direct(Caller caller,Map<String,Object> request) {
        String client=businessNumber(request,"taskNo");
        long device=number(request.get("appId"));
        long priority=request.get("priority")==null?0:number(request.get("priority"));
        String reference=text(request,"wmsRef");
        if (reference.length()>100)throw new WcsException(4223,"wmsRef 过长");
        var input=payload(request,"payload");
        var existing=open.find(caller.tenant(),caller.app(),client,null);
        if(existing!=null) {
            assertReplay(existing,"DIRECT",directKey(device,priority,reference,input),input);
            if(!mayRead(existing))throw missing();
            return directViews.of(tasks.getById(existing.directTaskId()));
        }
        var historical=open.historicalDirectIds(caller.tenant(),caller.app(),client);
        if(!historical.isEmpty()) {
            var original=tasks.getById(historical.getFirst());
            if(historical.size()==1 && original.getApp_id().equals(device) && Objects.equals(original.getPriority(),priority)
                    && Objects.equals(original.getWms_ref(),reference)
                    && (PointContractValidator.equivalent(original.getPayload(),input)
                            || PointContractValidator.equivalent(original.getOriginal_request(),input))) {
                if(!bindings.isGranted(caller.app(),device,caller.tenant()))throw missing();
                return directViews.of(original);
            }
            throw new WcsException(409,"该业务号已用于历史直派，请按原号查询");
        }
        var app=dispatchDevice(caller,device);
        String template=com.cayleywcs.protocol.contract.DevicePointTemplates.template(app.getDevice_type());
        if(!Set.of("stacker","auto_door","conveyor","lift").contains(template))
            throw new WcsException(4223,"此类设备不支持原协议直派");
        var upper=app(caller.app(),caller.tenant());
        var match=contracts.requireMatch(upper,app);
        var normalized=contracts.validatePayload(contracts.resolve(upper,template),input);
        normalized=contracts.validatePayload(app,normalized);
        var node=Map.<String,Object>of("id","direct","type","PROTOCOL","label","原协议直派",
                "operation","execute","appId",device,"protocolId",app.getProtocol_id(),"acceptedProtocolTimeoutMs",protocolRows.selectById(app.getProtocol_id()).getTimeoutMs(),
                "bindingFingerprint",match.fingerprint());
        var snapshot=Map.<String,Object>of("nodes",List.of(node),"directNode",node,"parameters",normalized,
                "originalInput",input,"singleMovement",true);
        var task=new TaskEntity();task.setApp_id(device);task.setTask_no(client);
        task.setPayload(normalized);task.setWms_ref(reference);task.setPriority(priority);
        task.setContract_fingerprint(match.fingerprint());
        var work=new OpenProgramRepository.Work(caller.tenant(),caller.app(),client,"DIRECT",UUID.randomUUID().toString(),
                null,null,device,directKey(device,priority,reference,normalized),null);
        var admitted=runtime.startOpen(work,null,snapshot,task);
        assertSame(admitted,work);
        return directViews.of(tasks.getById(admitted.directTaskId()));
    }

    public Map<String,Object> active(Caller caller,Map<String,Object> request) {
        int limit=limit(request);
        var ids=open.active(caller.tenant(),caller.app(),optional(request,"taskCode"),text(request,"cursor"),limit+1);
        var rows=ids.stream().map(id->open.find(caller.tenant(),caller.app(),null,id))
                .filter(Objects::nonNull).filter(this::mayRead).map(work->status(work,Map.of())).filter(row->"IN_PROGRESS".equals(row.get("status"))).toList();
        var result=new LinkedHashMap<>(page(rows,limit,"runId"));
        if(ids.size()>limit)result.put("nextCursor",ids.get(limit-1));
        return result;
    }

    public Map<String,Object> status(Caller caller,Map<String,Object> request) {
        if(request.containsKey("clientTaskNos")) {
            if (!(request.get("clientTaskNos") instanceof List<?> raw) || raw.size()>100)
                throw new WcsException(4223,"最多批查100个业务号");
            var numbers=raw.stream().map(n->businessNumber(Map.of("number",Objects.toString(n,"")),"number")).distinct().toList();
            var readable=new HashMap<Long,Boolean>();
            var rows=open.findPrograms(caller.tenant(),caller.app(),numbers).stream()
                    .filter(w->"PROGRAM".equals(w.mode()) || readable.computeIfAbsent(w.deviceAppId(),ignored->mayRead(w)))
                    .map(w->statusRow(w,Map.of())).toList();
            return Map.of("rows",rows);
        }
        return status(owned(caller,request),request);
    }

    public Map<String,Object> control(Caller caller,String action,Map<String,Object> request) {
        var work=owned(caller,request);
        String command=businessNumber(request,"commandId");
        var reply=runtime.controlOpen(work,action,command,number(request.get("controlVersion")));
        var result=new LinkedHashMap<>(status(work,Map.of()));
        result.put("commandId",reply.id());result.put("commandSeq",reply.seq());result.put("commandStatus",reply.state());
        result.put("occurrenceId",reply.occurrenceId());result.put("commandMessage",reply.message());
        return result;
    }

    private Map<String,Object> status(OpenProgramRepository.Work work,Map<String,Object> request) {
        if(!mayRead(work))throw missing();
        return statusRow(work,request);
    }
    private Map<String,Object> statusRow(OpenProgramRepository.Work work,Map<String,Object> request) {
        var row=ProtocolTerminalView.project(programs.run(work.runId(),work.tenant()));
        boolean finished=row.get("finished_at")!=null;
        String phase=text(row,"state");
        var result=new LinkedHashMap<String,Object>();
        result.put("runId",work.runId());result.put("clientTaskNo",work.clientTaskNo());result.put("taskCode",work.taskCode());
        result.put("taskVersion",work.taskVersion());result.put("deviceAppId",work.deviceAppId());
        var snapshot=object(row.get("snapshot"));
        result.put("name",snapshot.get("publishedName"));
        if(row.get("protocol_operation")!=null){var publicOperation=new LinkedHashMap<>(object(row.get("protocol_operation")));publicOperation.remove("rmRecovery");result.put("protocolOperation",publicOperation);}
        if(Boolean.TRUE.equals(row.get("effect_scope_verified")))result.put("effectScope","WHOLE_TASK");
        if(row.get("physicalDisposition")!=null){result.put("physicalDisposition",row.get("physicalDisposition"));result.put("businessFinishedAt",row.get("businessFinishedAt"));}
        result.put("stateVersion",row.get("state_version"));result.put("controlVersion",row.get("control_version"));
        result.put("startedAt",row.get("started_at"));result.put("updatedAt",row.get("updated_at"));
        result.put("finishedAt",row.get("finished_at"));result.put("phase",phase);result.put("effect",row.get("effect"));
        result.put("status",finished?switch(phase){
            case "completed" -> "COMPLETED";
            case "cancelled" -> "CANCELLED";
            default -> "FAULTED";
        }:"IN_PROGRESS");
        result.put("currentStep",finished?null:row.get("last_step"));result.put("lastStep",row.get("last_step"));
        Object fault=row.get("fault");
        if(fault==null && "interrupted".equals(phase)) {
            fault=Map.of("code","PROCESS_RESTART","source","engine","message",text(row,"message"),
                    "step",row.get("last_step")==null?Map.of("nodeId","TASK","label","TASK"):row.get("last_step"),
                    "occurredAt",row.get("finished_at"));
        }
        if(row.get("diagnostic")!=null)result.put("diagnostic",row.get("diagnostic"));
        result.put("fault",fault);result.put("result",row.get("result"));
        var pending=open.pendingCommands(work.runId());
        boolean pendingPause=pending.stream().anyMatch(p->"pause".equals(p.get("action")));
        boolean pendingStop=pending.stream().anyMatch(p->"stop".equals(p.get("action")));
        result.put("allowedActions",finished || pendingStop || "stopping".equals(phase)?List.of():
                "reconciling_after_restart".equals(phase)?List.of("stop"):pendingPause || Set.of("paused","pausing","pause_unconfirmed").contains(phase)?List.of("resume","stop"):List.of("pause","stop"));
        result.put("pendingControls",pending);
        if(request.containsKey("commandId")) {
            var command=open.command(work,text(request,"commandId"));
            if(command!=null && work.runId().equals(command.runId())) result.put("command",command);
        }
        if(request.containsKey("afterSeq")) {
            int limit=limit(request);var steps=programs.eventsAfter(work.runId(),number(request.get("afterSeq")),limit+1);
            boolean more=steps.size()>limit;
            if(more)steps=steps.subList(0,limit);
            result.put("steps",steps.stream().map(OpenProgramService::publicEvent).toList());
            result.put("hasMore",more);
            result.put("nextSeq",steps.isEmpty()?request.get("afterSeq"):steps.getLast().get("seq"));
        }
        return result;
    }

    private static Map<String,Object> publicEvent(Map<String,Object> row) {
        var event=object(row.get("detail"));
        var result=new LinkedHashMap<String,Object>();
        result.put("seq",row.get("seq"));result.put("type",row.get("event_type"));
        result.put("nodeId",row.get("node_id"));result.put("occurredAt",row.get("created_at"));
        result.put("step",event.get("publicStep"));result.put("code",event.get("code"));
        return result;
    }

    private OpenProgramRepository.Work owned(Caller caller,Map<String,Object> request) {
        String run=optional(request,"runId"), client=optional(request,"clientTaskNo");
        if((run==null)==(client==null))throw new WcsException(4223,"请选择运行号或业务号");
        var work=open.find(caller.tenant(),caller.app(),client,run);
        if(work==null || !"PROGRAM".equals(work.mode()) || !mayRead(work))throw missing();
        return work;
    }
    private boolean mayRead(OpenProgramRepository.Work work) {
        return "PROGRAM".equals(work.mode()) || work.deviceAppId()==null
                || bindings.isGranted(work.owner(),work.deviceAppId(),work.tenant());
    }
    private static WcsException missing(){return new WcsException(404,"运行实例不存在");}
    private TaskPublicationService.Publication publication(Caller caller,Map<String,Object> request) {
        var p=publications.find(caller.tenant(),caller.app(),text(request,"taskCode"),number(request.get("taskVersion")));
        if(!eligible(caller,p))throw new WcsException(409,"任务所属上位应用已更换协议");
        return p;
    }
    private boolean eligible(Caller caller,TaskPublicationService.Publication task) {
        if(!task.stackerProtocol())return true;
        try {
            var contract=contracts.resolve(app(caller.app(),caller.tenant()),"stacker");
            return Objects.equals(contract.protocolId(),task.protocolId());
        } catch(WcsException e){return false;}
    }
    private ApplicationEntity dispatchDevice(Caller caller,long device) {
        bindings.assertAllowed(caller.app(),device,caller.tenant());
        return downstreamDevice(caller.tenant(),device);
    }
    private ApplicationEntity downstreamDevice(long tenant,long device) {
        var target=app(device,tenant);
        if(!"downstream".equals(target.getDirection()))throw new WcsException(4223,"仅支持下位设备派工");
        return target;
    }
    private ApplicationEntity app(long id,long tenant) {
        var app=apps.selectById(id);
        if(app==null || !Objects.equals(app.getTenant_id(),tenant) || !Boolean.TRUE.equals(app.getIs_valid()) || !Boolean.TRUE.equals(app.getEnabled()))
            throw new WcsException(404,"应用不存在或已停用");
        return app;
    }
    private static Map<String,Object> identity(TaskPublicationService.Publication t,Long contextId) {
        var result=new LinkedHashMap<String,Object>();
        result.put("name",t.name());result.put("taskCode",t.taskCode());result.put("taskVersion",t.taskVersion());
        result.put("deviceAppId",contextId);result.put("protocolCode",t.protocolCode());
        result.put("protocolMode",t.stackerProtocol()?"stacker":"task");
        result.put("protocolId",t.protocolId());result.put("protocolBinding","current");
        result.put("protocolFingerprint",t.protocolFingerprint());
        result.put("supportedTaskTypes",t.supportedTaskTypes());
        return result;
    }
    private static boolean singleMovement(TaskPublicationService.Publication task) {
        // When a loop or subprogram can run a step more than once, keep an interrupted run's effect conservative.
        int movements=0;
        for(var node:flatten(task.snapshot())) {
            String type=text(node,"type");
            if(Set.of("REPEAT","WHILE","CALL").contains(type))return false;
            if("PROTOCOL".equals(type) && "execute".equals(node.get("operation")))movements++;
        }
        return movements==1;
    }
    private void assertReplay(OpenProgramRepository.Work old,String mode,String key,Map<String,Object> params) {
        if(!mode.equals(old.mode()))throw new WcsException(409,"该业务号已采用另一种派工方式");
        var saved=object(old.requestKey());var candidate=object(key);
        if(PointContractValidator.equivalent(saved,candidate))return;
        var snap=object(programs.run(old.runId(),old.tenant()).get("snapshot"));
        if(PointContractValidator.equivalent(snap.get("originalInput"),params)) {
            candidate.put("parameters",saved.get("parameters"));
            if(PointContractValidator.equivalent(saved,candidate))return;
        }
        throw new WcsException(409,"业务号已用于不同设备、版本或参数");
    }
    private static void assertSame(OpenProgramRepository.Work admitted,OpenProgramRepository.Work work) {
        if(!admitted.mode().equals(work.mode()) || !PointContractValidator.equivalent(object(admitted.requestKey()),object(work.requestKey())))
            throw new WcsException(409,"业务号已用于另一笔作业");
    }
    private static String programKey(Map<String,Object> request,Map<String,Object> parameters) {
        var key=new LinkedHashMap<String,Object>();
        key.put("taskCode",text(request,"taskCode"));key.put("taskVersion",number(request.get("taskVersion")));
        key.put("deviceAppId",optionalNumber(request,"deviceAppId"));key.put("parameters",parameters);
        return encode(key);
    }
    private static String directKey(long device,long priority,String reference,Map<String,Object> parameters) {
        return encode(Map.of("deviceAppId",device,"priority",priority,"wmsRef",reference,"parameters",parameters));
    }
    private static Map<String,Object> payload(Map<String,Object> req,String key) {
        if(req.containsKey(key) && !(req.get(key) instanceof Map<?,?>))throw new WcsException(4223,"请求参数必须为对象");
        var result=object(req.get(key));if(encode(result).length()>65536)throw new WcsException(4223,"业务参数超过64KiB");
        return result;
    }
    private static String businessNumber(Map<String,Object> req,String key) {
        String value=text(req,key);
        if(value.isBlank() || value.length()>96 || value.codePoints().anyMatch(Character::isISOControl))
            throw new WcsException(4223,key+" 无效");
        return value;
    }
    private static String optional(Map<String,Object> req,String key) {
        String value=text(req,key);
        return value.isBlank()?null:value;
    }
    private static Long optionalNumber(Map<String,Object> req,String key) {
        return req.get(key)==null?null:number(req.get(key));
    }
    private static int limit(Map<String,Object> req) {
        return (int)Math.max(1,Math.min(100,number(req.getOrDefault("limit",100))));
    }
    private static Map<String,Object> page(List<Map<String,Object>> rows,int limit,String cursor) {
        var result=new LinkedHashMap<String,Object>();
        boolean more=rows.size()>limit;
        result.put("rows",more?rows.subList(0,limit):rows);
        result.put("nextCursor",more?rows.get(limit-1).get(cursor).toString():null);
        return result;
    }
}
