package db.migration;

import com.cayleywcs.faultcode.SeerFaultCatalog;
import org.flywaydb.core.api.migration.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

/** Add user-supplied manual definitions without overwriting or re-enabling manually maintained codes. */
public class V33__seer_manual_fault_codes extends BaseJavaMigration {
    @Override public void migrate(Context context) {
        var jdbc=new JdbcTemplate(new SingleConnectionDataSource(context.getConnection(),true));
        for(var app:jdbc.queryForList("select id,tenant_id from wcs_application where adapter_type='seer_agv' and is_valid=true"))
            SeerFaultCatalog.seed(jdbc,((Number)app.get("id")).longValue(),((Number)app.get("tenant_id")).longValue());
    }
}
