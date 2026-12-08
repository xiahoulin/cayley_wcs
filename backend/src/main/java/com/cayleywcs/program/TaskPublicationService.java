package com.cayleywcs.program;

import com.cayleywcs.application.entity.ApplicationEntity;
import com.cayleywcs.application.mapper.ApplicationMapper;
import com.cayleywcs.common.exception.WcsException;
import com.cayleywcs.common.support.ResourceLifecycleGuard;
import com.cayleywcs.protocol.contract.PointContractValidator;
import com.cayleywcs.protocol.contract.ProtocolContractService;
import com.cayleywcs.protocol.entity.ProtocolPointEntity;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import static com.cayleywcs.program.ProgramJson.*;

@Service
public class TaskPublicationService {
    public record Publication(String programId, String taskCode, long taskVersion, String name,
            long ownerAppId, Long deviceAppId, List<Map<String,Object>> inputs, List<Map<String,Object>> outputs,
            Map<String,Object> snapshot, String protocolCode, Long protocolId,
            String protocolFingerprint, Set<Integer> supportedTaskTypes) {
        public boolean stackerProtocol() {
            return "stacker".equals(snapshot.get("protocolMode"));
        }
    }

    private static final Set<String> STACKER_FIELDS = Set.of("cmd_TaskType", "cmd_PortNum",
            "cmd_TakeCoor_Row", "cmd_TakeCoor_Column", "cmd_TakeCoor_Floor",
            "cmd_PutCoor_Row", "cmd_PutCoor_Column", "cmd_PutCoor_Floor");
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final ProgramRepository repository;
    private final ProgramProjectService projects;
    private final ProgramProtocolExecutor protocols;
    private final ProtocolContractService contracts;
    private final ApplicationMapper apps;
    private final ResourceLifecycleGuard lifecycle;
    private final TaskProtocolNames protocolNames;

    public TaskPublicationService(JdbcTemplate jdbc, org.springframework.transaction.PlatformTransactionManager txManager,
            ProgramRepository repository, ProgramProjectService projects, ProgramProtocolExecutor protocols,
            ProtocolContractService contracts, ApplicationMapper apps, ResourceLifecycleGuard lifecycle, TaskProtocolNames protocolNames) {
        this.jdbc=jdbc;
        this.tx=new TransactionTemplate(txManager);
        this.repository=repository;
        this.projects=projects;
        this.protocols=protocols;
        this.contracts=contracts;
        this.apps=apps;
        this.lifecycle=lifecycle;
        this.protocolNames=protocolNames;
    }

    public List<Map<String,Object>> applications(long tenant) {
        return jdbc.queryForList("""
            select id, app_code, app_name, protocol_id
              from wcs_application where tenant_id=? and is_valid=true and enabled=true and direction='upstream'
             order by app_name,id
            """,tenant);
    }

    public List<Map<String,Object>> taskContracts(long tenant,long owner) {
        requiredApp(tenant,owner,"upstream");
        return jdbc.queryForList("""
            select code,name,points from wcs_task_contract where tenant_id=? and app_id=?
             order by code
            """,tenant,owner).stream().map(row->{
                row.put("points",jsonList(row.get("points")));
                return row;
            }).toList();
    }

    public List<TaskProtocolNames.DeviceChoice> deviceChoices(long tenant,long owner,Long selectedId) {
        var app=requiredApp(tenant,owner,"upstream");
        try { stackerFields(stackerContract(app,app.getProtocol_id())); }
        catch(WcsException unavailable){ return List.of(); }
        return protocolNames.devicesForApp(tenant,owner);
    }

    public List<Map<String,Object>> stackerPoints(long tenant,long owner,Long protocolId) {
        return stackerFields(stackerContract(requiredApp(tenant,owner,"upstream"),protocolId));
    }

    private ProtocolContractService.Snapshot stackerContract(ApplicationEntity owner,Long protocolId) {
        var contract=contracts.resolve(owner,"stacker");
        if(!"http".equals(contract.protocolType()))throw bad("堆垛机任务入参须使用上位应用的 HTTP 协议");
        if(protocolId!=null && !protocolId.equals(contract.protocolId()))throw bad("上位应用已更换协议，请重新选择");
        return contract;
    }

    private static List<Map<String,Object>> stackerFields(ProtocolContractService.Snapshot contract) {
        var fields=contract.points().stream().filter(p->"business".equals(p.getPoint_scope())).map(point->{
            var field=describe(point);
            // A task may use the stacker parameters without producing a stacker status report.
            if ("response".equals(point.getDirection()))field.put("required",false);
            return field;
        }).toList();
        if(!pointsIn(fields,"request").stream().map(p->text(p,"field_name"))
                .collect(java.util.stream.Collectors.toSet()).equals(STACKER_FIELDS))throw bad("堆垛机任务需要完整八点请求");
        return fields;
    }

    public Map<String,Object> saveContract(long tenant,Map<String,Object> request) {
        long appId=number(request.get("appId"));
        String code=code(text(request,"code"));
        String label=label(text(request,"name"));
        var points=nodes(request.get("points"));
        if(points.size()>128 || encode(points).length()>65536)throw bad("任务协议最多128点且不超过64KiB");
        var normalized=new ArrayList<Map<String,Object>>();
        var identities=new HashSet<String>();
        for(var field:points) {
            var point=toPoint(field);
            name(point.getField_name());
            PointContractValidator.taskDefinition(point);
            if(!identities.add(point.getDirection()+":"+point.getField_name()))throw bad("同方向点位重复: "+point.getField_name());
            normalized.add(describe(point));
        }
        return lifecycle.deletion(()->{
            lockApp(tenant,appId);
            requiredApp(tenant,appId,"upstream");
            boolean exists=!jdbc.queryForList("select 1 from wcs_task_contract where tenant_id=? and app_id=? and code=?",
                    tenant,appId,code).isEmpty();
            if(exists && "create".equals(request.get("action")))throw new WcsException(409,"协议编码已存在，请使用新编码");
            if(!exists && "update".equals(request.get("action")))throw new WcsException(404,"任务协议不存在");
            if(!jdbc.queryForList("""
                select 1 from wcs_open_work w join wcs_program_run r on r.id=w.run_id
                join wcs_program_task_publication p on p.tenant_id=w.tenant_id and p.owner_app_id=w.owner_app_id
                   and p.task_code=w.task_code and p.task_version=w.task_version
                where r.finished_at is null and w.tenant_id=? and w.owner_app_id=? and p.protocol_id is null and p.protocol_code=?
                """,tenant,appId,code).isEmpty())throw new WcsException(409,"任务仍在使用该协议，请等待结束后修改");
            if(exists)jdbc.update("update wcs_task_contract set name=?,points=?,created_at=? where tenant_id=? and app_id=? and code=?",
                    label,encode(normalized),System.currentTimeMillis(),tenant,appId,code);
            else jdbc.update("insert into wcs_task_contract(tenant_id,app_id,code,name,points,created_at) values(?,?,?,?,?,?)",
                    tenant,appId,code,label,encode(normalized),System.currentTimeMillis());
            return Map.of("code",code,"name",label,"points",normalized);
        });
    }

    public List<Publication> list(long tenant,long owner) {
        return jdbc.queryForList("""
            select * from wcs_program_task_publication where tenant_id=? and owner_app_id=? and accepts_new=true
             order by name,task_code
            """,tenant,owner).stream().flatMap(row->{try{return java.util.stream.Stream.of(publication(row));}catch(WcsException unavailable){return java.util.stream.Stream.empty();}}).toList();
    }

    public Publication find(long tenant,long owner,String taskCode,long taskVersion) {
        var rows=jdbc.queryForList("""
            select * from wcs_program_task_publication where tenant_id=? and owner_app_id=? and task_code=?
               and task_version=? and accepts_new=true
            """,tenant,owner,taskCode,taskVersion);
        if(rows.isEmpty())throw new WcsException(404,"未找到可调用的任务版本");
        return publication(rows.getFirst());
    }

    public List<Publication> published(long tenant,String programId) {
        repository.program(programId,tenant);
        return jdbc.queryForList("""
            select * from wcs_program_task_publication where tenant_id=? and program_id=? and accepts_new=true
             order by task_version desc
            """,tenant,programId).stream().map(this::publication).toList();
    }

    public void withdraw(long tenant,String programId) {
        synchronized(projects) {
            tx.executeWithoutResult(status->{
                lockProgram(tenant,programId);
                retire(tenant,programId);
            });
        }
    }

    public Publication publish(long tenant,String programId) {
        synchronized(projects) {
            return tx.execute(status->publishLocked(tenant,programId));
        }
    }

    private Publication publishLocked(long tenant,String programId) {
        lifecycle.references();
        lockProgram(tenant,programId);
        var row=repository.program(programId,tenant);
        var root=taskRoot(object(row.get("definition")));
        if(root==null || nodes(root.get("children")).isEmpty())throw bad("请先保存至少有一个步骤的 TASK 工程");
        long ownerId=number(root.get("ownerAppId"));
        if(root.get("protocolAppId")!=null && number(root.get("protocolAppId"))!=ownerId)
            throw bad("任务协议所属应用须与调用应用一致");
        lockApp(tenant,ownerId);
        var owner=requiredApp(tenant,ownerId,"upstream");
        String taskCode=code(text(root,"taskCode"));
        String taskName=text(root,"taskName");
        String title=label(taskName.isBlank()?text(row,"name"):taskName);
        String protocolCode=code(text(root,"protocolCode"));

        var programs=new LinkedHashMap<String,Object>();
        freeze(tenant,programId,programs,new HashSet<>(),0);
        var main=object(programs.get(programId));
        var snapshot=new LinkedHashMap<String,Object>();
        snapshot.put("rootProgramId",programId);
        snapshot.put("nodes",main.get("nodes"));
        snapshot.put("sourceJs",main.get("sourceJs"));
        snapshot.put("programs",programs);
        snapshot.put("parameters",main.get("parameters"));
        snapshot.put("systemDefaults",repository.system(tenant));
        Long protocolId=optionalLong(root.get("protocolId"));
        var supportedTypes=new LinkedHashSet<Integer>();
        List<Map<String,Object>> definitions;
        boolean stacker="stacker".equals(root.get("protocolMode"));
        snapshot.put("protocolMode",stacker ? "stacker" : "task");
        if(stacker) {
            var contract=stackerContract(owner,protocolId);
            protocolId=contract.protocolId();
            protocolCode=jdbc.queryForObject("select protocol_code from wcs_protocol where id=? and tenant_id=?",
                    String.class,contract.protocolId(),tenant);
            definitions=stackerFields(contract);
            if(root.get("supportedTaskTypes") instanceof List<?> configured) {
                for(Object value:configured) {
                    long type=number(value);
                    if(type<1 || type>3)throw bad("作业类型只支持入库、出库、移库");
                    supportedTypes.add((int)type);
                }
            } else supportedTypes.addAll(List.of(1,2,3));
            if(supportedTypes.isEmpty())throw bad("至少选择一种作业类型");
        } else {
            if(protocolId!=null)throw bad("自定义任务参数协议请按协议编码选择");
            definitions=customFields(tenant,ownerId,protocolCode);
        }
        var inputs=pointsIn(definitions,"request");
        var outputs=pointsIn(definitions,"response");
        mappings(inputs,object(root.get("inputMappings")),true);
        mappings(outputs,object(root.get("outputMappings")),false);
        if(encode(snapshot).length()>524288)throw bad("程序与子程序发布快照超过512KiB");

        var previousPrograms=jdbc.queryForList("""
            select distinct program_id from wcs_program_task_publication where tenant_id=? and owner_app_id=? and task_code=?
            """,String.class,tenant,ownerId,taskCode);
        if(previousPrograms.stream().anyMatch(id->!id.equals(programId)))throw new WcsException(409,"任务编码已被同一调用应用的另一程序使用");
        var previousCodes=jdbc.queryForList("""
            select distinct task_code from wcs_program_task_publication where tenant_id=? and owner_app_id=? and program_id=?
            """,String.class,tenant,ownerId,programId);
        if(previousCodes.stream().anyMatch(value->!value.equals(taskCode)))throw new WcsException(409,"已发布任务的对外编码保持固定");
        long version=Objects.requireNonNull(jdbc.queryForObject("""
            select greatest((select coalesce(max(task_version),0) from wcs_program_task_publication
                             where tenant_id=? and owner_app_id=? and task_code=?),
                            (select coalesce(max(last_version),0) from wcs_retired_task_key
                             where tenant_id=? and owner_app_id=? and kind='version' and key_digest=?))+1
            """,Long.class,tenant,ownerId,taskCode,tenant,ownerId,com.cayleywcs.common.support.CryptoSupport.sha256Hex(taskCode)));
        retire(tenant,programId);
        jdbc.update("""
            insert into wcs_program_task_publication
              (tenant_id,owner_app_id,task_code,task_version,program_id,protocol_code,protocol_id,
               supported_types,name,snapshot,created_at,accepts_new)
            values(?,?,?,?,?,?,?,?,?,?,?,true)
            """,tenant,ownerId,taskCode,version,programId,protocolCode,protocolId,
                encode(supportedTypes),title,encode(snapshot),System.currentTimeMillis());
        return find(tenant,ownerId,taskCode,version);
    }

    private void freeze(long tenant,String programId,Map<String,Object> programs,Set<String> visiting,int depth) {
        if(depth>16 || !visiting.add(programId))throw bad("子程序循环引用或超过16层");
        if(!programs.containsKey(programId)) {
            if(programs.size()>=64)throw bad("子程序超过64个");
            var row=repository.program(programId,tenant);
            var def=new LinkedHashMap<>(object(row.get("definition")));
            validate(def);
            def.put("parameters",repository.values(tenant,programId));
            def.put("sourceJs",projects.source(tenant,row));
            programs.put(programId,def);
            for(var node:flatten(def)) {
                String type=text(node,"type");
                if("CALL".equals(type) && !text(node,"programId").isBlank()) {
                    freeze(tenant,text(node,"programId"),programs,visiting,depth+1);
                } else if("PROTOCOL".equals(type)) {
                    protocols.validateNode(node,tenant);
                }
            }
        }
        visiting.remove(programId);
    }

    public Map<String,Object> normalizeInputs(Publication task,Map<String,Object> values) {
        if(encode(values).length()>65536)throw bad("任务请求参数超过64KiB");
        var normalized=validateValues(task.inputs(),values,"request",
                task.stackerProtocol() ? "stacker" : "");
        if(task.stackerProtocol() && !task.supportedTaskTypes().contains((int)number(normalized.get("cmd_TaskType"))))
            throw bad("任务不支持该物理作业类型");
        return normalized;
    }

    public Map<String,Object> mapInputs(Publication task,Map<String,Object> normalized) {
        var targets=object(task.snapshot().get("inputMappings"));
        var result=new LinkedHashMap<String,Object>();
        normalized.forEach((field,value)->result.put(text(targets,field),value));
        return result;
    }

    public Map<String,Object> normalizeOutputs(Publication task,Map<String,Object> taskValues) {
        return normalizeOutputs(task.outputs(),object(task.snapshot().get("outputMappings")),taskValues);
    }

    public static Map<String,Object> normalizeOutputs(List<Map<String,Object>> fields,
            Map<String,Object> outputMappings,Map<String,Object> taskValues) {
        var publicValues=new LinkedHashMap<String,Object>();
        outputMappings.forEach((field,source)->{
            if(taskValues.containsKey(source))publicValues.put(field,taskValues.get(source));
        });
        return validateValues(fields,publicValues,"response","");
    }

    private static Map<String,Object> validateValues(List<Map<String,Object>> fields,Map<String,Object> values,
            String direction,String template) {
        if(fields.isEmpty() && values.isEmpty())return Map.of();
        return PointContractValidator.payload("http",template,fields.stream().map(TaskPublicationService::toPoint).toList(),values,direction);
    }

    private static Map<String,String> mappings(List<Map<String,Object>> fields,Map<String,Object> specified,boolean inputs) {
        var result=new LinkedHashMap<String,String>();
        var targets=new HashSet<String>();
        for(var field:fields) {
            String key=text(field,"field_name");
            String target=Objects.toString(specified.getOrDefault(key,"task."+key),"");
            if(!target.startsWith("task."))throw bad("任务参数只能映射本次运行的 task 变量");
            String variable=target.substring(5);
            name(variable);
            if(inputs && !targets.add(variable))throw bad("多个任务入参映射到同一个变量: "+variable);
            result.put(key,variable);
        }
        if(!result.keySet().containsAll(specified.keySet()))throw bad("任务映射包含未声明的点位");
        return result;
    }

    private static ProtocolPointEntity toPoint(Map<String,Object> field) {
        var point=new ProtocolPointEntity();
        point.setField_name(text(field,"field_name"));
        point.setSymbol_name(text(field,"symbol_name"));
        point.setDirection(text(field,"direction"));
        point.setLogical_type(text(field,"logical_type"));
        point.setData_type(point.getLogical_type());
        point.setPoint_scope("business");
        point.setOperation("task");
        point.setRequired(field.get("required") instanceof Boolean b ? b : null);
        point.setNullable(field.get("nullable") instanceof Boolean b ? b : null);
        point.setDefault_value(field.get("default_value"));
        point.setConstraints(object(field.get("constraints")));
        point.setDescription(text(field,"description"));
        return point;
    }

    private static Map<String,Object> describe(ProtocolPointEntity point) {
        var result=new LinkedHashMap<String,Object>();
        result.put("field_name",point.getField_name());
        result.put("symbol_name",point.getSymbol_name());
        result.put("direction",point.getDirection());
        result.put("logical_type",point.getLogical_type());
        result.put("required",point.getRequired());
        result.put("nullable",point.getNullable());
        result.put("default_value",point.getDefault_value());
        result.put("constraints",PointContractValidator.businessConstraints(point));
        result.put("description",point.getDescription());
        return result;
    }

    private Publication publication(Map<String,Object> row) {
        var types=new LinkedHashSet<Integer>();
        if(parse(text(row,"supported_types")) instanceof List<?> list)for(Object type:list)types.add((int)number(type));
        long tenant=number(row.get("tenant_id")),owner=number(row.get("owner_app_id"));
        String code=text(row,"protocol_code"); Long protocolId=optionalLong(row.get("protocol_id"));
        var snap=object(row.get("snapshot"));
        List<Map<String,Object>> fields;
        String fingerprint;
        if(protocolId!=null) {
            var contract=stackerContract(requiredApp(tenant,owner,"upstream"),protocolId);
            fields=stackerFields(contract);fingerprint=contract.fingerprint();
        } else {
            fields=customFields(tenant,owner,code);
            fingerprint=com.cayleywcs.common.support.CryptoSupport.sha256Hex(encode(fields));
        }
        var inputs=pointsIn(fields,"request"); var outputs=pointsIn(fields,"response");
        var root=taskRoot(snap);
        snap.put("inputMappings",mappings(inputs,root==null?Map.of():object(root.get("inputMappings")),true));
        snap.put("outputMappings",mappings(outputs,root==null?Map.of():object(root.get("outputMappings")),false));
        return new Publication(text(row,"program_id"),text(row,"task_code"),number(row.get("task_version")),text(row,"name"),
                owner,optionalLong(row.get("device_app_id")),inputs,outputs,snap,code,protocolId,fingerprint,Set.copyOf(types));
    }

    private List<Map<String,Object>> customFields(long tenant,long owner,String code) {
        var rows=jdbc.queryForList("select points from wcs_task_contract where tenant_id=? and app_id=? and code=?",tenant,owner,code);
        if(rows.isEmpty())throw bad("未找到该调用应用的任务参数协议");
        return jsonList(rows.getFirst().get("points"));
    }

    private void retire(long tenant,String programId) {
        jdbc.update("update wcs_program_task_publication set accepts_new=false where tenant_id=? and program_id=? and accepts_new=true",
                tenant,programId);
    }

    private void lockProgram(long tenant,String programId) {
        if(jdbc.queryForList("select id from wcs_program where tenant_id=? and id=? for update",tenant,programId).isEmpty())
            throw new WcsException(404,"程序不存在");
    }

    private void lockApp(long tenant,long appId) {
        if(jdbc.queryForList("select id from wcs_application where tenant_id=? and id=? for update",tenant,appId).isEmpty())
            throw new WcsException(404,"应用不存在");
    }

    private ApplicationEntity requiredApp(long tenant,long id,String direction) {
        var app=apps.selectById(id);
        if(app==null || !Objects.equals(app.getTenant_id(),tenant) || !Boolean.TRUE.equals(app.getIs_valid())
                || !Boolean.TRUE.equals(app.getEnabled()) || !direction.equals(app.getDirection()))
            throw new WcsException(404,"应用不可用或类型不匹配");
        return app;
    }

    private static List<Map<String,Object>> pointsIn(List<Map<String,Object>> fields,String direction) {
        return fields.stream().filter(field->direction.equals(field.get("direction"))).toList();
    }
    private static List<Map<String,Object>> jsonList(Object value) { return nodes(parse(String.valueOf(value))); }
    private static Long optionalLong(Object value) { return value==null ? null : number(value); }
    private static String code(String value) {
        if(!value.matches("[A-Za-z0-9_-]{1,64}"))throw bad("编码须为1～64位字母、数字、下划线或连字符");
        return value;
    }
    private static String label(String value) {
        if(value.isBlank() || value.length()>160)throw bad("名称必填且最多160个字符");
        return value;
    }
    private static WcsException bad(String message) { return new WcsException(4223,message); }
}
