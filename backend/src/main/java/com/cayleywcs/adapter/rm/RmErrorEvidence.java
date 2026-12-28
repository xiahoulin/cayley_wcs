package com.cayleywcs.adapter.rm;

import com.cayleywcs.common.diagnostic.Diagnostics;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/** Only error fields can leave the adapter. Never persist a session, permit or entire response. */
final class RmErrorEvidence {
    private RmErrorEvidence() {}

    static Map<String,Object> from(Map<?,?> response, String code, String source, String message,
                                   Map<String,Object> previous) {
        var out=new LinkedHashMap<String,Object>();
        String safeCode=identifier(code,"RM_INVALID_RESPONSE");
        String safeSource=identifier(source,"rm");
        out.put("code",safeCode);
        out.put("source",safeSource);
        if(message!=null&&!message.isBlank())out.put("message",Diagnostics.publicMessage(message));
        if(response.get("sent") instanceof Boolean sent)out.put("sent",sent);
        var data=response.get("data") instanceof Map<?,?> body?body:response;
        var result=data.get("result") instanceof Map<?,?> m?m:Map.of();
        var diagnostics=response.get("diagnostic") instanceof Map<?,?> d?d:Map.of();
        var original=identifier(result.get("original_code"),"");
        var detailCode=identifier(diagnostics.get("code"),"");
        if(original.isEmpty()&&!safeCode.equals(detailCode))original=detailCode;
        if(original.isEmpty()&&!previous.isEmpty()&&!safeCode.equals(previous.get("code")))
            original=Objects.toString(previous.get("code"),"");
        if(!original.isEmpty()){
            out.put("original_code",original);
            boolean same=original.equals(previous.get("code"));
            var origin=identifier(result.get("original_source"),same?Objects.toString(previous.get("source"),""):"");
            if(!origin.isEmpty())out.put("original_source",origin);
            Object detail=result.get("original_message");
            if(detail==null&&same)detail=previous.get("message");
            if(detail instanceof String text&&!text.isBlank())out.put("original_message",Diagnostics.publicMessage(text));
        }
        var fallback=Diagnostics.of(original.isEmpty()?safeCode:original,
                Objects.toString(out.get("original_source"),safeSource),Objects.toString(out.get("original_message"),message));
        for(String key:new String[]{"reason","suggestion"}){
            Object value=diagnostics.get(key);
            out.put(key,value instanceof String text&&text.matches("(?s).*\\p{IsHan}.*")?Diagnostics.publicMessage(text):fallback.get(key));
        }
        return Map.copyOf(out);
    }

    private static String identifier(Object value,String fallback) {
        var s=Objects.toString(value,"");
        return s.matches("[A-Za-z0-9_.-]{1,96}")?s:fallback;
    }
}
