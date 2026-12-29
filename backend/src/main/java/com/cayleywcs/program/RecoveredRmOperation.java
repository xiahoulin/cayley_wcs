package com.cayleywcs.program;

import static com.cayleywcs.program.ProgramJson.*;
import com.cayleywcs.adapter.ExecutionStop;
import com.cayleywcs.application.mapper.ApplicationMapper;
import com.cayleywcs.connection.ConnectionManager;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** A lost JS stack cannot be replayed. Read the original RM operation and preserve physical evidence for reconciliation. */
@Component
class RecoveredRmOperation {
    private final JdbcTemplate jdbc;private final ApplicationMapper apps;private final ConnectionManager connections;
    private final Set<String> observing=ConcurrentHashMap.newKeySet();
    RecoveredRmOperation(JdbcTemplate jdbc,ApplicationMapper apps,ConnectionManager connections){this.jdbc=jdbc;this.apps=apps;this.connections=connections;}
    @Scheduled(fixedDelay=1000)
    public void observe(){
        for(var row:jdbc.queryForList("select id,tenant_id,protocol_operation from wcs_program_run where state='reconciling_after_restart' and finished_at is null")){
            var op=object(row.get("protocol_operation"));var rm=object(op.get("rmRecovery"));
            if(rm.isEmpty() || op.containsKey("reconciledResult") || !(op.get("deadlineAt") instanceof Number deadline))continue;
            long remaining=deadline.longValue()-System.currentTimeMillis();if(remaining<=0)continue;
            String run=String.valueOf(row.get("id"));if(!observing.add(run))continue;
            try{
                long id=number(op.get("appId"));var app=apps.selectById(id);
                if(app==null || !Objects.equals(app.getTenant_id(),row.get("tenant_id")) || !Objects.equals(number(rm.get("configurationEpoch")),app.getConfiguration_epoch()) || !connections.matchesConfiguration(app)){
                    observing.remove(run);continue;
                }
                Integer attempt=(Integer)op.get("attempt");
                connections.withRobotManager(id,a->a.observeOriginal(text(rm,"action"),object(rm.get("inputs")),text(op,"operationId"),remaining,new ExecutionStop.Scope(),attempt))
                    .whenComplete((result,error)->{
                        try{
                            var evidence=new LinkedHashMap<>(op);
                            if(error==null && result!=null){
                                evidence.put("reconciledResult",result.response());evidence.put("reconciledAt",System.currentTimeMillis());
                                if(result.attempt()!=null)evidence.put("attempt",result.attempt());
                            }else if((error instanceof CompletionException?error.getCause():error) instanceof com.cayleywcs.adapter.rm.RobotManagerAdapter.RmFailure failure){
                                if(failure.recovery.get("attempt")!=null)evidence.put("attempt",failure.recovery.get("attempt"));
                                if(!"RM_RESPONSE_UNAVAILABLE".equals(failure.recovery.get("reason")))evidence.putIfAbsent("rmError",failure.rmError);
                                if(evidence.equals(op))return;
                            }else return;
                            jdbc.update("update wcs_program_run set protocol_operation=?,state_version=state_version+1,updated_at=? where id=? and protocol_operation=?",encode(evidence),System.currentTimeMillis(),run,row.get("protocol_operation"));
                        }finally{observing.remove(run);}
                    });
            }catch(RuntimeException e){observing.remove(run);}
        }
    }
}
