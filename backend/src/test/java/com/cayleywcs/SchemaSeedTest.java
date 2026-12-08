package com.cayleywcs;

import static org.assertj.core.api.Assertions.assertThat;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class SchemaSeedTest {
    @Test
    void baselineSuppliesProductDictionariesWithoutSiteData() {
        var data = new DriverManagerDataSource(
                "jdbc:h2:mem:wcs_v1_seed;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        Flyway.configure().dataSource(data).locations("classpath:db/h2").load().migrate();
        var db = new JdbcTemplate(data);
        assertThat(db.queryForObject("select count(*) from wcs_dict_type", Integer.class)).isEqualTo(13);
        assertThat(db.queryForObject("select count(*) from wcs_dict_item", Integer.class)).isEqualTo(63);
        assertThat(db.queryForObject("select role_name from wcs_userrole where tenant_id=1", String.class))
                .isEqualTo("admin");
        for (String table : new String[]{"wcs_user", "wcs_installation", "wcs_application", "wcs_app_binding",
                "wcs_protocol", "wcs_protocol_point", "wcs_fault_code", "wcs_collection_binding", "wcs_task"}) {
            assertThat(db.queryForObject("select count(*) from " + table, Integer.class)).as(table).isZero();
        }
    }

    @Test
    void syntheticProfileLoadsFixturesOnce() {
        var data = new DriverManagerDataSource(
                "jdbc:h2:mem:wcs_v1_fixture;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        var flyway = Flyway.configure().dataSource(data)
                .locations("classpath:db/h2", "classpath:db/fixtures").load();
        flyway.migrate();
        flyway.migrate();
        var db = new JdbcTemplate(data);
        assertThat(db.queryForObject("select count(*) from wcs_application", Integer.class)).isEqualTo(7);
        assertThat(db.queryForObject("select count(*) from wcs_app_binding", Integer.class)).isEqualTo(6);
    }
}
