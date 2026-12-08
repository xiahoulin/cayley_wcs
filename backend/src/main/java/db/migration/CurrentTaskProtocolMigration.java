package db.migration;

import com.cayleywcs.program.ProgramProjectCodec;
import java.sql.*;
import java.util.*;
import static com.cayleywcs.program.ProgramJson.*;

/** One-time V43 rewrite. Only protocol references in typed nodes change, never user parameters or script literals. */
public final class CurrentTaskProtocolMigration {
    private CurrentTaskProtocolMigration(){}
    private record Ref(long tenant,long protocol) {}
    public static void apply(Connection db)throws SQLException {
        var refs=new HashMap<Long,Ref>();
        try(var s=db.createStatement();var r=s.executeQuery("select id,tenant_id,protocol_id from wcs_protocol_revision")){
            while(r.next())refs.put(r.getLong(1),new Ref(r.getLong(2),r.getLong(3)));
        }
        // A previous schema allowed many contracts with the same code. Keep only the most recent saved definition.
        try(var s=db.createStatement()){
            s.execute("""
                create table wcs_task_contract_current (
                  tenant_id bigint not null,app_id bigint not null references wcs_application(id),code varchar(64) not null,
                  name varchar(160) not null,points text not null,created_at bigint not null,
                  primary key (tenant_id,app_id,code))
                """);
            s.execute("""
                insert into wcs_task_contract_current(tenant_id,app_id,code,name,points,created_at)
                select x.tenant_id,x.app_id,x.code,x.name,x.points,x.created_at from wcs_task_contract x where not exists
                (select 1 from wcs_task_contract n where n.tenant_id=x.tenant_id and n.app_id=x.app_id and n.code=x.code and n.revision>x.revision)
                """);
            s.execute("drop table wcs_task_contract");
            s.execute("alter table wcs_task_contract_current rename to wcs_task_contract");
            s.execute("alter table wcs_program_task_publication add column protocol_id bigint references wcs_protocol(id)");
        }
        rewriteRows(db,refs,false);rewriteRows(db,refs,true);
        try(var s=db.createStatement();var r=s.executeQuery("""
                select tenant_id,owner_app_id,task_code,task_version,protocol_revision,downstream_revision,snapshot
                  from wcs_program_task_publication
                """);var update=db.prepareStatement("""
                update wcs_program_task_publication set protocol_id=?,snapshot=?
                 where tenant_id=? and owner_app_id=? and task_code=? and task_version=?
                """)){
            while(r.next()){
                long tenant=r.getLong(1);var snap=object(r.getString(7));Object rev=r.getObject(5);
                boolean stacker="stacker".equals(snap.get("protocolMode"))||r.getObject(6)!=null;
                if(stacker){
                    if(rev==null)throw new SQLException("WCS 上位任务缺少原协议归属，不能迁移");
                    update.setLong(1,lookup(refs,tenant,rev));snap.put("protocolMode","stacker");
                }else update.setNull(1,Types.BIGINT);
                transform(snap,tenant,refs);
                // The TASK node retains the operator's explicit mappings. Defaults follow the live fields.
                snap.remove("inputMappings");snap.remove("outputMappings");snap.remove("taskOutputs");
                update.setString(2,encode(snap));update.setLong(3,tenant);update.setLong(4,r.getLong(2));
                update.setString(5,r.getString(3));update.setLong(6,r.getLong(4));update.executeUpdate();
            }
        }
        try(var s=db.createStatement()){
            for(String column:List.of("downstream_revision","protocol_revision","protocol_fingerprint","inputs","outputs"))
                s.execute("alter table wcs_program_task_publication drop column "+column);
        }
    }
    private static void rewriteRows(Connection db,Map<Long,Ref> refs,boolean runs)throws SQLException{
        String table=runs?"wcs_program_run":"wcs_program",col=runs?"snapshot":"definition";
        try(var s=db.createStatement();var r=s.executeQuery("select id,tenant_id,"+col+" from "+table);
            var update=db.prepareStatement("update "+table+" set "+col+"=? where id=? and tenant_id=?")){
            while(r.next()){
                var doc=object(r.getString(3));long tenant=r.getLong(2);
                boolean changed=transform(doc,tenant,refs);
                if(runs&&doc.remove("taskOutputs")!=null)changed=true;
                if(changed){
                    update.setString(1,encode(doc));update.setString(2,r.getString(1));update.setLong(3,tenant);update.executeUpdate();
                }
            }
        }
    }
    private static boolean transform(Map<String,Object> doc,long tenant,Map<Long,Ref> refs)throws SQLException{
        boolean changed=false;
        if(doc.get("nodes") instanceof List<?>){
            for(var n:flatten(doc)){
                if("PROTOCOL".equals(n.get("type"))&&n.get("revisionId")!=null){
                    n.put("protocolId",lookup(refs,tenant,n.remove("revisionId")));changed=true;
                }else if("TASK".equals(n.get("type"))&&n.containsKey("protocolRevision")){
                    var rev=n.remove("protocolRevision");changed=true;
                    if(rev!=null&&"stacker".equals(n.get("protocolMode")))n.put("protocolId",lookup(refs,tenant,rev));
                }
            }
            if(changed&&doc.containsKey("sourceJs"))doc.put("sourceJs",ProgramProjectCodec.javascript(doc));
        }
        if(doc.get("directNode") instanceof Map<?,?>){
            var n=object(doc.get("directNode"));if(n.get("revisionId")!=null){
                n.put("protocolId",lookup(refs,tenant,n.remove("revisionId")));changed=true;
            }
        }
        for(var sub:object(doc.get("programs")).values())changed|=transform(object(sub),tenant,refs);
        return changed;
    }
    private static long lookup(Map<Long,Ref> refs,long tenant,Object rev)throws SQLException{
        var resolved=refs.get(number(rev));
        if(resolved==null||resolved.tenant()!=tenant)throw new SQLException("WCS 工程存在无法核对租户归属的旧协议引用 "+rev);
        return resolved.protocol();
    }
}
