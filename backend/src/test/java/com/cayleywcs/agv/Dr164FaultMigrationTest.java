package com.cayleywcs.agv;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** Exercises a real V1 -> V2 upgrade in an empty disposable PostgreSQL database. */
@EnabledIfEnvironmentVariable(named="WCS_TEST_DR164_UPGRADE_URL",matches="jdbc:postgresql://127[.]0[.]0[.]1:[0-9]+/dr164_upgrade_test")
class Dr164FaultMigrationTest {
    @Test void fillsOnlyLinkedGatewaysPreservingEditedAndDeletedCodes() {
        var ds=new DriverManagerDataSource(System.getenv("WCS_TEST_DR164_UPGRADE_URL"),
                System.getenv("WCS_TEST_DB_USER"), System.getenv("WCS_TEST_DB_PASSWORD"));
        var jdbc=new JdbcTemplate(ds);
        var flyway=Flyway.configure().dataSource(ds).locations("classpath:db/migration");
        assertThat(jdbc.queryForObject("select to_regclass('flyway_schema_history') is null",Boolean.class)).isTrue();
        flyway.target("1").load().migrate();
        long vehicle=app(jdbc,"vehicle","agv","seer_agv"), shared=app(jdbc,"gateway","sensor_gateway","dr164_sensor");
        long unrelated=app(jdbc,"other","sensor_gateway","dr164_sensor");
        jdbc.update("insert into wcs_sensor_gateway(agv_app_id,application_id,endpoint_ref,tenant_id,infrared_offset,infrared_min,infrared_max) values(?,?,?,1,1,-20,100)",vehicle,shared,"upgrade-test");
        jdbc.update("insert into wcs_fault_code(tenant_id,app_id,code,name,is_valid) values(1,?,2,'现场定义',true),(1,?,3,'已移除',false)",shared,shared);
        var upgrade=Flyway.configure().dataSource(ds).locations("classpath:db/migration").load();
        assertThat(upgrade.migrate().migrationsExecuted).isOne();
        assertThat(upgrade.migrate().migrationsExecuted).isZero();
        assertThat(jdbc.queryForList("select code from wcs_fault_code where app_id=? and is_valid order by code",Integer.class,shared))
                .isEqualTo(List.of(1,2,4,6,10,11,16401,16402,16403,16411,16412,16413));
        assertThat(jdbc.queryForObject("select name from wcs_fault_code where app_id=? and code=2",String.class,shared)).isEqualTo("现场定义");
        assertThat(jdbc.queryForObject("select count(*) from wcs_fault_code where app_id in (?,?)",Long.class,vehicle,unrelated)).isZero();
    }
    private static long app(JdbcTemplate jdbc,String code,String type,String adapter) {
        return jdbc.queryForObject("""
                insert into wcs_application(app_code,app_name,app_key,app_secret,tenant_id,device_type,direction,adapter_type)
                values(?,?,?,'test-only',1,?,'downstream',?) returning id
                """,Long.class,code,code,"key_"+code,type,adapter);
    }
}
