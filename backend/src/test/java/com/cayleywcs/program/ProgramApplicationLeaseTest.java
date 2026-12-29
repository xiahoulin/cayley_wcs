package com.cayleywcs.program;

import com.cayleywcs.adapter.seer.SeerFunctionCatalog;
import com.cayleywcs.common.support.ResourceLifecycleGuard;
import com.cayleywcs.common.exception.GlobalExceptionHandler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import static org.assertj.core.api.Assertions.*;

class ProgramApplicationLeaseTest {
    private final SingleConnectionDataSource source = new SingleConnectionDataSource(
            "jdbc:h2:mem:;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE", "sa", "", true);
    private final JdbcTemplate db = new JdbcTemplate(source);
    private ProgramApplicationLease leases;

    @BeforeEach void importGatewayAlongsideRm() {
        new ResourceDatabasePopulator(new ClassPathResource("db/h2/V1__wcs_h2_test_baseline.sql")).execute(source);
        leases = new ProgramApplicationLease(db, new ResourceLifecycleGuard(db, new DataSourceTransactionManager(source)));
        db.update("""
                insert into wcs_application(id,app_code,app_name,app_key,device_type,adapter_type,conn_params,
                                            enabled,desired_state,creator,remark)
                values (2,'RM','AGV RM','rm','agv','robot_manager','{"robotId":1}',true,'open','admin',''),
                       (3,'SEER_AGV_01','仙工 AGV 01 · 网关关联','seer','agv','seer_agv','{}',true,'closed',
                        'dr164-config-import','共享采集网关关联档案，未配置 AGV 地址与控制协议'),
                       (4,'DR164_GATEWAY_1','共享采集网关','dr164','sensor_gateway','dr164_sensor',
                        '{"gatewayId":10,"sensorKind":"sensor_gateway"}',true,'open','dr164-config-import','')
                """);
        db.update("""
                insert into wcs_sensor_gateway(id,tenant_id,agv_app_id,application_id,endpoint_ref,enabled,
                                               infrared_offset,infrared_min,infrared_max,creator)
                values (10,1,3,4,'sensors',true,0,0,100,'dr164-config-import')
                """);
        db.update("""
                insert into wcs_protocol(app_id,protocol_code,protocol_name,protocol_type,lifecycle_state)
                values (2,'RM_NAVIGATE','导航并等待到位','tcp','published'),
                       (4,'DR164_READ','网关采集','tcp','published')
                """);
    }

    @AfterEach void close() { source.destroy(); }

    private void assertBlocked(long app, String code) {
        assertThatThrownBy(() -> leases.assertWritableRoute(app)).isInstanceOfSatisfying(
                ProgramApplicationLease.RouteConflict.class, e -> {
                    assertThat(e.getCode()).isEqualTo(409);
                    assertThat(e.code).isEqualTo(code);
                });
    }

    @Test void linkedReferenceIsNotASecondWriterAndCannotItselfReceiveWrites() {
        leases.assertWritableRoute(2);
        db.update("update wcs_application set enabled=false where id=2");
        assertBlocked(3, "AGV_REFERENCE_ONLY");
    }

    @Test void manualNavigationReturnsTheConflictingApplicationsAndAnActionableCode() {
        db.update("update wcs_application set conn_params=? where id=3", "{\"endpointRef\":\"line-a\"}");
        var failure=catchThrowableOfType(ProgramApplicationLease.RouteConflict.class,()->leases.assertWritableRoute(2));
        var response=new GlobalExceptionHandler().handleWcs(failure);
        assertThat(response.code()).isEqualTo(409);
        assertThat(response.diagnostic()).containsEntry("code","AGV_WRITE_IDENTITY_REQUIRED");
        assertThat(response.diagnostic().get("reason")).contains("#2","RM","#3","SEER_AGV_01");
        assertThat(response.diagnostic().get("suggestion")).contains("物理设备编码","只启用一个");
    }

    @Test void defaultSeerBindingsAfterRestartDoNotPromoteReferenceToWriter() {
        for (int api : SeerFunctionCatalog.APIS) {
            db.update("""
                    insert into wcs_protocol(id,app_id,protocol_code,protocol_name,protocol_type,function_api,lifecycle_state)
                    values (?,3,?,?,'tcp',?,'published')
                    """, api, "SEER_3_" + api, SeerFunctionCatalog.name(api), api);
            db.update("insert into wcs_seer_function_binding(app_id,api,protocol_id,tenant_id) values (3,?,?,1)", api, api);
        }
        leases.assertWritableRoute(2);
        db.update("update wcs_application set protocol_id=3051 where id=3");
        assertBlocked(2, "AGV_WRITE_IDENTITY_REQUIRED");
        db.update("update wcs_application set protocol_id=null where id=3");
        db.update("delete from wcs_seer_function_binding where api=3051");
        assertBlocked(2, "AGV_WRITE_IDENTITY_REQUIRED");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "delete from wcs_sensor_gateway",
            "update wcs_sensor_gateway set is_valid=false",
            "update wcs_sensor_gateway set tenant_id=2",
            "update wcs_application set is_valid=false where id=4",
            "update wcs_application set desired_state='open' where id=3",
            "update wcs_application set conn_params='{\"ip\":\"robot.invalid\"}' where id=3",
            "update wcs_application set adapter_type='robot_manager' where id=3"
    })
    void incompleteLinkOrPossibleWriterMustStillBlockUnidentifiedRm(String change) {
        db.update(change);
        assertBlocked(2, "AGV_WRITE_IDENTITY_REQUIRED");
    }

    @Test void failedTaskWithPhysicalEffectsCannotBeIgnored() {
        db.update("insert into wcs_task(task_no,app_id,status,physical_started) values ('uncertain',3,'failed',true)");
        assertBlocked(2, "AGV_REFERENCE_UNRESOLVED");
    }

    @Test void activeTaskOrReservedDeviceTaskNumberBlocksUntilBothAreCleared() {
        db.update("insert into wcs_task(id,task_no,app_id,status) values (12,'active',3,'running')");
        assertBlocked(2, "AGV_REFERENCE_UNRESOLVED");
        db.update("insert into wcs_device_task_number_lease(app_id,native_number,task_id) values (3,1,12)");
        db.update("update wcs_task set status='completed' where id=12");
        assertBlocked(2, "AGV_REFERENCE_UNRESOLVED");
        db.update("delete from wcs_device_task_number_lease where task_id=12");
        leases.assertWritableRoute(2);
    }

    @Test void navigationProtocolCountsEvenIfItIsNotThePrimaryProtocol() {
        db.update("""
                insert into wcs_protocol(app_id,protocol_code,protocol_name,protocol_type,function_api,lifecycle_state)
                values (3,'SEER_NAVIGATE','站点导航','tcp',3051,'published')
                """);
        assertBlocked(2, "AGV_WRITE_IDENTITY_REQUIRED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"sending","accepted","unknown"})
    void unresolvedNavigationOutlivesItsProtocol(String status) {
        db.update("""
                insert into wcs_protocol(id,app_id,protocol_code,protocol_name,protocol_type,function_api,is_valid)
                values (11,3,'OLD_NAVIGATE','旧站点导航','tcp',3051,false)
                """);
        db.update("""
                insert into wcs_agv_navigation_command(app_id,configuration_epoch,request_id,station_name,status,
                                                       sent,message,created_at,creator,tenant_id,protocol_id)
                values (3,1,'previous','LM7',?,true,'',1,'test',1,11)
                """, status);
        assertBlocked(2, "AGV_REFERENCE_UNRESOLVED");
        db.update("update wcs_agv_navigation_command set acknowledged_at=2");
        leases.assertWritableRoute(2);
    }

    @Test void referenceWithUnresolvedProgramLeaseIsNotExempt() {
        db.update("""
                insert into wcs_program_run(id,tenant_id,request_id,state,snapshot,started_at,finished_at)
                values ('old',1,'previous','failed','{}',1,2)
                """);
        db.update("insert into wcs_program_app_lease(app_id,run_id,node_id,uncertain) values (3,'old','step',true)");
        assertBlocked(2, "AGV_REFERENCE_UNRESOLVED");
    }

    @Test void genuineRoutesRequireDifferentPhysicalKeysEvenWithGatewayLink() {
        db.update("update wcs_application set conn_params=? where id=2", "{\"physicalDeviceKey\":\"vehicle-a\"}");
        db.update("update wcs_application set conn_params=? where id=3", "{\"ip\":\"robot.invalid\",\"physicalDeviceKey\":\" VEHICLE-A \"}");
        assertBlocked(2, "DEVICE_WRITE_CONFLICT");
        db.update("update wcs_application set conn_params=? where id=3", "{\"ip\":\"robot.invalid\",\"physicalDeviceKey\":\"vehicle-b\"}");
        leases.assertWritableRoute(2);
    }
}
