package com.cayleywcs.task;

import com.cayleywcs.program.ProgramJson;
import com.cayleywcs.task.entity.TaskEntity;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Enrich only caller-authorized task IDs with their own direct execution. */
@Component
public class DirectTaskFeedback {
    private final JdbcTemplate jdbc;
    public DirectTaskFeedback(JdbcTemplate jdbc){this.jdbc=jdbc;}
    public Map<String,Object> of(TaskEntity task){return rows(List.of(task)).getFirst();}
    public List<Map<String,Object>> rows(List<TaskEntity> tasks){
        if(tasks.isEmpty())return List.of();
        var result=new ArrayList<Map<String,Object>>();
        var byId=new HashMap<Long,Map<String,Object>>();
        for(var task:tasks){var row=TaskPublicView.of(task);result.add(row);byId.put(task.getId(),row);}
        String placeholders=String.join(",",Collections.nCopies(byId.size(),"?"));
        for(var run:jdbc.queryForList("select w.direct_task_id,r.protocol_operation,r.state,r.fault,r.last_step,r.state_version from wcs_open_work w join wcs_program_run r on r.id=w.run_id and r.tenant_id=w.tenant_id join wcs_task t on t.id=w.direct_task_id and t.tenant_id=w.tenant_id and t.caller_app_id=w.owner_app_id where w.direct_task_id in ("+placeholders+")",byId.keySet().toArray())){
            var row=byId.get(((Number)run.get("direct_task_id")).longValue());if(row==null)continue;
            var op=ProgramJson.object(run.get("protocol_operation"));op.remove("rmRecovery");
            row.put("protocolOperation",op);row.put("phase",run.get("state"));row.put("stateVersion",run.get("state_version"));
            if(run.get("fault")!=null)row.put("fault",ProgramJson.object(run.get("fault")));
            if(com.cayleywcs.program.ProtocolTerminalView.terminal(op)){
                row.put("status","failed");row.put("phase","failed");row.put("physicalDisposition",op.get("physicalDisposition"));row.put("businessFinishedAt",op.get("businessFinishedAt"));
                row.put("fault",com.cayleywcs.program.ProtocolTerminalView.fault(op,run.get("last_step")));
                if("RECONCILIATION_REQUIRED".equals(op.get("physicalDisposition")) && !"COMPLETE".equals(row.get("effect"))){row.put("effect","UNKNOWN");row.remove("effect_scope");row.remove("effectScope");}
            }
        }
        return result;
    }
}
