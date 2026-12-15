package com.cayleywcs.install;

import java.sql.DriverManager;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

import static org.junit.jupiter.api.Assertions.*;

class DatabaseLoginSchemaTest {
    @Test void loginReadinessRequiresCompletedMigrationsAndExactlyOneRow() throws Exception {
        try (var db = DriverManager.getConnection(
                "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE");
             var query = db.createStatement()) {
            ScriptUtils.executeSqlScript(db, new ClassPathResource("db/migration/V4__wcs_login_policy.sql"));
            query.execute("create table flyway_schema_history(version varchar,script varchar,success boolean)");
            query.execute("insert into flyway_schema_history values ('3','V3__wcs_sso_members.sql',true),"
                    + "('4','V4__wcs_login_policy.sql',false)");
            assertThrows(IllegalStateException.class, () -> DatabaseV1.requireLoginSchema(db));
            query.execute("update flyway_schema_history set success = true where version='4'");
            DatabaseV1.requireLoginSchema(db);
            query.execute("delete from wcs_login_policy");
            assertThrows(IllegalStateException.class, () -> DatabaseV1.requireLoginSchema(db));
            query.execute("drop table wcs_login_policy");
            ScriptUtils.executeSqlScript(db, new ClassPathResource("db/migration/V4__wcs_login_policy.sql"));
            query.execute("alter table wcs_login_policy alter column binding_hash varchar(80)");
            assertThrows(IllegalStateException.class, () -> DatabaseV1.requireLoginSchema(db));
        }
    }
}
