package com.cayleywcs.install;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** V1 production baseline. Called only against the installer's unpublished template0 database. */
final class FirstInstallBaseline {
    private static final Map<String, Long> PRODUCT = Map.of(
            "flyway_schema_history", 1L, "wcs_dict_type", 13L, "wcs_dict_item", 63L,
            "wcs_resource_lifecycle_lock", 1L, "wcs_userrole", 1L);

    static void provision(Connection db, String installation, String login, String hash) throws Exception {
        requireNonempty(counts(db), PRODUCT);
        DatabaseV1.requireCurrentLineage(db, false);
        requireDictionary(db);
        if (!truth(db, "select count(*)=1 from wcs_resource_lifecycle_lock where id=1")
                || !truth(db, "select count(*)=1 from wcs_userrole where role_name='admin' and tenant_id=1 and is_valid")) {
            throw new IllegalStateException("WCS V1 technical rows or administrator role are missing");
        }
        try (var q = db.prepareStatement("insert into wcs_installation(id,instance_id) values (1,?)")) {
            q.setString(1, installation);
            q.executeUpdate();
        }
        try (var q = db.prepareStatement("""
                insert into wcs_user(user_num,user_name,user_role,auth_string,is_valid,creator,tenant_id)
                values (?,?,'admin',?,true,'production-install',1)
                """)) {
            q.setString(1, login);
            q.setString(2, login);
            q.setString(3, hash);
            q.executeUpdate();
        }
        var complete = new TreeMap<>(PRODUCT);
        complete.put("wcs_user", 1L);
        complete.put("wcs_installation", 1L);
        requireNonempty(counts(db), complete);
    }

    static boolean runtimeRestricted(Connection db) throws SQLException {
        return truth(db, """
                select not has_database_privilege(current_database(),'CREATE')
                   and not has_schema_privilege('public','CREATE')
                   and not has_table_privilege('flyway_schema_history','UPDATE')
                   and not has_table_privilege('wcs_installation','UPDATE')
                   and has_table_privilege('wcs_user','SELECT')
                   and has_table_privilege('wcs_application','INSERT')
                """);
    }

    private static Map<String, Long> counts(Connection db) throws SQLException {
        Map<String, Long> rows = new TreeMap<>();
        for (String table : column(db, "select tablename from pg_tables where schemaname='public'")) {
            try (var s = db.createStatement(); var r = s.executeQuery("select count(*) from public." + FirstInstallMain.quote(table))) {
                r.next();
                rows.put(table,r.getLong(1));
            }
        }
        return rows;
    }

    private static void requireNonempty(Map<String, Long> rows, Map<String, Long> expected) {
        var nonempty = new TreeMap<>(rows);
        nonempty.values().removeIf(n -> n==0);
        if (!nonempty.equals(expected)) throw new IllegalStateException("WCS first-install table baseline mismatch: " + nonempty);
    }

    private static void requireDictionary(Connection db) throws Exception {
        List<String> actual = column(db, """
                select concat_ws(chr(9),'type',type_code,type_name,sort,remark,'end') from wcs_dict_type where is_valid and tenant_id=1
                union all
                select concat_ws(chr(9),'item',type_code,item_code,item_name,item_value,sort,remark,'end') from wcs_dict_item where is_valid and tenant_id=1
                """);
        try (var file = FirstInstallBaseline.class.getResourceAsStream("/first-install/wcs-v1-dictionary.tsv")) {
            if (file == null) throw new IllegalStateException("Missing WCS dictionary manifest");
            var expected = new BufferedReader(new InputStreamReader(file, StandardCharsets.UTF_8)).lines().sorted().toList();
            if (!actual.stream().sorted().toList().equals(expected)) throw new IllegalStateException("WCS dictionary content mismatch");
        }
    }

    private static List<String> column(Connection db, String sql) throws SQLException {
        List<String> values = new ArrayList<>();
        try (var s = db.createStatement(); var r = s.executeQuery(sql)) {
            while (r.next()) values.add(r.getString(1));
        }
        return values;
    }

    private static boolean truth(Connection db, String sql) throws SQLException {
        try (var s = db.createStatement(); var r = s.executeQuery(sql)) {
            return r.next() && r.getBoolean(1);
        }
    }
}
