package com.cayleywcs.agv;

import java.sql.*;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class NavigationResponseMigrationTest {
    @Test void oldAcknowledgementAndConfigurationSurviveWithoutInventingRawResponses()throws Exception {
        String url="jdbc:h2:mem:nav_response_"+UUID.randomUUID()+";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
        try(var c=DriverManager.getConnection(url,"sa","");var s=c.createStatement()) {
            // H2's constant-IN check retains its creating session; keep that session through the fixture insert.
            var dataSource=new org.springframework.jdbc.datasource.SingleConnectionDataSource(c,true);
            Flyway.configure().dataSource(dataSource).target("28").load().migrate();
            s.executeUpdate("insert into wcs_protocol_revision(protocol_id,revision,protocol_type,fingerprint,points) select id,999,'tcp','fixture','[]' from wcs_protocol where app_id is not null limit 1");
            s.executeUpdate("insert into wcs_agv_navigation_command(app_id,protocol_revision_id,configuration_epoch,request_id,station_name,status,sent,ret_code,message,created_at,creator,tenant_id) select p.app_id,r.id,0,'legacy-request','AP17','accepted',true,0,'preserve',123,'fixture',1 from wcs_protocol_revision r join wcs_protocol p on p.id=r.protocol_id where r.revision=999");
            long apps,points;try(var r=s.executeQuery("select (select count(*) from wcs_application),(select count(*) from wcs_protocol_point)")){r.next();apps=r.getLong(1);points=r.getLong(2);}
            var upgrade=Flyway.configure().dataSource(dataSource).target("29").load();assertThat(upgrade.migrate().migrationsExecuted).isEqualTo(1);
            assertThat(upgrade.migrate().migrationsExecuted).isZero();
            try(var r=s.executeQuery("select status,ret_code,message,created_at,response_payload from wcs_agv_navigation_command where request_id='legacy-request'")) {
                assertThat(r.next()).isTrue();assertThat(r.getString(1)).isEqualTo("accepted");assertThat(r.getInt(2)).isZero();assertThat(r.getString(3)).isEqualTo("preserve");assertThat(r.getLong(4)).isEqualTo(123);assertThat(r.getString(5)).isNull();
            }
            try(var r=s.executeQuery("select (select count(*) from wcs_application),(select count(*) from wcs_protocol_point)")){r.next();assertThat(r.getLong(1)).isEqualTo(apps);assertThat(r.getLong(2)).isEqualTo(points);}
        }
    }
}
