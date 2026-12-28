package com.cayleywcs.program;

import static com.cayleywcs.program.ProgramJson.*;
import com.cayleywcs.common.exception.WcsException;
import com.cayleywcs.common.support.ResourceLifecycleGuard;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
public class ProgramRepository {
    private final JdbcTemplate jdbc;
    @org.springframework.beans.factory.annotation.Autowired private ProgramExecutionOwner executorOwner;
    private final ResourceLifecycleGuard lifecycle;
    public ProgramRepository(JdbcTemplate jdbc,ResourceLifecycleGuard lifecycle) {this.jdbc=jdbc;this.lifecycle=lifecycle;}
    public List<Map<String,Object>> list(long tenant) {var rows=jdbc.queryForList("select * from wcs_program where tenant_id=? order by updated_at desc",tenant);rows.forEach(r->r.put("definition",object(r.get("definition"))));return rows;}
    public Map<String,Object> program(String id,long tenant) {
        var rows=jdbc.queryForList("select * from wcs_program where id=? and tenant_id=?",id,tenant);
        if(rows.isEmpty())throw new WcsException(404,"程序不存在");var row=rows.getFirst();row.put("definition",object(row.get("definition")));return row;
    }
    @Transactional public Map<String,Object> save(Map<String,Object> request,long tenant) {
        lifecycle.references();var def=object(request.get("definition"));validate(def);String name=text(request,"name").trim();
        if(name.isBlank() || name.length()>160)throw new WcsException(4223,"程序名称必填且不超过160字符");
        String id=text(request,"id");
        if(id.isBlank()) {id=UUID.randomUUID().toString();jdbc.update("insert into wcs_program(id,tenant_id,name,definition,updated_at) values(?,?,?,?,?)",id,tenant,name,encode(def),System.currentTimeMillis());}
        else if(jdbc.update("update wcs_program set name=?,definition=?,updated_at=?,version=version+1 where id=? and tenant_id=?",name,encode(def),System.currentTimeMillis(),id,tenant)!=1)throw new WcsException(404,"程序不存在");
        return program(id,tenant);
    }
    public List<Map<String,Object>> allPrograms(){return jdbc.queryForList("select id,tenant_id,name,project_path from wcs_program order by tenant_id,id");}
    @Transactional public void createProgram(String id,long tenant,String name,Map<String,Object> definition){lifecycle.references();validate(definition);jdbc.update("insert into wcs_program(id,tenant_id,name,definition,updated_at) values(?,?,?,?,?)",id,tenant,name,encode(definition),System.currentTimeMillis());}
    public void projectPath(String id,long tenant,String path){jdbc.update("update wcs_program set project_path=? where id=? and tenant_id=?",path,id,tenant);}
    public Map<String,Object> latest(String program,long tenant){var rows=jdbc.queryForList("select id from wcs_program_run where program_id=? and tenant_id=? order by started_at desc limit 1",program,tenant);return rows.isEmpty()?Map.of():run(String.valueOf(rows.getFirst().get("id")),tenant);}
    public List<Map<String,Object>> parameters(long tenant,String scope) {return jdbc.queryForList("select name,value_type,value_json,version from wcs_program_parameter where tenant_id=? and scope_id=? order by name",tenant,scope).stream().map(r->{r.put("value",parse(String.valueOf(r.remove("value_json"))));return r;}).toList();}
    public Map<String,Object> values(long tenant,String scope) {var result=new LinkedHashMap<String,Object>();for(var p:parameters(tenant,scope))result.put(String.valueOf(p.get("name")),p.get("value"));return result;}
    public Map<String,Object> system(long tenant) {var values=new LinkedHashMap<String,Object>();var versions=new LinkedHashMap<String,Object>();for(var p:parameters(tenant,"system")){values.put(String.valueOf(p.get("name")),p.get("value"));versions.put(String.valueOf(p.get("name")),p.get("version"));}return Map.of("system",values,"versions",versions);}
    @Transactional public void set(long tenant,String scope,String name,String type,Object value,long version) {
        name(name);touchParameterProject(tenant,scope);
        if(!Set.of("number","string","boolean","json").contains(type))throw new WcsException(4223,"参数类型无效");
        if((type.equals("number") && !(value instanceof Number)) || (type.equals("string") && !(value instanceof String)) || (type.equals("boolean") && !(value instanceof Boolean)))throw new WcsException(4223,"参数值与类型不匹配");
        String json=encode(value);if(json.length()>65536)throw new WcsException(4223,"单个参数超过64KiB");
        if(version==0) {
            if(jdbc.queryForObject("select count(*) from wcs_program_parameter where tenant_id=? and scope_id=?",Long.class,tenant,scope)>=256)throw new WcsException(4223,"参数数量超过256");
            try {jdbc.update("insert into wcs_program_parameter(tenant_id,scope_id,name,value_type,value_json) values(?,?,?,?,?)",tenant,scope,name,type,json);}
            catch(org.springframework.dao.DuplicateKeyException e){throw new WcsException(409,"参数已存在，请刷新");}
        } else if(jdbc.update("update wcs_program_parameter set value_type=?,value_json=?,version=version+1 where tenant_id=? and scope_id=? and name=? and version=?",type,json,tenant,scope,name,version)!=1)throw new WcsException(409,"参数并发修改冲突，请刷新后重试");
    }
    public void runtimeSet(long tenant,String name,Object value,long version) {
        var row=parameters(tenant,"system").stream().filter(p->name.equals(p.get("name"))).findFirst().orElseThrow(()->new WcsException(4223,"系统参数未定义: "+name));
        set(tenant,"system",name,String.valueOf(row.get("value_type")),value,version);
    }
    @Transactional public void deleteParameter(long tenant,String scope,String name,long version) {
        touchParameterProject(tenant,scope);
        if(jdbc.update("delete from wcs_program_parameter where tenant_id=? and scope_id=? and name=? and version=?",tenant,scope,name,version)!=1)
            throw new WcsException(409,"参数已变化，请刷新");
    }
    private void touchParameterProject(long tenant,String scope) {
        if("system".equals(scope))return;
        lifecycle.references();
        if(jdbc.update("update wcs_program set version=version+1,updated_at=? where tenant_id=? and id=?",
                System.currentTimeMillis(),tenant,scope)!=1)throw new WcsException(404,"程序不存在");
    }
    public Map<String,Object> run(String id,long tenant) {
        var rows=jdbc.queryForList("select * from wcs_program_run where id=? and tenant_id=?",id,tenant);if(rows.isEmpty())throw new WcsException(404,"运行实例不存在");
        var row=rows.getFirst();for(String key:List.of("snapshot","parameters","current_stack","last_step","fault","result","protocol_operation"))if(row.get(key)!=null)row.put(key,parse(String.valueOf(row.get(key))));return row;
    }
    public List<Map<String,Object>> runs(long tenant) {return jdbc.queryForList("select id,program_id,state,current_node,error_code,error_source,message,started_at,updated_at,finished_at,protocol_operation from wcs_program_run where tenant_id=? and program_id is not null order by started_at desc limit 200",tenant).stream().map(row->{ProtocolTerminalView.project(row);row.remove("protocol_operation");return row;}).toList();}
    public Map<String,Object> existing(long tenant,String request) {var rows=jdbc.queryForList("select id from wcs_program_run where tenant_id=? and request_id=?",tenant,request);return rows.isEmpty()?null:run(String.valueOf(rows.getFirst().get("id")),tenant);}
    void lockExecutionApps(long tenant,Map<String,Object> snapshot,Long... contextualApps) {
        var ids=new TreeSet<Long>();
        for(Long app:contextualApps)if(app!=null)ids.add(app);
        var defs=new ArrayList<Map<String,Object>>();defs.add(snapshot);
        for(var def:object(snapshot.get("programs")).values())defs.add(object(def));
        for(var d:defs)if(d.get("nodes") instanceof List<?>)for(var node:flatten(d))
            if("PROTOCOL".equals(node.get("type")))ids.add(number(node.get("appId")));
        for(Long app:ids)if(jdbc.queryForList("select id from wcs_application where id=? and tenant_id=? for update",Long.class,app,tenant).isEmpty())
            throw new WcsException(409,"作业关联的应用已变更");
    }
    /** Only a local operator's new Start can recover a lease already held when they clicked. */
    @Transactional public String createOperatorRun(String id,long tenant,long operatorId,String program,String request,Map<String,Object> snapshot,String confirmation) {
        lifecycle.references();
        if(jdbc.queryForList("select id from wcs_program where id=? and tenant_id=? for update",String.class,program,tenant).isEmpty())
            throw new WcsException(404,"程序不存在");
        var replay=existing(tenant,request);
        if(replay!=null) {
            var original=object(replay.get("snapshot"));
            if(!program.equals(replay.get("program_id")) || !Objects.equals(original.get("input"),snapshot.get("input"))
                    || !confirmation.equals(text(object(original.get("confirmedNavigationRestart")),"token")))
                throw new WcsException(409,"请求号已用于不同运行输入");
            return text(replay,"id");
        }
        lockExecutionApps(tenant,snapshot);
        // The runtime can have assembled this snapshot before another operator removes a child project.
        // Validate inside the same resource lock that creates the run.
        for(String child:object(snapshot.get("programs")).keySet())
            if(!child.equals(program) && jdbc.queryForList("select id from wcs_program where id=? and tenant_id=?",String.class,child,tenant).isEmpty())
                throw new WcsException(409,"运行快照中的子程序已删除，请刷新工程");
        var active=jdbc.queryForList("""
                select r.snapshot from wcs_program_run r where r.program_id=? and r.tenant_id=? and r.finished_at is null
                and not exists (select 1 from wcs_open_work w where w.run_id=r.id)
                """,String.class,program,tenant);
        if(active.stream().anyMatch(json->!object(object(json).get("restartNavigationLeases")).isEmpty()))
            throw new WcsException(409,"当前程序已在重新运行，请查看本次运行进度");
        var holders=jdbc.queryForList("""
                select l.app_id,l.run_id,l.node_id,r.snapshot,
                    (select c.request_id from wcs_agv_navigation_command c where c.app_id=l.app_id and c.tenant_id=r.tenant_id
                     order by c.created_at desc,c.id desc limit 1) as request_id from wcs_program_app_lease l
                join wcs_program_run r on r.id=l.run_id join wcs_application a on a.id=l.app_id
                where r.program_id=? and r.tenant_id=? and r.finished_at is not null
                  and r.state in ('failed','cancelled','interrupted') and l.invocation_id is null
                  and a.adapter_type='seer_agv' and a.tenant_id=r.tenant_id
                  and not exists (select 1 from wcs_open_work w where w.run_id=r.id)
                """,program,tenant);
        if(!holders.isEmpty()) {
            var targets=new LinkedHashMap<String,Object>();
            var origins=new LinkedHashMap<String,Object>();
            for(var holder:holders) {
                String app=text(holder,"app_id");
                targets.put(app,holder.get("run_id"));
                if(holder.get("request_id")!=null)origins.put(app,navigationOrigin(holder,app,text(holder,"request_id")));
            }
            snapshot.put("restartNavigationLeases",targets);
            snapshot.put("restartNavigationOrigins",origins);
        }
        Map<String,Object> challenge=confirmation.isEmpty()?Map.of():consumeNavigationConfirmation(tenant,operatorId,program,id,snapshot,confirmation);
        if(!challenge.isEmpty()) {
            var visible=new LinkedHashMap<>(challenge);
            visible.remove("signature");snapshot.put("confirmedNavigationRestart",visible);
        }
        createRun(id,tenant,program,request,snapshot);
        if(!challenge.isEmpty())snapshot.put("confirmedNavigationRestart",challenge);
        return id;
    }
    /** A retry can hold a command sent by an earlier run. A newer 3051 starts a new provenance chain. */
    static Map<String,Object> navigationOrigin(Map<String,Object> holder,String app,String request) {
        var snapshot=object(holder.get("snapshot"));
        var inherited=object(object(snapshot.get("restartNavigationOrigins")).get(app));
        if(request.equals(inherited.get("requestId")))return inherited;
        return Map.of("runId",text(holder,"run_id"),"nodeId",text(holder,"node_id"),"requestId",request);
    }
    private Map<String,Object> consumeNavigationConfirmation(long tenant,long operatorId,String program,String newRun,Map<String,Object> snapshot,String token) {
        if(!token.matches("[a-f0-9-]{36}:[a-f0-9-]{36}"))throw new WcsException(409,"导航取消确认无效，请重新核对现场");
        String issuer=token.substring(0,36);
        var rows=jdbc.queryForList("""
                select r.snapshot,e.detail from wcs_program_run r join wcs_program_event e on e.run_id=r.id
                where r.id=? and r.tenant_id=? and r.program_id=? and r.state='failed' and e.event_type='protocolFailure'
                order by e.seq desc limit 1
                """,issuer,tenant,program);
        if(rows.isEmpty())throw new WcsException(409,"该程序没有对应的导航取消确认");
        var row=rows.getFirst();
        var evidence=object(object(row.get("detail")).get("evidence"));
        var challenge=object(evidence.get("navigationRestartConfirmation"));
        if(!token.equals(challenge.get("token")) || number(challenge.get("expiresAt"))<=System.currentTimeMillis()
                || !Objects.equals(challenge.getOrDefault("leaseRunId",challenge.get("previousRunId")),object(snapshot.get("restartNavigationLeases")).get(text(challenge,"appId"))))
            throw new WcsException(409,"导航取消确认已过期或设备占用已变化，请重新核对现场");
        var original=object(row.get("snapshot"));
        var normalized=object(encode(snapshot));
        for(String field:List.of("nodes","programs","input","parameters"))if(!Objects.equals(original.get(field),normalized.get(field)))
            throw new WcsException(409,"程序或运行输入已变化，请重新核对现场");
        jdbc.queryForObject("select id from wcs_program_run where id=? for update",String.class,issuer);
        if(jdbc.queryForObject("select count(*) from wcs_program_event where run_id=? and event_type='navigationCancelConfirmed'",Long.class,issuer)>0)
            throw new WcsException(409,"该导航取消确认已使用，请查看上次运行");
        long seq=jdbc.queryForObject("select coalesce(max(seq),0)+1 from wcs_program_event where run_id=?",Long.class,issuer);
        jdbc.update("insert into wcs_program_event(run_id,seq,node_id,event_type,detail,created_at) values(?,?,?,'navigationCancelConfirmed',?,?)",
                issuer,seq,challenge.get("nodeId"),encode(Map.of("newRunId",newRun,"appId",challenge.get("appId"),"operatorId",operatorId)),System.currentTimeMillis());
        return challenge;
    }
    @Transactional public void createRun(String id,long tenant,String program,String request,Map<String,Object> snapshot) {
        long now=System.currentTimeMillis();
        executorOwner.assertLive();lifecycle.references();jdbc.update("insert into wcs_program_run(id,tenant_id,program_id,request_id,state,snapshot,parameters,started_at,updated_at,message,owner_generation) values(?,?,?,?,'running',?,?,?,?,'任务已开始',?)",id,tenant,program,request,encode(snapshot),encode(snapshot.get("parameters")),now,now,executorOwner.id());
    }
    public void state(String id,String state,String message) {jdbc.update("update wcs_program_run set state=?,message=?,state_version=state_version+1,updated_at=? where id=? and finished_at is null",state,message,System.currentTimeMillis(),id);}
    @Transactional public void progress(String id,Map<String,Object> event,long seq) {
        String detail=encode(event);if(detail.length()>524288)throw new WcsException(4223,"运行消息过大");
        jdbc.update("update wcs_program_run set current_node=?,current_stack=?,parameters=?,last_step=coalesce(?,last_step),state_version=state_version+1,updated_at=? where id=?",
                event.get("nodeId"),encode(event.getOrDefault("stack",List.of())),encode(event.getOrDefault("rootParameters",event.getOrDefault("parameters",Map.of()))),
                event.get("publicStep")==null?null:encode(event.get("publicStep")),System.currentTimeMillis(),id);
        jdbc.update("insert into wcs_program_event(run_id,seq,node_id,event_type,detail,created_at) values(?,?,?,?,?,?)",id,seq,event.get("nodeId"),event.get("type"),detail,System.currentTimeMillis());
    }
    public List<Map<String,Object>> events(String id) {
        var rows=jdbc.queryForList("select * from wcs_program_event where run_id=? order by seq desc limit 200",id);
        for(var row:rows) {
            var detail=object(row.get("detail"));
            if("protocolFailure".equals(row.get("event_type")))
                object(object(detail.get("evidence")).get("navigationRestartConfirmation")).remove("signature");
            row.put("detail",detail);
        }
        return rows;
    }
    public List<Map<String,Object>> leases(String id) {return jdbc.queryForList("select app_id,node_id,invocation_id,uncertain from wcs_program_app_lease where run_id=?",id);}
    public void finish(String id,String state,String code,String source,String message,Object parameters) {
        finish(id,state,code,source,message,parameters,null,null,null);
    }
    @Transactional
    public void finish(String id,String state,String code,String source,String message,Object parameters,
                       String effect,Map<String,Object> fault,Map<String,Object> result) {
        long now=System.currentTimeMillis();
        String reason=message==null?"":message.substring(0,Math.min(2000,message.length()));
        if(fault!=null&&!fault.containsKey("diagnostic")){
            fault=new LinkedHashMap<>(fault);
            fault.put("diagnostic",com.cayleywcs.common.diagnostic.Diagnostics.of(code,source,message));
        }
        int updated=jdbc.update("""
                update wcs_program_run set state=?,error_code=?,error_source=?,message=?,finished_at=?,updated_at=?,
                  parameters=coalesce(?,parameters),effect=coalesce(?,effect),fault=?,result=coalesce(?,result),state_version=state_version+1
                where id=? and finished_at is null
                """,state,code,source,reason,now,now,parameters==null?null:encode(parameters),effect,
                fault==null?null:encode(fault),result==null?null:encode(result),id);
        if (updated==0) return;
        if (fault!=null) {
            Long seq=jdbc.queryForObject("select coalesce(max(seq),0)+1 from wcs_program_event where run_id=?",Long.class,id);
            var step=object(fault.get("step"));
            var detail=Map.of("publicStep",step,"code",fault.get("code"));
            jdbc.update("insert into wcs_program_event(run_id,seq,node_id,event_type,detail,created_at) values(?,?,?,'fault',?,?)",
                    id,seq,step.get("nodeId"),encode(detail),now);
        }
        jdbc.update("""
                update wcs_open_control set state='NOT_EXECUTED', message=?,updated_at=?
                where run_id=? and state in ('PENDING_BOUNDARY','ACCEPTED')
                """,reason,now,id);
        if (!"completed".equals(state)) finishDirect(id,reason,code);
    }

    private void finishDirect(String id,String reason,String code) {
        long numeric=-1L;
        try { numeric=Long.parseLong(code); } catch (NumberFormatException ignored) {}
        jdbc.update("""
                update wcs_task t set status='failed',error_code=?,held_reason=?,finish_time=CURRENT_TIMESTAMP,
                  last_update_time=CURRENT_TIMESTAMP,version=version+1,
                  physical_started=t.physical_started or r.effect in ('UNKNOWN','PARTIAL','COMPLETE')
                from wcs_open_work w join wcs_program_run r on r.id=w.run_id
                where w.run_id=? and w.direct_task_id=t.id
                  and t.status not in ('completed','failed','cancelled')
                """,numeric,reason.substring(0,Math.min(1000,reason.length())),id);
    }

    public void effect(String id,String effect,Map<String,Object> result) {
        jdbc.update("update wcs_program_run set effect=?,result=coalesce(?,result),state_version=state_version+1,updated_at=? where id=? and finished_at is null",
                effect,result==null?null:encode(result),System.currentTimeMillis(),id);
    }

    public List<Map<String,Object>> eventsAfter(String id,long after,int limit) {
        return jdbc.queryForList("""
                select seq,node_id,event_type,created_at,detail from wcs_program_event
                where run_id=? and seq>? order by seq limit ?
                """, id,after,limit);
    }

    @Transactional public void stopRecovered(String id){
        var row=jdbc.queryForList("select protocol_operation from wcs_program_run where id=? and state='reconciling_after_restart' and finished_at is null for update",id);
        if(row.isEmpty())throw new WcsException(409,"任务不在原动作核对中");
        var op=object(row.getFirst().get("protocol_operation"));
        if(op.get("deadlineAt") instanceof Number end && System.currentTimeMillis()>=end.longValue()){
            finish(id,"failed","PROTOCOL_EXCEPTION_TIMEOUT","engine","受理停止时原异常等待已超时，保留设备核对",null,null,null,null);
        }else finish(id,"cancelled","CANCELLED","engine","流程已停止；设备状态与实物效果保留核对",null,null,null,null);
    }

    @Transactional public void expireRecovered(){
        long now=System.currentTimeMillis();
        for(var row:jdbc.queryForList("select id,protocol_operation from wcs_program_run where state='reconciling_after_restart' and finished_at is null for update skip locked")){
            var op=object(row.get("protocol_operation"));String id=String.valueOf(row.get("id"));
            var publicOp=new LinkedHashMap<>(op);publicOp.remove("rmRecovery");
            if(op.containsKey("reconciledResult") && op.get("startedAt") instanceof Number began && op.get("deadlineAt") instanceof Number deadline && op.get("reconciledAt") instanceof Number received && received.longValue()>=began.longValue() && received.longValue()<deadline.longValue()){
                finish(id,"interrupted","PROGRAM_STACK_RECONCILIATION","engine","原 RM 动作已核实完成，程序栈已中断，保留实物证据核对",null,null,Map.of("code","PROGRAM_STACK_RECONCILIATION","source","engine"),null);
            }else if(!(op.get("startedAt") instanceof Number start) || now<start.longValue()){
                finish(id,"interrupted","CLOCK_UNCERTAIN","engine","无法证实停机时长，保留原动作待核对",null,null,null,null);
            }else if(op.get("deadlineAt") instanceof Number end && now>=end.longValue()){
                var fault=new LinkedHashMap<String,Object>();
                fault.put("code","PROTOCOL_EXCEPTION_TIMEOUT");fault.put("source","engine");fault.put("operation",publicOp);
                if(publicOp.get("rmError") instanceof Map<?,?> error)fault.put("rmError",error);
                finish(id,"failed","PROTOCOL_EXCEPTION_TIMEOUT","engine","原异常等待已超时，保留设备与实物核对",null,null,fault,null);
            }
        }
    }
    @Transactional public void recover(){recover(false);}
    @Transactional public void recoverAbandoned(){recover(true);}
    private void recover(boolean skipLive) {
        var open=jdbc.queryForList("select id,protocol_operation,owner_generation from wcs_program_run where finished_at is null and state<>'reconciling_after_restart'");
        for(var row:open){
            if(skipLive && !executorOwner.abandoned(jdbc,(Long)row.get("owner_generation")))continue;
            String id=String.valueOf(row.get("id"));var op=object(row.get("protocol_operation"));
            jdbc.update("update wcs_program_app_lease set uncertain=true where run_id=?",id);
            if(ProtocolTerminalView.terminal(op)){
                var fault=ProtocolTerminalView.fault(op,null);String code="EXCEPTION_TIMEOUT".equals(op.get("phase"))?"PROTOCOL_EXCEPTION_TIMEOUT":text(op,"rawCode");
                finish(id,"failed",code,text(fault,"source"),text(op,"reason"),null,null,fault,null);continue;
            }
            if("WAITING_RECOVERY".equals(op.get("phase")) && op.get("startedAt") instanceof Number start && op.get("deadlineAt") instanceof Number end && start.longValue()<=System.currentTimeMillis() && end.longValue()>start.longValue()){
                // The JS stack and live transport cannot be reconstructed. Keep the original deadline and ownership.
                state(id,"reconciling_after_restart","服务重启，仅核对原动作，禁止自动重发或推进");
            }else finish(id,"interrupted","PROCESS_RESTART","engine","服务重启，原任务保留待核对",null,null,null,null);
        }
        jdbc.update("update wcs_program_app_lease set uncertain=true where run_id in(select id from wcs_program_run where finished_at is not null) and not uncertain");
    }
}
