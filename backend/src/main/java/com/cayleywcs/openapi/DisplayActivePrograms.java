package com.cayleywcs.openapi;

import com.cayleywcs.program.ProgramJson;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/** Active TASKs visible to a warehouse display. Control and replay stay with the original caller. */
@Repository
public class DisplayActivePrograms {
    public record Run(String runId, String clientTaskNo, String taskCode, String name, Set<Long> scopeAppIds,
                      String status, String phase, Map<String, Object> currentStep, Map<String, Object> fault,
                      long startedAt, long updatedAt) {}

    private final NamedParameterJdbcTemplate jdbc;

    public DisplayActivePrograms(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<Run> find(long tenant, long caller, Set<Long> appIds) {
        if (appIds.isEmpty()) return List.of();
        // Local starts have no admission. Only the caller selected on the running TASK snapshot may see them.
        // Dispatches carrying a device context are shown through the WMS order tied to the dispatch warehouse.
        var candidates = jdbc.queryForList("""
                select r.id, r.snapshot, p.name as program_name, r.state, r.last_step, r.fault, r.protocol_operation, r.started_at, r.updated_at,
                       w.client_task_no, w.owner_app_id, w.task_code
                from wcs_program_run r
                join wcs_program p on p.id=r.program_id and p.tenant_id=r.tenant_id
                left join wcs_open_work w on w.run_id=r.id and w.tenant_id=r.tenant_id
                where r.tenant_id=:tenant and r.finished_at is null
                  and ((w.owner_app_id=:caller and w.mode='PROGRAM' and w.device_app_id is null)
                    or w.run_id is null)
                order by r.started_at desc, r.id
                """, Map.of("tenant", tenant, "caller", caller));
        var visible = new ArrayList<Run>();
        for (var row : candidates) {
            if(com.cayleywcs.program.ProtocolTerminalView.terminal(ProgramJson.object(row.get("protocol_operation"))))continue;
            var snapshot = ProgramJson.object(row.get("snapshot"));
            var root = ProgramJson.taskRoot(snapshot);
            if (row.get("owner_app_id") == null && (root == null
                    || !Long.toString(caller).equals(ProgramJson.text(root, "ownerAppId")))) continue;
            var scope = matchingApps(snapshot, appIds);
            if (scope.isEmpty()) continue;
            String code = Objects.toString(row.get("task_code"), root == null ? "" : ProgramJson.text(root, "taskCode"));
            String name = Objects.toString(snapshot.get("publishedName"), root == null ? "" : ProgramJson.text(root, "taskName"));
            if (name.isBlank()) name = row.get("program_name").toString();
            visible.add(new Run((String) row.get("id"), (String) row.get("client_task_no"), code, name, scope,
                    "IN_PROGRESS", (String) row.get("state"), step(row.get("last_step")), fault(row.get("fault")),
                    (Long) row.get("started_at"), (Long) row.get("updated_at")));
        }
        return visible;
    }

    private static Set<Long> matchingApps(Map<String, Object> snapshot, Set<Long> requested) {
        // The engine freezes all reachable CALL definitions, including nested subprograms, before starting.
        var scope = new TreeSet<Long>();
        var definitions = ProgramJson.object(snapshot.get("programs"));
        collectApps(snapshot, scope, requested);
        for (var definition : definitions.values()) collectApps(ProgramJson.object(definition), scope, requested);
        return scope;
    }

    private static void collectApps(Map<String, Object> definition, Set<Long> scope, Set<Long> requested) {
        for (var node : ProgramJson.flatten(definition)) {
            if ("PROTOCOL".equals(node.get("type"))) {
                long id = ProgramJson.number(node.get("appId"));
                if (requested.contains(id)) scope.add(id);
            }
        }
    }

    private static Map<String, Object> step(Object value) {
        if (value == null) return null;
        return Map.of("label", ProgramJson.text(ProgramJson.object(value), "label"));
    }

    private static Map<String, Object> fault(Object value) {
        if (value == null) return null;
        var source = ProgramJson.object(value);
        return Map.of("code", ProgramJson.text(source, "code"), "message", ProgramJson.text(source, "message"),
                "rawCode", ProgramJson.text(source, "rawCode"), "step", Map.of("label",
                        ProgramJson.text(ProgramJson.object(source.get("step")), "label")));
    }
}
