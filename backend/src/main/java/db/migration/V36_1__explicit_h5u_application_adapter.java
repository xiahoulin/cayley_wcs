package db.migration;

import com.cayleywcs.adapter.ApplicationAdapterCatalog;
import com.cayleywcs.adapter.plc4x.H5uStackerContract;
import com.cayleywcs.protocol.entity.ProtocolPointEntity;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/** Select the explicit adapter for each already published downstream H5U application. */
public class V36_1__explicit_h5u_application_adapter extends BaseJavaMigration {
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();
    private static final TypeReference<List<ProtocolPointEntity>> POINTS = new TypeReference<>() {};
    private record Target(long appId, long revisionId) {}

    @Override public void migrate(Context context) throws Exception {
        Connection db = context.getConnection();
        var targets = new ArrayList<Target>();
        try (var statement = db.prepareStatement("""
                select a.id, r.id, r.points
                from wcs_application a
                join wcs_protocol p on p.id=a.protocol_id and p.app_id=a.id and p.tenant_id=a.tenant_id
                join wcs_protocol_revision r on r.id=a.protocol_revision_id and r.protocol_id=p.id and r.tenant_id=a.tenant_id
                where a.is_valid=true and p.is_valid=true and r.is_valid=true
                  and a.direction='downstream' and a.device_type in ('stacker','palletizer')
                  and coalesce(nullif(a.adapter_type,''),'standard')='standard'
                  and p.protocol_type='opcua' and r.protocol_type='opcua'
                """); var rows = statement.executeQuery()) {
            while (rows.next()) {
                var points = JSON.readValue(rows.getString(3), POINTS).stream()
                        .filter(point -> "stacker".equals(point.getTemplate_code())).toList();
                if (points.stream().noneMatch(H5uStackerContract::isH5u)) continue;
                H5uStackerContract.validate("opcua", points);
                targets.add(new Target(rows.getLong(1), rows.getLong(2)));
            }
        }
        for (var target : targets) {
            assertIdle(db, target.appId());
            try (var update = db.prepareStatement("""
                    update wcs_application set adapter_type=?, configuration_epoch=configuration_epoch+1,
                        last_update_time=current_timestamp
                    where id=? and protocol_revision_id=? and coalesce(nullif(adapter_type,''),'standard')='standard'
                    """)) {
                update.setString(1, ApplicationAdapterCatalog.H5U_STACKER);
                update.setLong(2, target.appId());
                update.setLong(3, target.revisionId());
                if (update.executeUpdate() != 1) throw new SQLException("汇川应用配置已变化，迁移中止");
            }
        }
    }

    private static void assertIdle(Connection db, long appId) throws SQLException {
        try (var statement = db.prepareStatement("""
                select case when exists (select 1 from wcs_task where is_valid=true and (app_id=? or caller_app_id=?)
                    and status not in ('completed','failed','cancelled'))
                    or exists(select 1 from wcs_device_task_number_lease where app_id=?)
                    or exists(select 1 from wcs_program_app_lease where app_id=?)
                then 1 else 0 end
                """)) {
            for (int i = 1; i <= 4; i++) statement.setLong(i, appId);
            try (var rows = statement.executeQuery()) {
                if (rows.next() && rows.getInt(1) != 0) {
                    throw new SQLException("汇川应用 " + appId + " 存在活动任务或设备占用，迁移中止");
                }
            }
        }
    }
}
