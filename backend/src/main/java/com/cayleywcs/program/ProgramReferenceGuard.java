package com.cayleywcs.program;

import java.util.*;
import com.cayleywcs.common.exception.WcsException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
public class ProgramReferenceGuard {
    private final JdbcTemplate jdbc;
    public ProgramReferenceGuard(JdbcTemplate jdbc){this.jdbc=jdbc;}
    public void assertNoActiveRun(long app) {
        if(!jdbc.queryForList("select 1 from wcs_open_work w join wcs_program_run r on r.id=w.run_id where r.finished_at is null and w.owner_app_id=? limit 1",app).isEmpty())
            throw new WcsException(409,"应用仍有运行中的对接任务，请结束后修改协议");
        for(var row:jdbc.queryForList("select snapshot from wcs_program_run where finished_at is null")) {
            var snapshot=ProgramJson.object(row.get("snapshot"));
            var definitions=new ArrayList<Map<String,Object>>();definitions.add(snapshot);
            for(Object def:ProgramJson.object(snapshot.get("programs")).values())definitions.add(ProgramJson.object(def));
            if(definitions.stream().filter(d->d.get("nodes") instanceof List<?>).flatMap(def->ProgramJson.flatten(def).stream()).anyMatch(n->"PROTOCOL".equals(n.get("type")) && ProgramJson.number(n.get("appId"))==app))
                throw new WcsException(409,"应用关联的程序仍在运行，请停止程序后修改协议配置");
        }
    }
    public void assertUnreferenced(Set<Long> apps,Set<Long> protocols) {
        for(var row:jdbc.queryForList("select definition from wcs_program"))check(ProgramJson.object(row.get("definition")),apps,protocols);
        for(var row:jdbc.queryForList("""
                select owner_app_id, device_app_id, protocol_id, snapshot
                  from wcs_program_task_publication
                """)) {
            if(apps.contains(row.get("owner_app_id")) || contains(apps,row.get("device_app_id"))
                    || contains(protocols,row.get("protocol_id")))
                throw new WcsException(409,"应用或协议仍被已发布任务引用，不能删除");
            var snapshot=ProgramJson.object(row.get("snapshot"));
            for(Object def:ProgramJson.object(snapshot.get("programs")).values())check(ProgramJson.object(def),apps,protocols);
        }
        for(var row:jdbc.queryForList("select snapshot from wcs_program_run where finished_at is null")) {
            var snapshot=ProgramJson.object(row.get("snapshot"));check(snapshot,apps,protocols);
            for(Object def:ProgramJson.object(snapshot.get("programs")).values())check(ProgramJson.object(def),apps,protocols);
        }
    }
    private void check(Map<String,Object> definition,Set<Long> apps,Set<Long> protocols) {
        if(!(definition.get("nodes") instanceof List<?>))return;
        var root=ProgramJson.taskRoot(definition);
        if(root!=null && (contains(apps,root.get("ownerAppId")) || contains(apps,root.get("protocolAppId"))
                || "stacker".equals(root.get("protocolMode")) && contains(protocols,root.get("protocolId"))))
            throw new WcsException(409,"应用或协议仍被 TASK 根设置引用，不能删除");
        for(var node:ProgramJson.flatten(definition))if("PROTOCOL".equals(node.get("type")) &&
            (contains(apps,node.get("appId")) || contains(protocols,node.get("protocolId"))))
            throw new WcsException(409,"应用或协议仍被程序定义/运行快照引用，不能删除");
    }
    private static boolean contains(Set<Long> ids,Object value) {
        return value!=null && ids.contains(ProgramJson.number(value));
    }
}
