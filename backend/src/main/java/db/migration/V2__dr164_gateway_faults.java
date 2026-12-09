package db.migration;

import com.cayleywcs.faultcode.Dr164FaultCatalog;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/** Backfill only the actual shared DR164 apps, using the same defaults as new gateways. */
public class V2__dr164_gateway_faults extends BaseJavaMigration {
    @Override public void migrate(Context context) throws Exception {
        var db = context.getConnection();
        try (var query = db.prepareStatement("""
                select a.id,a.tenant_id from wcs_application a join wcs_sensor_gateway g
                on g.application_id=a.id and g.tenant_id=a.tenant_id
                where a.is_valid=true and g.is_valid=true and a.device_type='sensor_gateway'
                  and a.adapter_type='dr164_sensor' order by a.id for update of a
                """); var rows = query.executeQuery()) {
            while (rows.next()) Dr164FaultCatalog.seed(db,rows.getLong(1),rows.getLong(2));
        }
    }
}
