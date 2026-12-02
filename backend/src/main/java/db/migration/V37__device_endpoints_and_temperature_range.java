package db.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

/**
 * 设备端点从部署配置迁到数据库；同时放宽红外下限——现场 DR164 档案量程为 -20~100 ℃，
 * 原 check 约束要求红外下限 >= 0，无法登记该档案。
 *
 * 端点行只存 host/port/超时；租户归属由所属应用带出，不在这里重复维护。
 */
public class V37__device_endpoints_and_temperature_range extends BaseJavaMigration {
    @Override public void migrate(Context context) throws Exception {
        var db = context.getConnection();
        try (var statement = db.createStatement()) {
            statement.execute("create table if not exists \"wcs_device_endpoint\" ("
                    + "\"id\" bigserial primary key,"
                    + "\"tenant_id\" bigint not null,"
                    + "\"ref\" varchar(48) not null,"
                    + "\"host\" varchar(128) not null,"
                    + "\"port\" integer not null,"
                    + "\"timeout_ms\" integer not null default 1000,"
                    + "\"creator\" varchar(128),"
                    + "\"create_time\" timestamp not null default current_timestamp,"
                    + "\"last_update_time\" timestamp not null default current_timestamp,"
                    + "\"is_valid\" boolean not null default true,"
                    + "constraint \"ck_device_endpoint_port\" check (\"port\" between 1 and 65535),"
                    + "constraint \"ck_device_endpoint_timeout\" check (\"timeout_ms\" between 100 and 10000),"
                    + "unique (\"tenant_id\",\"ref\"))");
            statement.execute("alter table \"wcs_sensor_gateway\" drop constraint if exists \"wcs_sensor_gateway_check\"");
            statement.execute("alter table \"wcs_sensor_gateway\" add constraint \"wcs_sensor_gateway_check\""
                    + " check (\"infrared_min\" >= -50 and \"infrared_max\" > \"infrared_min\""
                    + " and \"infrared_max\" <= 6553.5)");
        }
    }
}
