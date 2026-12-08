package com.cayleywcs.install;

import java.sql.Connection;
import java.sql.SQLException;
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
