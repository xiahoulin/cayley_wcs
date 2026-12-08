package com.cayleywcs.adapter.seer;

import java.util.*;

/** Legacy 3051 has no verified task-id contract: never accept an unchanged previous completion. */
public final class SeerNavigationTracker {
    public record Feedback(Object connection,Map<String,Object> before,Map<String,Object> location,
            Map<String,Object> speed,Map<String,Object> alarms,Map<String,Object> navigation,long sampledAt) {
        public boolean consistent(){return Objects.equals(before.get("task_status"),navigation.get("task_status"))
                && Objects.equals(before.get("task_id"),navigation.get("task_id"))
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
    private Object generation;
    private long stationarySince=-1;
    private final Set<String> oldFaults;
    public SeerNavigationTracker(String station,Feedback baseline){this.station=station;this.baseline=baseline;generation=baseline.connection();oldFaults=new HashSet<>(faults(baseline.alarms()));}
    public boolean recognizesGeneration(Feedback f,String originalId){
        if(f.connection()==generation)return true;
        if(observed && f.matchesRoute(station) && originalId!=null && !originalId.isBlank() && !Set.of("0","-1").contains(originalId)
                && originalId.equals(f.navigation().get("task_id"))){
            generation=f.connection();stationarySince=-1;return true;
        }
        return false;
    }
    public Outcome observe(Feedback f,long now) {
        if(f.connection()!=generation)return fail("AGV_CONNECTION_CHANGED","engine","导航期间状态连接已更换，结果待核对，禁止自动重发");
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
        return idleRejection(feedback)==null;
    }
    static String idleRejection(Feedback feedback) {
        if(!feedback.consistent())return "导航状态或路径在采样期间发生变化";
        if(!localized(feedback.location()))return "车辆定位未确认（1004）";
        int status=feedback.status();
        if(!Set.of(0,4,5,6).contains(status))return "导航尚未结束（1020 task_status="+status+"）";
        if(!feedback.chassisStopped())return "车辆底盘尚未确认停稳（1005）";
        if("".equals(feedback.location().get("current_station"))
                && !(feedback.navigation().get("unfinished_path") instanceof List<?> path && path.isEmpty()))
            return "车辆停在站点之间，未确认待通过路径为空（1020 unfinished_path）";
        if(status==4) {
            Object target=feedback.navigation().get("target_id");
            if(!(target instanceof String station) || station.isBlank() || !station.equals(feedback.location().get("current_station")))
                return "导航报告已到站，但当前站点与目标站点不一致";
        }
        return null;
    }
    static boolean localized(Map<String,Object> location) {
        if(!(location.get("confidence") instanceof Number confidence) || !Double.isFinite(confidence.doubleValue())
                || confidence.doubleValue()<=0 || confidence.doubleValue()>1)return false;
        // SRC can clear current_station between stations while still providing a valid map pose.
        if(!(location.get("current_station") instanceof String station))return false;
        if(!station.isEmpty())return !station.isBlank();
        return location.get("x") instanceof Number x && Double.isFinite(x.doubleValue())
                && location.get("y") instanceof Number y && Double.isFinite(y.doubleValue());
    }
    static String restartOwnerRejection(String station,Map<String,Object> previous,Feedback current) {
        if(!current.consistent())return "车辆导航在采样期间发生变化，无法确认应取消的任务";
        if(!activeRoute(station,current.navigation()))return "车辆正在执行其他导航或路径未经确认，保留当前任务";
        if(!activeRoute(station,previous))return "原程序缺少该站点的活动导航反馈，无法确认车辆任务归属";
        if(bothUnnumbered(previous,current.navigation())) {
            if(!(previous.get("unfinished_path") instanceof List<?> path) || path.isEmpty()
                    || !path.equals(current.navigation().get("unfinished_path"))
                    || !Objects.equals(previous.get("finished_path"),current.navigation().get("finished_path"))
                    || !Objects.equals(previous.get("target_id"),current.navigation().get("target_id")))
                return "车辆未提供原生任务编号，旧导航与当前路径未能逐站匹配";
            return current.chassisStopped()?null:"车辆未提供原生任务编号且底盘尚未停稳，禁止取消";
        }
        Object id=previous.get("task_id");
        if(!(id instanceof String value) || value.isBlank() || !value.equals(value.strip())
                || Set.of("0","-1").contains(value) || !id.equals(current.navigation().get("task_id")))
            return "无法核实活动导航的原生任务编号，保留当前导航";
        return null;
    }
    static boolean bothUnnumbered(Map<String,Object> previous,Map<String,Object> current) {
        return missingTaskId(previous.get("task_id")) && missingTaskId(current.get("task_id"));
    }
    private static boolean missingTaskId(Object id) { return id==null || "".equals(id); }
    private static boolean activeRoute(String station,Map<String,Object> nav) {
        if(integer(nav.get("task_type"))!=3 || !Set.of(1,2,3).contains(integer(nav.get("task_status"))))return false;
        Object path=nav.get("unfinished_path");
        if(path!=null && !(path instanceof List<?>))return false;
        if(path instanceof List<?> points && !points.isEmpty())return station.equals(routeGoal(nav));
        return station.equals(nav.get("target_id"));
    }
    public boolean confirmedFailure(Feedback feedback) {
        String target=Objects.toString(feedback.navigation().get("target_id"),"");
        return observed && feedback.connection()==generation && feedback.consistent()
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
    public static List<com.cayleywcs.adapter.FaultFeedback.Signal> activeSignals(Map<String,Object> alarms){
        var out=new ArrayList<com.cayleywcs.adapter.FaultFeedback.Signal>();
        for(String level:List.of("fatals","errors","warnings"))if(alarms.get(level) instanceof List<?> entries)for(Object entry:entries)if(entry instanceof Map<?,?> m)for(var code:alarmCodes(m))out.add(new com.cayleywcs.adapter.FaultFeedback.Signal(Long.parseLong(code),level.equals("fatals")?"fatal":level.equals("errors")?"error":"warn"));
        return out;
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
