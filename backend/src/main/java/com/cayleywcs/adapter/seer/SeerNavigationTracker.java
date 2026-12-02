package com.cayleywcs.adapter.seer;

import java.util.*;

/** Legacy 3051 has no verified task-id contract: never accept an unchanged previous completion. */
public final class SeerNavigationTracker {
    public record Feedback(Object connection,Map<String,Object> before,Map<String,Object> location,
            Map<String,Object> speed,Map<String,Object> alarms,Map<String,Object> navigation,long sampledAt) {
        public boolean consistent(){return Objects.equals(before.get("task_status"),navigation.get("task_status"))
                && Objects.equals(before.get("target_id"),navigation.get("target_id"))
                && Objects.equals(before.get("task_type"),navigation.get("task_type"))
                && Objects.equals(before.get("unfinished_path"),navigation.get("unfinished_path"))
                && Objects.equals(before.get("finished_path"),navigation.get("finished_path"));}
        public boolean matchesRoute(String station) {
            String goal=routeGoal(navigation);
            return consistent() && integer(navigation.get("task_type"))==3
                    && station.equals(goal==null?navigation.get("target_id"):goal);
        }
        public int status() { return integer(navigation.get("task_status")); }
        public boolean chassisStopped() {
            return Boolean.TRUE.equals(speed.get("is_stop")) && zero(speed.get("vx")) && zero(speed.get("vy")) && zero(speed.get("w"));
        }
        public Map<String,Object> evidence(){return Map.of("navigation",navigation,"location",location,"speed",speed,"alarms",alarms,"sampledAt",sampledAt);}
    }
    public record Outcome(String phase,boolean arrived,String errorCode,String errorSource,String message) { }
    private final String station;
    private final Feedback baseline;
    private boolean observed;
    private boolean routed;
    private long stationarySince=-1;
    private final Set<String> oldFaults;
    public SeerNavigationTracker(String station,Feedback baseline){this.station=station;this.baseline=baseline;oldFaults=new HashSet<>(faults(baseline.alarms()));}
    public Outcome observe(Feedback f,long now) {
        if(f.connection()!=baseline.connection())return fail("AGV_CONNECTION_CHANGED","engine","导航期间状态连接已更换，结果待核对，禁止自动重发");
        if(!f.consistent()){stationarySince=-1;return waitFor("sampling");}
        var n=f.navigation();int status=integer(n.get("task_status"));boolean target=station.equals(n.get("target_id"));
        boolean fixed=integer(n.get("task_type"))==3;
        String routeGoal=routeGoal(n);boolean matchingRoute=station.equals(routeGoal);
        if(fixed && Set.of(1,2,3).contains(status) && (target || matchingRoute)) {
            observed=true;if(matchingRoute && !target)routed=true;
        }
        // A fresh, different terminal target can identify a very short journey; identical old feedback cannot.
        if(target && fixed && !station.equals(baseline.navigation().get("target_id")) && Set.of(4,5,6).contains(status))observed=true;
        if(fixed && Set.of(5,6).contains(status) && (target || matchingRoute)
                && (status!=integer(baseline.navigation().get("task_status"))
                    || !Objects.equals(n.get("target_id"),baseline.navigation().get("target_id"))
                    || !Objects.equals(n.get("unfinished_path"),baseline.navigation().get("unfinished_path")))) {
            observed=true;if(matchingRoute && !target)routed=true;
        }
        var codes=faults(f.alarms());
        boolean related=target || matchingRoute || routed && routeGoal==null;
        if(observed && related && fixed && status==5) {
            String code=codes.isEmpty()?"AGV_NAV_FAILED":codes.getFirst();
            return fail(code,codes.isEmpty()?"engine":"application","导航失败（1020 task_status=5）"+(codes.isEmpty()?"，设备未提供原生故障码":"，1050 原生故障码="+String.join(",",codes)));
        }
        if(observed && status==6 && (related || Objects.toString(n.get("target_id"),"").isBlank()))return fail("AGV_NAV_CANCELLED","engine","设备报告导航已取消（1020 task_status=6）");
        if(observed && status==5 && Objects.toString(n.get("target_id"),"").isBlank())return fail(codes.isEmpty()?"AGV_NAV_FAILED":codes.getFirst(),codes.isEmpty()?"engine":"application","本次导航失败，设备已清空目标，原生故障码="+codes);
        // target_id can be the next waypoint. A route ending at our station still belongs to this navigation.
        if(observed && (routeGoal!=null && !matchingRoute
                || routeGoal==null && !routed && !target && !Objects.toString(n.get("target_id"),"").isBlank()))
            return fail("AGV_TARGET_CHANGED","engine","导航最终目标已被其他指令更改，结果待核对");
        var newCodes=codes.stream().filter(code->!oldFaults.contains(code)).toList();
        if(!newCodes.isEmpty())return fail(newCodes.getFirst(),"application","导航期间设备报告错误或致命故障="+String.join(",",newCodes));
        boolean stopped=f.chassisStopped();
        boolean located=station.equals(f.location().get("current_station")) && f.location().get("confidence") instanceof Number confidence
                && Double.isFinite(confidence.doubleValue()) && confidence.doubleValue()>0 && confidence.doubleValue()<=1;
        if(observed && target && fixed && status==4 && stopped && located && codes.isEmpty()) {
            if(stationarySince<0)stationarySince=now;
            if(now-stationarySince>=200_000_000L)return new Outcome("arrived",true,null,null,"导航已到站并持续停稳");
            return waitFor("settling");
        }
        stationarySince=-1;
        return waitFor(!observed?"confirming":status==3?"suspended":status==1?"queued":status==4 && target?"settling":"running");
    }
    public boolean observed(){return observed;}
    /** Fresh idle evidence permits retiring an old command, never marking its run successful. */
    public static boolean canReconcile(Feedback feedback) {
        if(!feedback.consistent() || !(feedback.location().get("confidence") instanceof Number confidence)
                || !Double.isFinite(confidence.doubleValue()) || confidence.doubleValue()<=0 || confidence.doubleValue()>1
                || Objects.toString(feedback.location().get("current_station"),"").isBlank()
                || !Boolean.TRUE.equals(feedback.speed().get("is_stop"))
                || !zero(feedback.speed().get("vx")) || !zero(feedback.speed().get("vy")) || !zero(feedback.speed().get("w")))return false;
        String target=Objects.toString(feedback.navigation().get("target_id"),"");
        return switch(integer(feedback.navigation().get("task_status"))) {
            case 0,5,6 -> true;
            case 4 -> !target.isBlank() && target.equals(feedback.location().get("current_station"));
            default -> false;
        };
    }
    public boolean confirmedFailure(Feedback feedback) {
        String target=Objects.toString(feedback.navigation().get("target_id"),"");
        return observed && feedback.connection()==baseline.connection() && feedback.consistent()
                && Set.of(5,6).contains(integer(feedback.navigation().get("task_status")))
                && (routeGoal(feedback.navigation())==null || station.equals(routeGoal(feedback.navigation())))
                && (station.equals(target) || target.isBlank() || station.equals(routeGoal(feedback.navigation()))
                    || routed && routeGoal(feedback.navigation())==null)
                && Boolean.TRUE.equals(feedback.speed().get("is_stop"))
                && zero(feedback.speed().get("vx")) && zero(feedback.speed().get("vy")) && zero(feedback.speed().get("w"));
    }
    private static String routeGoal(Map<String,Object> navigation) {
        if(!(navigation.get("unfinished_path") instanceof List<?> path) || path.isEmpty())return null;
        for(Object point:path)if(!(point instanceof String id) || id.isBlank())return null;
        return (String)path.getLast();
    }
    public static boolean faultsKnown(Map<String,Object> alarms) {
        for(String level:List.of("fatals","errors","warnings")) {
            if(!(alarms.get(level) instanceof List<?> list))return false;
            for(Object item:list)if(!(item instanceof Map<?,?> map)||alarmCodes(map).isEmpty())return false;
        }
        return true;
    }
    private static List<String> alarmCodes(Map<?,?> map) {
        var keys=map.keySet().stream().filter(k->k instanceof String text&&text.matches("[1-9][0-9]{0,8}")).map(Object::toString).toList();
        if(!map.containsKey("code"))return keys;
        try {long code=new java.math.BigDecimal(map.get("code").toString()).longValueExact();if(code<=0||code>999999999)return List.of();String value=Long.toString(code);return keys.isEmpty()||keys.size()==1&&keys.contains(value)?List.of(value):List.of();}catch(RuntimeException ex){return List.of();}
    }
    public static List<String> faults(Map<String,Object> alarms) {
        var codes=new LinkedHashSet<String>();
        for(String level:List.of("fatals","errors"))if(alarms.get(level) instanceof List<?> list)
            for(Object item:list)if(item instanceof Map<?,?> map)codes.addAll(alarmCodes(map));
        return List.copyOf(codes);
    }
    private static boolean zero(Object value){return value instanceof Number n && Double.isFinite(n.doubleValue()) && Math.abs(n.doubleValue())<=0.001;}
    private static int integer(Object value){return value instanceof Number n?n.intValue():-1;}
    private static Outcome waitFor(String phase){return new Outcome(phase,false,null,null,"");}
    private static Outcome fail(String code,String source,String message){return new Outcome("failed",false,code,source,message);}
}
