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
        else if(jdbc.update("update wcs_program set name=?,definition=?,updated_at=? where id=? and tenant_id=?",name,encode(def),System.currentTimeMillis(),id,tenant)!=1)throw new WcsException(404,"程序不存在");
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
        name(name);if(!scope.equals("system"))program(scope,tenant);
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
    public void deleteParameter(long tenant,String scope,String name,long version) {
        if(!scope.equals("system"))program(scope,tenant);
        if(jdbc.update("delete from wcs_program_parameter where tenant_id=? and scope_id=? and name=? and version=?",tenant,scope,name,version)!=1)
            throw new WcsException(409,"参数已变化，请刷新");
    }
    public Map<String,Object> run(String id,long tenant) {
        var rows=jdbc.queryForList("select * from wcs_program_run where id=? and tenant_id=?",id,tenant);if(rows.isEmpty())throw new WcsException(404,"运行实例不存在");
        var row=rows.getFirst();for(String key:List.of("snapshot","parameters","current_stack"))if(row.get(key)!=null)row.put(key,parse(String.valueOf(row.get(key))));return row;
    }
    public List<Map<String,Object>> runs(long tenant) {return jdbc.queryForList("select id,program_id,state,current_node,error_code,error_source,message,started_at,finished_at from wcs_program_run where tenant_id=? order by started_at desc limit 200",tenant);}
    public Map<String,Object> existing(long tenant,String request) {var rows=jdbc.queryForList("select id from wcs_program_run where tenant_id=? and request_id=?",tenant,request);return rows.isEmpty()?null:run(String.valueOf(rows.getFirst().get("id")),tenant);}
    @Transactional public void createRun(String id,long tenant,String program,String request,Map<String,Object> snapshot) {
        lifecycle.references();jdbc.update("insert into wcs_program_run(id,tenant_id,program_id,request_id,state,snapshot,parameters,started_at,message) values(?,?,?,?,'running',?,?,?,'任务已开始')",id,tenant,program,request,encode(snapshot),encode(snapshot.get("parameters")),System.currentTimeMillis());
    }
    public void state(String id,String state,String message) {jdbc.update("update wcs_program_run set state=?,message=? where id=? and finished_at is null",state,message,id);}
    @Transactional public void progress(String id,Map<String,Object> event,long seq) {
        String detail=encode(event);if(detail.length()>524288)throw new WcsException(4223,"运行消息过大");
        jdbc.update("update wcs_program_run set current_node=?,current_stack=?,parameters=? where id=?",event.get("nodeId"),encode(event.getOrDefault("stack",List.of())),encode(event.getOrDefault("rootParameters",event.getOrDefault("parameters",Map.of()))),id);
        jdbc.update("insert into wcs_program_event(run_id,seq,node_id,event_type,detail,created_at) values(?,?,?,?,?,?)",id,seq,event.get("nodeId"),event.get("type"),detail,System.currentTimeMillis());
    }
    public List<Map<String,Object>> events(String id) {var rows=jdbc.queryForList("select * from wcs_program_event where run_id=? order by seq desc limit 200",id);rows.forEach(r->r.put("detail",parse(String.valueOf(r.get("detail")))));return rows;}
    public List<Map<String,Object>> leases(String id) {return jdbc.queryForList("select app_id,node_id,invocation_id,uncertain from wcs_program_app_lease where run_id=?",id);}
    public void finish(String id,String state,String code,String source,String message,Object parameters) {
        jdbc.update("update wcs_program_run set state=?,error_code=?,error_source=?,message=?,finished_at=?,parameters=coalesce(?,parameters) where id=?",state,code,source,message==null?"":message.substring(0,Math.min(2000,message.length())),System.currentTimeMillis(),parameters==null?null:encode(parameters),id);
    }
    public void recover() {jdbc.update("update wcs_program_run set state='interrupted',error_code='PROCESS_RESTART',error_source='engine',message='服务重启，未自动重放；核对设备后创建新运行',finished_at=? where finished_at is null",System.currentTimeMillis());jdbc.update("update wcs_program_app_lease set uncertain=true");}
}
