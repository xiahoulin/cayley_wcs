package com.cayleywcs.agv;

import com.cayleywcs.telemetry.SharedGatewayProvisioner;
import java.sql.*;
import java.util.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import static org.assertj.core.api.Assertions.*;

@EnabledIfEnvironmentVariable(named="WCS_TEST_DB_URL",matches=".+")
class SharedGatewayMigrationTest {
    @Test void upgradeRetainsOldDefinitionsCredentialsHistoryProgramsAndParametersAndIsIdempotent()throws Exception {
        String base=System.getenv("WCS_TEST_DB_URL"),user=System.getenv("WCS_TEST_DB_USER"),password=System.getenv("WCS_TEST_DB_PASSWORD");
        String schema="shared_migration_"+UUID.randomUUID().toString().replace("-","");
        var config=Flyway.configure().dataSource(base,user,password).schemas(schema).defaultSchema(schema).target("34");
        config.getPluginRegister().getPlugin(org.flywaydb.database.postgresql.PostgreSQLConfigurationExtension.class).setTransactionalLock(false);
        var old=config.load();old.migrate();
        String url=base+(base.contains("?")?"&":"?")+"currentSchema="+schema;
        try(var db=DriverManager.getConnection(url,user,password);var sql=db.createStatement()) {
            sql.execute("insert into wcs_application(id,app_code,app_name,app_key,app_secret,device_type) values(900100,'AGV_KEPT','真实设备','kept-key','kept-secret','agv')");
            sql.execute("insert into wcs_sensor_gateway(id,agv_app_id,endpoint_ref,infrared_offset,infrared_min,infrared_max,tenant_id,power_on_at,power_evidence) values(900100,900100,'kept-ref',1,0,1000,1,123,'kept-evidence')");
            for(int i=0;i<3;i++) {
                int id=900101+i;String kind=List.of("vibration_sensor","noise_sensor","infrared_sensor").get(i);
                sql.execute("insert into wcs_application(id,app_code,app_name,app_key,app_secret,device_type,adapter_type,conn_params,desired_state,configuration_state) values("+id+",'KEPT_"+i+"','旧传感器','kept-"+i+"','secret', '"+kind+"','dr164_sensor','{\"gatewayId\":900100,\"sensorKind\":\""+kind+"\"}','open','active')");
                sql.execute("insert into wcs_protocol(id,app_id,protocol_code,protocol_name,protocol_type,lifecycle_state,legacy_template) values("+id+","+id+",'OLD_"+i+"','旧点位','tcp','published',false)");
                sql.execute("insert into wcs_protocol_revision(id,protocol_id,revision,protocol_type,fingerprint,points) values("+id+","+id+",1,'tcp','kept-fingerprint','  []  ')");
                sql.execute("update wcs_protocol set published_revision_id="+id+" where id="+id);
                sql.execute("update wcs_application set protocol_id="+id+",protocol_revision_id="+id+" where id="+id);
                sql.execute("insert into wcs_sensor_application values("+id+",900100,'"+kind+"',1)");
            }
            sql.execute("insert into wcs_telemetry_cycle(gateway_id,cycle_id,config_version,started_at,finished_at,duration_ms,connection_state,measurements,diagnostics,tenant_id) values(900100,'kept-cycle',1,100,200,100,'ONLINE','{\"vibration_frequency_z\":{\"value\":70}}','{}',1)");
            sql.execute("insert into wcs_program(id,tenant_id,name,definition,updated_at) values('kept',1,'既有任务','{\"nodes\":[{\"id\":\"read\",\"type\":\"PROTOCOL\",\"appId\":900101,\"revisionId\":900101,\"operation\":\"read\",\"inputs\":{},\"outputs\":{\"vibration_speed_x\":\"task.speed\"}}]}',100)");
            sql.execute("insert into wcs_program_parameter(tenant_id,scope_id,name,value_type,value_json) values(1,'kept','speed','number','12')");
            var tables=List.of("wcs_protocol","wcs_protocol_revision","wcs_program","wcs_program_parameter","wcs_telemetry_cycle");
            var before=new LinkedHashMap<String,String>();for(String table:tables)before.put(table,contents(sql,table));
            String appBefore=contents(sql,"wcs_application"," where id>=900100"," - 'desired_state'");
            config.target("latest");var next=config.load();assertThat(next.migrate().migrationsExecuted).isEqualTo(1);next.validate();assertThat(next.migrate().migrationsExecuted).isZero();
            for(String table:List.of("wcs_program","wcs_program_parameter","wcs_telemetry_cycle"))assertThat(contents(sql,table)).isEqualTo(before.get(table));
            for(String table:List.of("wcs_protocol","wcs_protocol_revision"))assertThat(contents(sql,table," where id>=900101","")).isEqualTo(contentsFrom(before.get(table),sql,table));
            assertThat(contents(sql,"wcs_application"," where id>=900100"," - 'desired_state' - 'merged_into_app_id'")).isEqualTo(appBefore);
            long app;try(var r=sql.executeQuery("select application_id from wcs_sensor_gateway where id=900100")){r.next();app=r.getLong(1);assertThat(app).isPositive();}
            try(var r=sql.executeQuery("select count(*) from wcs_application where merged_into_app_id="+app)){r.next();assertThat(r.getInt(1)).isEqualTo(3);}
            try(var r=sql.executeQuery("select count(*) from wcs_collection_binding_point p join wcs_collection_binding b on b.id=p.binding_id where b.app_id="+app+" and b.acquisition_mode='POLL'")){r.next();assertThat(r.getInt(1)).isEqualTo(3);}
            assertThat(SharedGatewayProvisioner.provision(db,900100,1)).isEqualTo(app);
            assertThatThrownBy(()->SharedGatewayProvisioner.provision(db,900100,2)).isInstanceOf(IllegalArgumentException.class);
        } finally {try(var db=DriverManager.getConnection(base,user,password);var sql=db.createStatement()){sql.execute("drop schema "+schema+" cascade");}}
    }
    // Compare only original IDs; canonical rows have independently generated IDs below this fixture's range.
    private String contentsFrom(String before,Statement sql,String table)throws Exception {
        var json=new com.fasterxml.jackson.databind.ObjectMapper();var rows=json.readTree(before);var selected=json.createArrayNode();for(var r:rows)if(r.path("id").asLong()>=900101)selected.add(r);return selected.toString();
    }
    private String contents(Statement sql,String table)throws Exception{return contents(sql,table,"","");}
    private String contents(Statement sql,String table,String where,String subtract)throws Exception {
        try(var r=sql.executeQuery("select coalesce(json_agg(x order by x::text)::text,'[]') from(select (to_jsonb(t)"+subtract+") as x from "+table+" t"+where+") q")){r.next();return new com.fasterxml.jackson.databind.ObjectMapper().readTree(r.getString(1)).toString();}
    }
}
