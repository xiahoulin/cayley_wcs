package com.cayleywcs.install;

import com.cayleywcs.auth.PasswordService;
import org.flywaydb.core.Flyway;
import org.postgresql.util.PasswordUtil;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.UUID;

/** A standalone launcher. Spring runners, listeners and device adapters do not start here. */
public final class FirstInstallMain {
    private static final String STAGING_PREFIX = "cayley_wcs_new_";

    public static void main(String[] args) throws Exception {
        if (args.length == 3 && "--migrate".equals(args[0])) {
            String database = identifier(args[1]);
            String installer = identifier(args[2]);
            String password = required("CAYLEYWCS_INSTALL_DB_PASSWORD");
            try (var db = connect(database, installer, password)) {
                DatabaseV1.requireCurrentLineage(db, false);
            }
            flyway(database, installer, password).migrate();
            try (var db = connect(database, installer, password)) {
                DatabaseV1.requireLoginSchema(db);
            }
            return;
        }
        if (args.length != 5) throw new IllegalArgumentException("Expected database, installer role, runtime role, administrator login and installation UUID");
        String database = identifier(args[0]), installer = identifier(args[1]), runtime = identifier(args[2]);
        String login = args[3];
        if (database.equals("postgres") || database.startsWith("template") || database.startsWith(STAGING_PREFIX)
                || installer.equals(runtime) || !login.matches("[\\p{L}\\p{N}_.@-]{1,64}")) {
            throw new IllegalArgumentException("Invalid production database, distinct roles or administrator login");
        }
        String installerPassword = required("CAYLEYWCS_INSTALL_DB_PASSWORD");
        String owner = UUID.fromString(args[4]).toString();
        String marker = "cayleywcs-production-first-install/v1 " + owner + " " + database + " " + runtime;
        try (Connection maintenance = connect("postgres", installer, installerPassword)) {
            // All installers for this target serialize, including before its database exists.
            try (PreparedStatement lock = maintenance.prepareStatement("select pg_advisory_lock(hashtext('cayleywcs:first-install'), hashtext(?))")) {
                lock.setString(1, database);
                lock.execute();
            }
            try (PreparedStatement existing = maintenance.prepareStatement("""
                    select pg_get_userbyid(datdba),shobj_description(oid,'pg_database')
                    from pg_database where datname=?
                    """)) {
                existing.setString(1, database);
                try (ResultSet rows = existing.executeQuery()) {
                    if (rows.next()) {
                        try (var db = connect(database, installer, installerPassword)) {
                            DatabaseV1.requireCurrentLineage(db, true);
                        }
                        if (!installer.equals(rows.getString(1)) || !marker.equals(rows.getString(2))) {
                            throw new IllegalStateException("Target database already exists; first-install will not modify it");
                        }
                        System.out.println("WCS_ALREADY_INITIALIZED");
                        return;
                    }
                }
            }
            String input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8)).readLine();
            if (input == null) throw new IllegalArgumentException("Missing administrator password on stdin");
            String adminHash = PasswordService.encodeNew(input);
            String runtimePassword = required("CAYLEYWCS_DB_PASSWORD");
            if (runtimePassword.equals(installerPassword) || runtimePassword.equals(input) || installerPassword.equals(input)) {
                throw new IllegalArgumentException("Use independent installer, runtime and administrator passwords");
            }
            String stage = STAGING_PREFIX + UUID.randomUUID().toString().replace("-", "");
            // Never adopt any existing database as scratch space; CREATE without IF NOT EXISTS is the ownership proof.
            execute(maintenance, "create database " + quote(stage) + " template template0 allow_connections false");
            try {
                execute(maintenance, "comment on database " + quote(stage) + " is 'staging " + marker + "'");
                execute(maintenance, "revoke all on database " + quote(stage) + " from public");
                execute(maintenance, "alter database " + quote(stage) + " allow_connections true");
                Flyway flyway = flywayConfig(stage, installer, installerPassword).target("1").load();
                flyway.migrate();
                flyway.validate();
                try (Connection fresh = connect(stage, installer, installerPassword)) {
                    fresh.setAutoCommit(false);
                    FirstInstallBaseline.provision(fresh, owner, login, adminHash);
                    provisionRuntime(fresh, stage, runtime, runtimePassword);
                    fresh.commit();
                }
                // Check authentication against this fresh private staging DB before publishing it.
                try (Connection check = connect(stage, runtime, runtimePassword)) {
                    if (!FirstInstallBaseline.runtimeRestricted(check)) {
                        throw new IllegalStateException("Runtime database privileges do not match production policy");
                    }
                }
                maintenance.setAutoCommit(false);
                try {
                    execute(maintenance, "alter database " + quote(stage) + " rename to " + quote(database));
                    execute(maintenance, "comment on database " + quote(database) + " is '" + marker + "'");
                    maintenance.commit();
                } catch (SQLException failure) {
                    maintenance.rollback();
                    throw failure;
                } finally {
                    maintenance.setAutoCommit(true);
                }
            } catch (Exception failure) {
                // Never reference the target database here. Only this invocation created the random stage.
                try { execute(maintenance, "drop database " + quote(stage)); }
                catch (SQLException cleanup) { failure.addSuppressed(cleanup); }
                throw failure;
            }
            System.out.println("WCS_FIRST_INSTALL_OK");
        }
    }

    private static Flyway flyway(String database, String installer, String password) {
        return flywayConfig(database, installer, password).load();
    }

    private static org.flywaydb.core.api.configuration.FluentConfiguration flywayConfig(
            String database, String installer, String password) {
        return Flyway.configure().dataSource(url(database), installer, password)
                .locations("classpath:db/migration").ignoreMigrationPatterns(new String[0]);
    }

    private static void provisionRuntime(Connection db, String stage, String runtime, String password) throws SQLException {
        String role = quote(runtime);
        try (PreparedStatement q = db.prepareStatement("""
                select rolcanlogin and not (rolsuper or rolcreatedb or rolcreaterole or rolreplication or rolbypassrls)
                       and not exists (select 1 from pg_auth_members where member=r.oid)
                from pg_roles r where rolname=?
                """)) {
            q.setString(1, runtime);
            try (ResultSet rows = q.executeQuery()) {
                if (rows.next()) {
                    if (!rows.getBoolean(1)) throw new IllegalStateException("Existing runtime role has incompatible privileges");
                } else {
                    if (password.codePointCount(0, password.length()) < 12 || password.isBlank()) {
                        throw new IllegalArgumentException("New runtime role requires at least 12 characters");
                    }
                    String verifier = PasswordUtil.encodeScramSha256(password.toCharArray());
                    execute(db, "create role " + role + " login password '" + verifier + "'");
                }
            }
        }
        execute(db, "grant connect on database " + quote(stage) + " to " + role);
        execute(db, "revoke create on schema public from public");
        execute(db, "grant usage on schema public to " + role);
        execute(db, "grant select,insert,update,delete on all tables in schema public to " + role);
        execute(db, "grant usage,select on all sequences in schema public to " + role);
        execute(db, "alter default privileges in schema public grant select,insert,update,delete on tables to " + role);
        execute(db, "alter default privileges in schema public grant usage,select on sequences to " + role);
        execute(db, "revoke insert,update,delete on flyway_schema_history,wcs_installation from " + role);
    }

    private static String required(String key) {
        String value = System.getenv(key);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Missing " + key);
        return value;
    }

    private static String identifier(String name) {
        if (!name.matches("[a-z][a-z0-9_]{0,62}") || name.startsWith("pg_")) {
            throw new IllegalArgumentException("Expected a lowercase PostgreSQL identifier");
        }
        return name;
    }

    static String quote(String name) {
        return "\"" + name.replace("\"", "\"\"") + "\"";
    }

    private static String url(String database) {
        String rawPort = System.getenv("CAYLEYWCS_DB_PORT");
        String port = (rawPort != null && rawPort.trim().matches("\\d{1,5}")) ? rawPort.trim() : "5432";
        return "jdbc:postgresql://127.0.0.1:" + port + "/" + database + "?stringtype=unspecified";
    }

    private static Connection connect(String db, String user, String password) throws SQLException {
        return DriverManager.getConnection(url(db), user, password);
    }

    static void execute(Connection db, String sql) throws SQLException {
        try (var statement = db.createStatement()) { statement.execute(sql); }
    }
}
