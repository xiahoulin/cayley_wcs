package db.migration;

import java.sql.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static com.cayleywcs.program.ProgramJson.*;
import static org.assertj.core.api.Assertions.*;

class CurrentTaskProtocolMigrationTest {
    @Test void convertsOnlyTypedReferencesRebuildsGeneratedScriptAndKeepsExecutionEvidence()throws Exception {
        try(var db=DriverManager.getConnection("jdbc:h2:mem:currenttask_"+UUID.randomUUID()+";MODE=PostgreSQL")){
            var s=db.createStatement();
            s.execute("create table wcs_application(id bigint primary key)");
            s.execute("insert into wcs_application values(4),(23)");
            s.execute("create table wcs_protocol(id bigint primary key)");
            s.execute("insert into wcs_protocol values(16),(32)");
            s.execute("create table wcs_protocol_revision(id bigint,tenant_id bigint,protocol_id bigint)");
            s.execute("insert into wcs_protocol_revision values(77,1,16),(78,1,32)");
            s.execute("create table wcs_task_contract(tenant_id bigint,app_id bigint,code varchar,revision bigint,name varchar,points text,created_at bigint)");
            s.execute("insert into wcs_task_contract values(1,4,'A',1,'first','[]',1),(1,4,'A',2,'current','[]',2)");
            s.execute("create table wcs_program(id varchar,tenant_id bigint,definition text)");
            s.execute("create table wcs_program_run(id varchar,tenant_id bigint,snapshot text)");
            s.execute("create table wcs_program_task_publication(tenant_id bigint,owner_app_id bigint,task_code varchar,task_version bigint,snapshot text,inputs text,outputs text,protocol_fingerprint varchar,protocol_revision bigint,downstream_revision bigint)");
            var device=Map.of("id","device","type","PROTOCOL","revisionId",78,"appId",23,"operation","read");
            var value=Map.of("revisionId",77,"protocolRevision",78);
            var set=Map.of("type","SET","id","set","target","task.value","value",value);
            var root=Map.of("id","root","type","TASK","protocolMode","stacker","protocolRevision",77,
                    "ownerAppId",4,"children",List.of(device,set));
            var def=Map.of("nodes",List.of(root));
            var bundle=Map.of("nodes",List.of(root),"sourceJs","old","parameters",value);
            var snapshot=Map.of("nodes",List.of(root),"sourceJs","old","programs",Map.of("p",bundle),
                    "taskOutputs",List.of(Map.of("field_name","out")),"input",value,"protocolMode","stacker");
            insert(db,"insert into wcs_program values('p',1,?)",encode(def));
            insert(db,"insert into wcs_program_run values('run',1,?)",encode(snapshot));
            insert(db,"insert into wcs_program_task_publication values(1,4,'TASK',3,?,'[]','[]','previous',77,null)",encode(snapshot));
            CurrentTaskProtocolMigration.apply(db);
            assertThat(str(db,"select name from wcs_task_contract")).isEqualTo("current");
            assertThat(str(db,"select protocol_id from wcs_program_task_publication")).isEqualTo("16");
            assertThat(object(str(db,"select snapshot from wcs_program_task_publication"))).doesNotContainKeys("taskOutputs","inputMappings","outputMappings");
            var current=object(str(db,"select snapshot from wcs_program_run"));
            assertThat(current).doesNotContainKey("taskOutputs").containsEntry("input",value);
            var converted=taskRoot(current);
            assertThat(converted).containsEntry("protocolId",16).doesNotContainKey("protocolRevision");
            assertThat(nodes(converted.get("children")).getFirst()).containsEntry("protocolId",32).doesNotContainKey("revisionId");
            assertThat(nodes(converted.get("children")).getLast()).containsEntry("value",value);
            assertThat(object(object(current.get("programs")).get("p"))).containsEntry("parameters",value);
            assertThat(current.get("sourceJs")).isEqualTo(com.cayleywcs.program.ProgramProjectCodec.javascript(current));
            assertThat(object(str(db,"select definition from wcs_program")).get("nodes")).isEqualTo(current.get("nodes"));
        }
    }
    private static void insert(Connection c,String sql,String s)throws SQLException{
        try(var q=c.prepareStatement(sql)){q.setString(1,s);q.executeUpdate();}
    }
    private static String str(Connection c,String sql)throws SQLException{
        try(var q=c.createStatement();var r=q.executeQuery(sql)){assertThat(r.next()).isTrue();var value=r.getString(1);assertThat(r.next()).isFalse();return value;}
    }
}
