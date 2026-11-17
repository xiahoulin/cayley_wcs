package com.cayleywcs.agv;

import com.cayleywcs.adapter.seer.*;
import com.cayleywcs.program.ProgramJson;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.*;
import java.util.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import static org.assertj.core.api.Assertions.*;

class SeerIndependentMigrationTest {
    final ObjectMapper json=new ObjectMapper().findAndRegisterModules();
    @Test void upgradeKeepsOldSnapshotsAndMapsNestedProgramsToIndependentFunctions()throws Exception {
        try(var connection=DriverManager.getConnection("jdbc:h2:mem:seer_split_"+UUID.randomUUID()+";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","sa","");var s=connection.createStatement()) {
            var source=new SingleConnectionDataSource(connection,true);Flyway.configure().dataSource(source).target("29").load().migrate();
            long app,protocol;try(var r=s.executeQuery("select id,protocol_id from wcs_application where protocol_id is not null limit 1")){r.next();app=r.getLong(1);protocol=r.getLong(2);}
            s.executeUpdate("update wcs_application set adapter_type='seer_agv',device_type='agv',conn_params='{}',desired_state='closed' where id="+app);
            var old=SeerPointCatalog.navigationContract(protocol);
            var customized=old.stream().filter(p->"loc_x".equals(p.getField_name())).findFirst().orElseThrow();
            customized.setDescription("现场自定义位置说明");customized.setConstraints(Map.of("min",-1000,"max",1000));
            customized.setCreate_time(java.time.LocalDateTime.of(2026,1,1,0,0));
            String encoded=json.writeValueAsString(old);long revision;
            s.executeUpdate("insert into wcs_fault_code(protocol_id,code,name,tenant_id) values("+protocol+",77777,'现场自定义故障',1)");
            try(var insert=connection.prepareStatement("insert into wcs_protocol_revision(protocol_id,tenant_id,revision,protocol_type,fingerprint,points) values(?,1,999,'tcp','legacy-fingerprint',?)",Statement.RETURN_GENERATED_KEYS)) {
                insert.setLong(1,protocol);insert.setString(2,encoded);insert.executeUpdate();try(var keys=insert.getGeneratedKeys()){keys.next();revision=keys.getLong(1);}
            }
            s.executeUpdate("update wcs_protocol set published_revision_id="+revision+",lifecycle_state='published' where id="+protocol);
            s.executeUpdate("update wcs_application set protocol_revision_id="+revision+" where id="+app);
            var nav=new LinkedHashMap<String,Object>(Map.of("id","nav","type","PROTOCOL","appId",app,"revisionId",revision,"operation","execute","inputs",Map.of("nav_station",Map.of("expr","task.goal")),"outputs",Map.of("ret_code","task.ack","arrived","task.ok","current_station","task.station")));
            var read=Map.of("id","read","type","PROTOCOL","appId",app,"revisionId",revision,"operation","read","inputs",Map.of(),"outputs",Map.of("loc_x","task.x","speed_vx","task.v","nav_send_success","task.sent"));
            String definition=json.writeValueAsString(Map.of("nodes",List.of(Map.of("id","block","type","BLOCK","children",List.of(nav,read)))));
            try(var insert=connection.prepareStatement("insert into wcs_program(id,tenant_id,name,version,definition,updated_at) values('preserved',1,'preserved',7,?,123)")){insert.setString(1,definition);insert.executeUpdate();}
            String snapshot=json.writeValueAsString(Map.of("nodes",List.of(nav),"programs",Map.of()));
            try(var insert=connection.prepareStatement("insert into wcs_program_run(id,tenant_id,program_id,request_id,state,snapshot,started_at,finished_at) values('history',1,'preserved','old-request','completed',?,1,2)")){insert.setString(1,snapshot);insert.executeUpdate();}
            s.executeUpdate("insert into wcs_program_parameter(tenant_id,scope_id,name,value_type,value_json,version) values(1,'preserved','goal','string','\"AP17\"',4)");
            var upgrade=Flyway.configure().dataSource(source).target("30").load();assertThat(upgrade.migrate().migrationsExecuted).isOne();assertThat(upgrade.migrate().migrationsExecuted).isZero();
            try(var r=s.executeQuery("select definition,version from wcs_program where id='preserved'")) {
                r.next();assertThat(r.getLong(2)).isEqualTo(8);var def=ProgramJson.object(r.getString(1));ProgramJson.validate(def);
                var nodes=ProgramJson.flatten(def);var moved=nodes.stream().filter(n->n.get("id").equals("nav")).findFirst().orElseThrow();
                assertThat(ProgramJson.object(moved.get("outputs"))).containsOnlyKeys("ret_code");
                assertThat(ProgramJson.object(moved.get("completionOutputs"))).containsEntry("arrived","task.ok").containsEntry("current_station","task.station");
                assertThat(ProgramJson.object(moved.get("inputs"))).isEqualTo(nav.get("inputs"));
                var group=nodes.stream().filter(n->n.get("id").equals("read")).findFirst().orElseThrow();assertThat(group.get("type")).isEqualTo("BLOCK");
                assertThat((List<?>)group.get("children")).hasSize(3);assertThat(group.get("outputs")).isEqualTo(read.get("outputs"));
            }
            try(var r=s.executeQuery("select points,fingerprint from wcs_protocol_revision where id="+revision)){r.next();assertThat(r.getString(1)).isEqualTo(encoded);assertThat(r.getString(2)).isEqualTo("legacy-fingerprint");}
            try(var r=s.executeQuery("select snapshot from wcs_program_run where id='history'")){r.next();assertThat(r.getString(1)).isEqualTo(snapshot);}
            try(var r=s.executeQuery("select version from wcs_program_parameter where scope_id='preserved'")){r.next();assertThat(r.getInt(1)).isEqualTo(4);}
            try(var r=s.executeQuery("select b.api,r.points from wcs_seer_function_binding b join wcs_protocol_revision r on r.id=b.revision_id where b.app_id="+app)) {
                int count=0;while(r.next()){
                    var fields=Arrays.asList(json.readValue(r.getString(2),com.cayleywcs.protocol.entity.ProtocolPointEntity[].class));
                    assertThat(SeerFunctionCatalog.api(fields)).isEqualTo(r.getInt(1));SeerFunctionCatalog.validate(fields);
                    for(var field:fields)assertThat(field.getActive_identity()).isEqualTo(com.cayleywcs.protocol.contract.PointContractValidator.identity(field));
                    if(r.getInt(1)==1004){var field=fields.stream().filter(p->"loc_x".equals(p.getField_name())).findFirst().orElseThrow();assertThat(field.getDescription()).isEqualTo(customized.getDescription());assertThat(field.getConstraints()).isEqualTo(customized.getConstraints());}
                    count++;
                }assertThat(count).isEqualTo(4);
            }
            try(var r=s.executeQuery("select count(*) from wcs_fault_code f join wcs_seer_function_binding b on f.protocol_id=b.protocol_id where b.app_id="+app+" and b.api=1020 and f.code=77777 and f.name='现场自定义故障'")){r.next();assertThat(r.getInt(1)).isOne();}
            try(var r=s.executeQuery("select before_payload from wcs_seer_split_audit where entity_type='program' and entity_id='preserved'")){r.next();assertThat(ProgramJson.object(r.getString(1)).get("definition")).isEqualTo(definition);}
        }
    }
}
