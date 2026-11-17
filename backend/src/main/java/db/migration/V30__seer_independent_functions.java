package db.migration;

import com.cayleywcs.adapter.seer.SeerFunctionCatalog;
import com.cayleywcs.program.ProgramJson;
import com.cayleywcs.protocol.contract.impl.ProtocolContractServiceImpl;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.*;
import java.util.*;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/** Append independent definitions; never rewrite published snapshots or historical runs. */
public class V30__seer_independent_functions extends BaseJavaMigration {
    private static final ObjectMapper JSON=new ObjectMapper().findAndRegisterModules();
    @Override public void migrate(Context context)throws Exception {
        var db=context.getConnection();
        execute(db,"alter table wcs_protocol add column function_api integer",
                "alter table wcs_protocol add column superseded boolean not null default false",
                "create table wcs_seer_function_binding (app_id bigint not null,api integer not null,protocol_id bigint not null,revision_id bigint not null,tenant_id bigint not null,primary key(app_id,api),foreign key(app_id,tenant_id) references wcs_application(id,tenant_id),foreign key(protocol_id,app_id,tenant_id) references wcs_protocol(id,app_id,tenant_id),foreign key(revision_id,protocol_id,tenant_id) references wcs_protocol_revision(id,protocol_id,tenant_id))",
                "create table wcs_seer_split_audit (id bigserial primary key,entity_type varchar(32) not null,entity_id varchar(64) not null,tenant_id bigint not null,before_payload text not null,after_payload text not null,created_at bigint not null)");
        var apps=rows(db,"select * from wcs_application where adapter_type='seer_agv' and device_type='agv' and is_valid=true order by id");
        Map<Long,Map<Integer,Long>> targets=new HashMap<>();Map<Long,Map<String,Object>> oldRevisions=new HashMap<>();
        for(var app:apps) {
            long id=num(app.get("id")),tenant=num(app.get("tenant_id"));
            if(!rows(db,"select * from wcs_program_app_lease where app_id=?",id).isEmpty())throw new IllegalStateException("仙工应用仍被任务占用，迁移前须完成现场核对: "+id);
            var owned=rows(db,"select * from wcs_protocol where app_id=? order by id",id);
            for(var p:owned)for(var r:rows(db,"select * from wcs_protocol_revision where protocol_id=?",p.get("id")))oldRevisions.put(num(r.get("id")),r);
            var selected=oldRevisions.get(app.get("protocol_revision_id")==null?0:num(app.get("protocol_revision_id")));
            Map<String,com.cayleywcs.protocol.entity.ProtocolPointEntity> priorPoints=new HashMap<>();
            if(selected!=null)for(var point:JSON.readValue(selected.get("points").toString(),com.cayleywcs.protocol.entity.ProtocolPointEntity[].class))priorPoints.put(point.getField_name(),point);
            boolean navigation=selected==null || JSON.readTree(selected.get("points").toString()).findValuesAsText("field_name").contains("nav_station");
            var bindings=new LinkedHashMap<Integer,Long>();Map<Integer,Long> protocols=new HashMap<>();
            for(int api:SeerFunctionCatalog.APIS) {
                long pid=insert(db,"wcs_protocol",map("app_id",id,"tenant_id",tenant,"creator","migration-V30","legacy_template",false,"protocol_code","SEER_"+id+"_"+api,
                        "protocol_name",app.get("app_name")+" · "+SeerFunctionCatalog.name(api)+" ("+api+")","protocol_type","tcp","status",api==3051&&!navigation?"disabled":"enabled","version","1","lifecycle_state","draft","row_version",0,"function_api",api,"data_format","{}","transport_template","{}"));
                var points=new ArrayList<com.cayleywcs.protocol.entity.ProtocolPointEntity>();
                for(var reference:SeerFunctionCatalog.points(pid,api)) {
                    var prior=priorPoints.get(reference.getField_name());
                    var p=prior!=null && Objects.equals(prior.getAddress(),reference.getAddress())?JSON.convertValue(prior,com.cayleywcs.protocol.entity.ProtocolPointEntity.class):reference;
                    p.setId(null);p.setProtocol_id(pid);p.setTemplate_version(4L);p.setDirection(reference.getDirection());p.setOperation(reference.getOperation());p.setPoint_scope(reference.getPoint_scope());
                    points.add(p);
                }
                for(var p:points) {
                    p.setCreate_time(null);p.setLast_update_time(null);
                    p.setTenant_id(tenant);p.setCreator("migration-V30");p.setIs_valid(true);p.setRow_version(0L);
                    p.setActive_identity(com.cayleywcs.protocol.contract.PointContractValidator.identity(p));
                    Map<String,Object> values=JSON.convertValue(p,Map.class);values.values().removeIf(Objects::isNull);
                    p.setId(insert(db,"wcs_protocol_point",values));
                }
                String encoded=JSON.writeValueAsString(points);
                long rid=insert(db,"wcs_protocol_revision",map("protocol_id",pid,"tenant_id",tenant,"creator","migration-V30","revision",1,"protocol_type","tcp","fingerprint",ProtocolContractServiceImpl.hash(encoded),"points",encoded));
                update(db,"update wcs_protocol set lifecycle_state='published',published_revision_id=?,row_version=1 where id=?",rid,pid);
                update(db,"insert into wcs_seer_function_binding(app_id,api,protocol_id,revision_id,tenant_id) values(?,?,?,?,?)",id,api,pid,rid,tenant);
                bindings.put(api,rid);protocols.put(api,pid);
            }
            targets.put(id,bindings);
            if(app.get("protocol_id")!=null)for(var fault:rows(db,"select * from wcs_fault_code where protocol_id=?",app.get("protocol_id"))) {
                var copy=new LinkedHashMap<>(fault);copy.remove("id");copy.put("protocol_id",protocols.get(1020));insert(db,"wcs_fault_code",copy);
            }
            for(var p:owned) {
                update(db,"update wcs_protocol set superseded=true where id=?",p.get("id"));
                audit(db,"protocol",p.get("id"),tenant,p,rows(db,"select * from wcs_protocol where id=?",p.get("id")).getFirst());
            }
            update(db,"update wcs_application set protocol_id=?,protocol_revision_id=?,configuration_epoch=configuration_epoch+1,configuration_state='active' where id=?",protocols.get(1020),bindings.get(1020),id);
            audit(db,"application",id,tenant,app,rows(db,"select * from wcs_application where id=?",id).getFirst());
        }
        for(var program:rows(db,"select * from wcs_program order by id")) {
            Map<String,Object> definition=ProgramJson.object(program.get("definition"));
            var original=ProgramJson.encode(definition);Set<String> ids=new HashSet<>();ProgramJson.flatten(definition).forEach(n->ids.add(ProgramJson.text(n,"id")));
            for(var node:new ArrayList<>(ProgramJson.flatten(definition))) {
                if(!"PROTOCOL".equals(node.get("type")))continue;
                long app=num(node.get("appId")),revision=num(node.get("revisionId"));
                if(!targets.containsKey(app) || !oldRevisions.containsKey(revision))continue;
                var old=oldRevisions.get(revision);
                var owner=rows(db,"select app_id,tenant_id from wcs_protocol where id=?",old.get("protocol_id")).getFirst();
                if(num(owner.get("app_id"))!=app || num(owner.get("tenant_id"))!=num(program.get("tenant_id")))throw new IllegalStateException("程序协议归属异常，拒绝自动迁移");
                migrateNode(node,targets.get(app),JSON.readValue(old.get("points").toString(),List.class),ids);
            }
            if(!original.equals(ProgramJson.encode(definition))) {
                ProgramJson.validate(definition);
                update(db,"update wcs_program set definition=?,version=version+1,updated_at=? where id=?",ProgramJson.encode(definition),System.currentTimeMillis(),program.get("id"));
                audit(db,"program",program.get("id"),num(program.get("tenant_id")),program,rows(db,"select * from wcs_program where id=?",program.get("id")).getFirst());
            }
        }
    }
    static void migrateNode(Map<String,Object> node,Map<Integer,Long> bindings,List<Map<String,Object>> oldPoints,Set<String> ids) {
        var outputs=new LinkedHashMap<>(ProgramJson.object(node.get("outputs")));boolean execute="execute".equals(node.get("operation"));
        Set<String> completion=Set.of("arrived","task_status","target_id","current_station","is_stop");
        if(execute && outputs.keySet().stream().allMatch(k->completion.contains(k)||Set.of("ret_code","err_msg").contains(k))) {
            var done=new LinkedHashMap<String,Object>();outputs.keySet().stream().filter(completion::contains).toList().forEach(k->done.put(k,outputs.remove(k)));
            node.put("revisionId",bindings.get(3051));node.put("outputs",outputs);node.put("completionOutputs",done);return;
        }
        var original=new LinkedHashMap<>(node);String parent=ProgramJson.text(node,"id");
        var children=new ArrayList<Map<String,Object>>();var sources=new ArrayList<String>();
        if(execute) {
            var command=new LinkedHashMap<>(original);String id=nextId(ids);command.put("id",id);command.put("label","导航并等待到站");command.put("revisionId",bindings.get(3051));command.put("outputs",Map.of());children.add(command);sources.add(id);
        }
        boolean legacyRaw=oldPoints.stream().anyMatch(p->"business".equals(p.get("point_scope")) && String.valueOf(p.get("field_name")).startsWith("seer_"));
        boolean receipt=oldPoints.stream().anyMatch(p->"nav_send_success".equals(p.get("field_name")));
        for(int api:SeerFunctionCatalog.QUERIES) {
            String id=nextId(ids);var child=map("id",id,"label",SeerFunctionCatalog.name(api),"type","PROTOCOL","appId",original.get("appId"),"revisionId",bindings.get(api),"operation","read",
                    "inputs",Map.of(),"outputs",Map.of(),"timeoutMs",original.getOrDefault("timeoutMs",60000));
            if(legacyRaw)child.put("includeRaw",true);if(receipt && api==1020)child.put("includeLastNavigationReceipt",true);
            children.add(child);sources.add(id);
        }
        var fields=new LinkedHashSet<String>();
        oldPoints.stream().filter(p->"business".equals(p.get("point_scope")) && "response".equals(p.get("direction"))).forEach(p->fields.add(p.get("field_name").toString()));
        if(execute){fields.addAll(completion);fields.addAll(List.of("ret_code","err_msg"));}
        node.clear();node.putAll(map("id",parent,"label",original.getOrDefault("label","旧状态读取（已拆分）"),"type","BLOCK","children",children,"resultSources",sources,"resultFields",fields.stream().toList(),"outputs",outputs));
    }
    private static String nextId(Set<String> ids){String id;do{id="migrated_"+UUID.randomUUID().toString().replace("-","");}while(!ids.add(id));return id;}
    private static Map<String,Object> map(Object... args){var result=new LinkedHashMap<String,Object>();for(int i=0;i<args.length;i+=2)result.put(args[i].toString(),args[i+1]);return result;}
    private static long num(Object value){return Long.parseLong(value.toString());}
    private static void audit(Connection db,String kind,Object id,long tenant,Object before,Object after)throws Exception {
        insert(db,"wcs_seer_split_audit",map("entity_type",kind,"entity_id",id.toString(),"tenant_id",tenant,"before_payload",JSON.writeValueAsString(before),"after_payload",JSON.writeValueAsString(after),"created_at",System.currentTimeMillis()));
    }
    private static long insert(Connection db,String table,Map<String,Object> values)throws Exception {
        String columns=String.join(",",values.keySet().stream().map(k->"\""+k+"\"").toList());
        try(var s=db.prepareStatement("insert into "+table+" ("+columns+") values ("+String.join(",",Collections.nCopies(values.size(),"?"))+")",Statement.RETURN_GENERATED_KEYS)) {
            int i=1;for(Object value:values.values())s.setObject(i++,value instanceof Map || value instanceof Collection?JSON.writeValueAsString(value):value);
            s.executeUpdate();try(var keys=s.getGeneratedKeys()){keys.next();return keys.getLong(1);}
        }
    }
    private static void update(Connection db,String sql,Object... args)throws SQLException {try(var s=db.prepareStatement(sql)){for(int i=0;i<args.length;i++)s.setObject(i+1,args[i]);s.executeUpdate();}}
    private static void execute(Connection db,String... sql)throws SQLException {for(String query:sql)try(var s=db.createStatement()){s.execute(query);}}
    private static List<Map<String,Object>> rows(Connection db,String sql,Object... args)throws SQLException {
        try(var s=db.prepareStatement(sql)){for(int i=0;i<args.length;i++)s.setObject(i+1,args[i]);try(var r=s.executeQuery()){var result=new ArrayList<Map<String,Object>>();var m=r.getMetaData();while(r.next()){var row=new LinkedHashMap<String,Object>();for(int i=1;i<=m.getColumnCount();i++)row.put(m.getColumnLabel(i).toLowerCase(Locale.ROOT),r.getObject(i));result.add(row);}return result;}}
    }
}
