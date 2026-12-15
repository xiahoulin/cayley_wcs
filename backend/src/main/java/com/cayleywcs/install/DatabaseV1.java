package com.cayleywcs.install;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Types;
import javax.sql.DataSource;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.stereotype.Component;

/** Verify the database used by the application, including deployments with Flyway disabled. */
@Component
@DependsOnDatabaseInitialization
final class DatabaseV1 {
    DatabaseV1(DataSource dataSource) throws SQLException {
        try (var connection = dataSource.getConnection()) {
            if ("PostgreSQL".equals(connection.getMetaData().getDatabaseProductName())) {
                requireCurrentLineage(connection, false);
                requireLoginSchema(connection);
            }
        }
    }

    /** The installer still stages V1 first. Only check this after migration and on runtime startup. */
    static void requireLoginSchema(Connection connection) throws SQLException {
        try (var query = connection.createStatement(); var policy = query.executeQuery("""
                select singleton_id, policy_version, auth_mode, binding_hash, local_epoch, sso_epoch, changed_at
                from public.wcs_login_policy
                where exists (select 1 from public.flyway_schema_history
                    where version='3' and script='V3__wcs_sso_members.sql' and success)
                  and exists (select 1 from public.flyway_schema_history
                    where version='4' and script='V4__wcs_login_policy.sql' and success)
                """)) {
            var columns = policy.getMetaData();
            if (columns.getColumnType(1) != Types.SMALLINT || columns.getColumnType(2) != Types.BIGINT
                    || columns.getColumnType(3) != Types.VARCHAR || columns.getPrecision(3) != 8
                    || columns.getColumnType(4) != Types.VARCHAR || columns.getPrecision(4) != 64
                    || columns.getColumnType(5) != Types.BIGINT || columns.getColumnType(6) != Types.BIGINT
                    || !(columns.getColumnType(7) == Types.TIMESTAMP_WITH_TIMEZONE
                        || "timestamptz".equals(columns.getColumnTypeName(7)))
                    || !policy.next() || policy.getShort(1) != 1 || policy.getObject(7) == null || policy.next()) {
                throw new IllegalStateException("WCS login policy requires V3/V4 migrations and one policy row");
            }
        }
    }

    static void requireCurrentLineage(Connection connection, boolean allowAbsent) throws SQLException {
        try (var query = connection.createStatement()) {
            try (var result = query.executeQuery("select to_regclass('public.flyway_schema_history') is not null")) {
                if (!result.next() || !result.getBoolean(1)) {
                    if (allowAbsent) return;
                    throw new IllegalStateException("WCS PostgreSQL V1 must be installed before starting");
                }
            }
            try (var first = query.executeQuery("""
                    select version, script, success from public.flyway_schema_history
                    where version is not null order by installed_rank limit 1
                    """)) {
                if (!(first.next() && "1".equals(first.getString(1))
                        && "V1__wcs_postgresql_baseline.sql".equals(first.getString(2)) && first.getBoolean(3))) {
                    throw new IllegalStateException("Unsupported legacy WCS Flyway history; database was not modified");
                }
            }
        }
    }
}
