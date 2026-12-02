package com.cayleywcs.adapter;

import java.util.*;

/** Physical availability only; retiring an old reservation never proves its action succeeded. */
public record ExecutionIdleFeedback(boolean supported,boolean idle,long observedAt,
        Map<String,Object> state,Map<String,Object> evidence) {
    public ExecutionIdleFeedback {state=Map.copyOf(state);evidence=Map.copyOf(evidence);}
    public static ExecutionIdleFeedback unsupported(String reason){return new ExecutionIdleFeedback(false,false,0,Map.of(),Map.of("reason",reason));}
    public boolean fresh(long now){return supported && observedAt>0 && observedAt<=now+1000 && now-observedAt<=6000;}
}
