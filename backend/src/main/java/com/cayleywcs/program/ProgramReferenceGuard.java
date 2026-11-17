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
        for(var row:jdbc.queryForList("select snapshot from wcs_program_run where finished_at is null")) {
            var snapshot=ProgramJson.object(row.get("snapshot"));
            var definitions=new ArrayList<Map<String,Object>>();definitions.add(snapshot);
            for(Object def:ProgramJson.object(snapshot.get("programs")).values())definitions.add(ProgramJson.object(def));
            if(definitions.stream().flatMap(def->ProgramJson.flatten(def).stream()).anyMatch(n->"PROTOCOL".equals(n.get("type")) && ProgramJson.number(n.get("appId"))==app))
                throw new WcsException(409,"应用关联的程序仍在运行，请停止程序后修改协议配置");
        }
    }
    public void assertUnreferenced(Set<Long> apps,Set<Long> revisions) {
        for(var row:jdbc.queryForList("select definition from wcs_program"))check(ProgramJson.object(row.get("definition")),apps,revisions);
        for(var row:jdbc.queryForList("select snapshot from wcs_program_run")) {
            var snapshot=ProgramJson.object(row.get("snapshot"));check(snapshot,apps,revisions);
            for(Object def:ProgramJson.object(snapshot.get("programs")).values())check(ProgramJson.object(def),apps,revisions);
        }
    }
    private void check(Map<String,Object> definition,Set<Long> apps,Set<Long> revisions) {
        for(var node:ProgramJson.flatten(definition))if("PROTOCOL".equals(node.get("type")) &&
            (apps.contains(ProgramJson.number(node.get("appId"))) || revisions.contains(ProgramJson.number(node.get("revisionId")))))
            throw new WcsException(409,"应用或协议仍被程序定义/运行快照引用，不能删除");
    }
}
