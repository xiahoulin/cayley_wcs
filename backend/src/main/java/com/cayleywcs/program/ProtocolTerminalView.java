package com.cayleywcs.program;

import com.cayleywcs.common.diagnostic.Diagnostics;
import java.util.*;
import static com.cayleywcs.program.ProgramJson.*;

/** Business failure is authoritative when journalled. Physical stop confirmation may still be pending. */
public final class ProtocolTerminalView {
    private ProtocolTerminalView(){}
    public static boolean terminal(Map<String,Object> op){return Set.of("EXCEPTION_TIMEOUT","SERIOUS_FAULT").contains(text(op,"phase"));}
    public static Map<String,Object> fault(Map<String,Object> op,Object step){
        boolean timeout="EXCEPTION_TIMEOUT".equals(op.get("phase"));
        var f=new LinkedHashMap<String,Object>();f.put("code",timeout?"PROTOCOL_EXCEPTION_TIMEOUT":"DEVICE_FAULT");f.put("rawCode",op.get("rawCode"));
        f.put("source",timeout?"engine":"application");f.put("severity",op.get("severity"));f.put("operationId",op.get("operationId"));f.put("message",op.get("reason"));f.put("occurredAt",op.get("businessFinishedAt"));
        f.put("step",step==null?Map.of("nodeId",text(op,"nodeId")):object(step));
        f.put("diagnostic",Diagnostics.of(text(op,"rawCode").isBlank()?text(f,"code"):text(op,"rawCode"),text(f,"source"),text(f,"message")));
        return f;
    }
    public static Map<String,Object> project(Map<String,Object> row){
        var op=object(row.get("protocol_operation"));if(!terminal(op))return diagnose(row);
        row.put("physicalDisposition",op.get("physicalDisposition"));row.put("businessFinishedAt",op.get("businessFinishedAt"));
        if(row.get("finished_at")==null){
            var f=fault(op,row.get("last_step"));row.put("fault",f);row.put("state","failed");row.put("finished_at",op.getOrDefault("businessFinishedAt",row.get("updated_at")));
            row.put("error_code","EXCEPTION_TIMEOUT".equals(op.get("phase"))?"PROTOCOL_EXCEPTION_TIMEOUT":op.get("rawCode"));row.put("error_source",f.get("source"));row.put("message",f.get("message"));
        }
        if(op.get("businessFinishedAt")!=null)row.put("finished_at",op.get("businessFinishedAt"));
        return diagnose(row);
    }
    private static Map<String,Object> diagnose(Map<String,Object> row){
        String code=text(row,"error_code");
        if(code.isBlank()||"0".equals(code))return row;
        var fault=object(row.get("fault"));
        var diagnostic=fault.getOrDefault("diagnostic",Diagnostics.of(code,text(row,"error_source"),text(row,"message")));
        row.put("diagnostic",diagnostic);
        if(!fault.isEmpty()&&!fault.containsKey("diagnostic")){
            var enriched=new LinkedHashMap<>(fault);
            enriched.put("diagnostic",diagnostic);
            row.put("fault",enriched);
        }
        return row;
    }
}
