package com.cayleywcs.program;

import static org.assertj.core.api.Assertions.*;
import java.sql.*;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;

class ProgramMigrationTest {
    @Test void upgradeRetiresOnlyNeverStartedQueueRowsAndPreservesInFlightEvidence()throws Exception {
        String url="jdbc:h2:mem:program_upgrade_"+UUID.randomUUID()+";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
        Flyway.configure().dataSource(url,"sa","").target("27").load().migrate();
        try(Connection c=DriverManager.getConnection(url,"sa","");Statement s=c.createStatement()) {
            long app;try(var rs=s.executeQuery("select id from wcs_application limit 1")){rs.next();app=rs.getLong(1);}
            s.executeUpdate("insert into wcs_task(task_no,app_id,status,physical_started) values('retired',"+app+",'pending',false),('flying',"+app+",'executing',true),('history',"+app+",'completed',true),('uncertain',"+app+",'pending',true)");
            var upgrade=Flyway.configure().dataSource(url,"sa","").target("28").load();assertThat(upgrade.migrate().migrationsExecuted).isEqualTo(1);assertThat(upgrade.migrate().migrationsExecuted).isZero();
            try(var rs=s.executeQuery("select task_no,status from wcs_task where task_no in ('retired','flying','history','uncertain')")){
                var states=new java.util.HashMap<String,String>();while(rs.next())states.put(rs.getString(1),rs.getString(2));
                assertThat(states).containsEntry("retired","cancelled").containsEntry("flying","executing").containsEntry("history","completed").containsEntry("uncertain","pending");
            }
            try(var rs=s.executeQuery("select count(*) from wcs_program_run")){rs.next();assertThat(rs.getLong(1)).isZero();}
        }
    }
}
