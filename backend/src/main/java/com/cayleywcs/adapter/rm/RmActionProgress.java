package com.cayleywcs.adapter.rm;

import com.cayleywcs.adapter.rm.RobotManagerAdapter.RmFailure;
import java.util.*;

/** State of one logical action, owned by its polling thread. Never reuse a permit after a lost reply. */
final class RmActionProgress {
    private final String action, requestId;
    private final long robot;
    private final Set<String> permits = new HashSet<>();
    private Integer attempt;
    private boolean sent;

    RmActionProgress(String action,String requestId,long robot,Integer previousAttempt) {
        this.action=action;
        this.requestId=requestId;
        this.robot=robot;
        attempt=previousAttempt;
    }

    Integer attempt(){return attempt;}
    boolean sent(){return sent;}
    boolean permitAttempted(){return !permits.isEmpty();}

    void accept(Map<String,Object> state) {
        Object id=state.get("robot_id");
        if(!requestId.equals(state.get("action_request_id"))||!action.equals(state.get("operation"))
                ||!(id instanceof Integer||id instanceof Long)||((Number)id).longValue()!=robot)
            throw new RmFailure("RM_QUERY_MISMATCH","rm","RM 返回的原操作号、动作或机器人与请求不一致");
        if("navigate".equals(action)){
            // v2 peers without attempt remain compatible until this operation first advertises it.
            if(state.containsKey("attempt")||attempt!=null){
                if(!(state.get("attempt") instanceof Integer current)||current<1||attempt!=null&&current<attempt)
                    throw new RmFailure("RM_NAV_ATTEMPT_MISMATCH","rm","导航反馈缺少有效的尝试序号或早于已记录的尝试");
                attempt=current;
            }
        }
        sent|=Boolean.TRUE.equals(state.get("sent"));
        if("navigate".equals(action)&&"SUCCEEDED".equals(state.get("phase"))&&state.get("result") instanceof Map<?,?> result
                &&(result.containsKey("attempt")||attempt!=null)
                &&(attempt==null||!attempt.equals(result.get("attempt"))))
            throw new RmFailure("RM_NAV_ATTEMPT_MISMATCH","rm","到站结果与当前导航尝试序号不一致");
    }

    String claimPermit(Map<String,Object> state) {
        if(sent||Boolean.TRUE.equals(state.get("cancelled"))
                ||(attempt!=null||state.containsKey("sent"))&&!Boolean.FALSE.equals(state.get("sent")))
            throw new RmFailure("RM_SEND_STATE_UNKNOWN","rm","下发状态不允许再次授权，等待核对原动作");
        if(!(state.get("permit") instanceof String nonce)||nonce.isBlank())
            throw new RmFailure("RM_PERMIT_MISSING","rm","RM 等待授权但未返回当前操作的许可");
        if(!permits.add(nonce))
            throw new RmFailure("RM_PERMIT_STALE","rm","当前许可已使用，等待 RM 核对原动作");
        return nonce;
    }

    Map<String,Object> withAttempt(Map<String,Object> view) {
        if(attempt==null)return view;
        var copy=new LinkedHashMap<>(view);
        copy.put("attempt",attempt);
        return Map.copyOf(copy);
    }
}
