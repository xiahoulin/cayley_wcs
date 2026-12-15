package db.h2;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

/** Reuse the real V4 definitions in the separate H2 test lineage. Never packaged in the server. */
public class V4__wcs_h2_test_policy extends BaseJavaMigration {
    @Override
    public void migrate(Context context) {
        ScriptUtils.executeSqlScript(context.getConnection(),
                new ClassPathResource("db/migration/V4__wcs_login_policy.sql"));
    }
}
