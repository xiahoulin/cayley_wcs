package com.cayleywcs.adapter.seer;

import com.cayleywcs.adapter.AbstractProtocolAdapter;
import com.cayleywcs.adapter.AdapterContext;
import com.cayleywcs.adapter.CollectionContract;
import com.cayleywcs.adapter.ExecutionIdleFeedback;
import com.cayleywcs.adapter.ExecutionPause;
import com.cayleywcs.adapter.ExecutionStop;
import com.cayleywcs.adapter.FaultFeedback;
import com.cayleywcs.adapter.ProtocolException;
import com.cayleywcs.adapter.readonly.DeviceEndpoints;
import com.cayleywcs.common.exception.WcsException;
import com.cayleywcs.common.support.CryptoSupport;
import com.cayleywcs.protocol.entity.ProtocolPointEntity;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import java.util.concurrent.TimeUnit;

public final class SeerTcpAdapter extends AbstractProtocolAdapter {
    public static final Map<String,Integer> FIELDS = Map.of("seer_location",1004,"seer_speed",1005,"seer_navigation",1020,"seer_faults",1050);
    private final DeviceEndpoints endpoints;
    private final ObjectMapper json = new ObjectMapper();
    private volatile SeerQuerySession session;
    private volatile Boolean navigationSent;
    public SeerTcpAdapter(DeviceEndpoints endpoints) { this.endpoints = endpoints; }
    @Override public String protocolType() { return "tcp"; }
    @Override protected void doConnect(AdapterContext ctx) throws Exception {
        session = new SeerQuerySession(SeerConnectionSettings.endpoint(ctx.application(),endpoints,false,ctx.timeoutMs()));
        session.connect();
    }
    @Override protected void doDisconnect() { SeerQuerySession active = session; session = null; if (active != null) active.close(); }
    @Override public boolean isConnected() { SeerQuerySession active = session; return active != null && active.connected(); }
    @Override public boolean heartbeat() { return isConnected(); }
    @Override public CollectionContract.Capability collectionCapability(AdapterContext definition) {
        if(!protocolType().equals(definition.protocolType()))return CollectionContract.Capability.unsupported("协议传输类型与仙工适配器不匹配");
        int api=SeerFunctionCatalog.api(definition.points());
        if(api==3051)return CollectionContract.Capability.unsupported("导航下发属于设备动作，禁止加入周期采集");
        if(!SeerFunctionCatalog.QUERIES.contains(api))return CollectionContract.Capability.unsupported("该协议未声明仙工只读查询能力");
        return new CollectionContract.Capability(true,"",List.of("POLL"),definition.points().stream().filter(p->"response".equals(p.getDirection())).toList(),api==1050);
    }
    @Override public CollectionContract.Operation planCollection(AdapterContext definition,long bindingId,String operation,String mode,long intervalMs) {
        var plan=super.planCollection(definition,bindingId,operation,mode,intervalMs);
        if(SeerFunctionCatalog.api(definition.points())==1050 && definition.points().stream().noneMatch(p->"seer_faults".equals(p.getField_name())))
            throw new ProtocolException(4223,"故障查询必须选择实时故障反馈点位");
        return plan;
    }
    @Override public CollectionContract.Sample collect(CollectionContract.Operation operation) {
        var values=readAll(operation.points());var times=new LinkedHashMap<String,Long>();long now=System.currentTimeMillis();
        for(var p:operation.points())if(values.get(p.getField_name())!=null)times.put(p.getField_name(),now);
        var faults=values.containsKey("seer_faults")?readFaults(values):FaultFeedback.unsupported();
        return new CollectionContract.Sample(values,times,faults);
    }
    @Override public Object read(ProtocolPointEntity point) {
        if(SeerPointCatalog.NAV_SENT.equals(point.getField_name())) return navigationSent;
        int api = api(point);
        try { requireConnected(); return value(point,session.query(api)); }
        catch (Exception ex) { doDisconnect(); throw failure(point.getField_name(), ex); }
    }
    /** Every poll queries each status packet once, regardless of the number of scalar points. */
    @Override public Map<String,Object> readAll(List<ProtocolPointEntity> points) {
        Map<Integer,Map<String,Object>> packets=new LinkedHashMap<>();
        Map<String,Object> result=new LinkedHashMap<>();
        try {
            requireConnected();
            for(var point:points) {
                if(!"response".equals(point.getDirection())) continue;
                if(SeerPointCatalog.NAV_SENT.equals(point.getField_name())) { result.put(point.getField_name(),navigationSent); continue; }
                int api=api(point);
                if(!packets.containsKey(api)) packets.put(api,session.query(api));
                result.put(point.getField_name(),value(point,packets.get(api)));
            }
            return result;
        } catch(SeerQuerySession.RemoteError ex) {throw new ProtocolException(ex.code,ex.getMessage(),ex);}
        catch(Exception ex) { doDisconnect(); throw failure("仙工状态",ex); }
    }
    private int api(ProtocolPointEntity point) {
        if(Long.valueOf(4).equals(point.getTemplate_version()) && Set.of("ret_code","err_msg").contains(point.getField_name())) {
            int api=Integer.parseInt(point.getAddress().split(":")[0]);
            if(SeerFunctionCatalog.QUERIES.contains(api) && point.getAddress().equals(api+":/"+point.getField_name()) && "response".equals(point.getDirection()))return api;
            throw new ProtocolException(4223,"该功能不能通过状态通道读取");
        }
        Integer legacy=FIELDS.get(point.getField_name());
        var field=SeerPointCatalog.field(point.getField_name());
        String address=legacy!=null?legacy.toString():field!=null?field.address():null;
        if(address==null || !address.equals(point.getAddress()) || !"response".equals(point.getDirection()))
            throw new ProtocolException(4223,"仙工只读点位不在已发布合同中");
        return legacy!=null?legacy:field.api();
    }
    private Object value(ProtocolPointEntity point,Map<String,Object> packet) throws Exception {
        if(Long.valueOf(4).equals(point.getTemplate_version()) && Set.of("ret_code","err_msg").contains(point.getField_name())) {
            var payload=(Map<?,?>)packet.get("payload");
            if ("ret_code".equals(point.getField_name()) && !payload.containsKey("ret_code")) return 0;
            return payload.get(point.getField_name());
        }
        var field=SeerPointCatalog.field(point.getField_name());
        if(field==null)return json.writeValueAsString(packet);
        Object raw=((Map<?,?>)packet.get("payload")).get(field.key());
        if(raw==null)return null;
        if("STRING".equals(point.getLogical_type()) && !(raw instanceof String)) raw=json.writeValueAsString(raw);
        // Optional firmware fields can be absent or have an unsupported shape; never fabricate a value.
        try { return com.cayleywcs.protocol.contract.PointContractValidator.value(protocolType(),point,raw,4225); }
        catch(com.cayleywcs.common.exception.WcsException ex) { return null; }
    }
    @Override public void write(ProtocolPointEntity point, Object value) {
        throw new ProtocolException(4223, "仙工状态点位只读；导航须通过导航至站点专用操作下发");
    }
    public String assertNavigationIdle() {
        try {
            requireConnected();
            var location=(Map<?,?>)session.query(1004).get("payload");
            var speed=(Map<?,?>)session.query(1005).get("payload");
            var nav=(Map<?,?>)session.query(1020).get("payload");
            if(!mechanismIdle((Map<?,?>)session.query(1027).get("payload")))throw new com.cayleywcs.common.exception.WcsException(409,"顶升机构仍在动作、故障或状态未知，禁止覆盖动作");
            if(!(location.get("confidence") instanceof Number confidence) || confidence.doubleValue()<=0 || confidence.doubleValue()>1)
                throw new com.cayleywcs.common.exception.WcsException(409,"车辆定位置信度未知或无效，禁止下发导航");
            int status=((Number)nav.get("task_status")).intValue();
            if(!Set.of(0,4,5,6).contains(status) || !Boolean.TRUE.equals(speed.get("is_stop"))
                    || Math.abs(((Number)speed.get("vx")).doubleValue())>0.001
                    || Math.abs(((Number)speed.get("vy")).doubleValue())>0.001
                    || Math.abs(((Number)speed.get("w")).doubleValue())>0.001)
                throw new com.cayleywcs.common.exception.WcsException(409,"车辆正在执行任务或尚未停稳，禁止覆盖导航");
            return SeerNavigationSession.sourceId(location.get("current_station"));
        } catch(java.io.IOException ex) { doDisconnect();throw failure("导航前状态确认",ex); }
    }
    @Override public ExecutionIdleFeedback executionIdle() {
        return executionIdle(navigationFeedback());
    }
    private ExecutionIdleFeedback executionIdle(SeerNavigationTracker.Feedback feedback) {
        Map<?,?> jack;
        try{jack=(Map<?,?>)session.query(1027).get("payload");}catch(java.io.IOException ex){doDisconnect();throw failure("机构空闲状态采样",ex);}
        String reason=restartInterlock(feedback,jack);
        if(reason==null)reason=SeerNavigationTracker.idleRejection(feedback);
        var state=new LinkedHashMap<String,Object>();state.put("connection",feedback.connection());state.put("navigation",Map.of("status",Objects.toString(feedback.navigation().get("task_status"),"UNKNOWN"),"target",Objects.toString(feedback.navigation().get("target_id"),""),"type",Objects.toString(feedback.navigation().get("task_type"),"UNKNOWN")));
        state.put("station",Objects.toString(feedback.location().get("current_station"),""));state.put("faults",SeerNavigationTracker.faults(feedback.alarms()));
        var evidence=new LinkedHashMap<String,Object>(feedback.evidence());evidence.put("mechanism",jack);
        if(reason!=null)evidence.put("reason",reason);
        return new ExecutionIdleFeedback(true,reason==null,feedback.sampledAt(),state,evidence);
    }
    private static String restartInterlock(SeerNavigationTracker.Feedback feedback,Map<?,?> jack) {
        if(!SeerNavigationTracker.faultsKnown(feedback.alarms()))return "车辆实时故障反馈不完整（1050）";
        var faults=SeerNavigationTracker.faults(feedback.alarms());
        if(!faults.isEmpty())return "车辆仍有故障（1050）："+String.join("、",faults);
        if(!mechanismIdle(jack))return "顶升机构仍在动作、故障或状态未知（1027）";
        return null;
    }
    public ExecutionIdleFeedback restartIdle() {
        return executionIdle(navigationPreflight());
    }
    /** Names and suggestions belong to the application dictionary; this layer reports only live device evidence. */
    public static final class NavigationSafetyFailure extends WcsException {
        public final String code;
        public final List<String> nativeCodes;
        public final Map<String,Object> evidence;
        private NavigationSafetyFailure(String code,String message,List<String> nativeCodes,Map<String,Object> evidence) {
            super(409,message);
            this.code=code;
            this.nativeCodes=List.copyOf(nativeCodes);
            this.evidence=Map.copyOf(evidence);
        }
    }
    public SeerNavigationTracker.Feedback navigationPreflight() {
        var feedback=navigationFeedback();
        var activity=SeerNavigationTracker.activeSignals(feedback.alarms());
        if(com.cayleywcs.adapter.ProtocolRecovery.managed())com.cayleywcs.adapter.ProtocolRecovery.assessFatal(activity);
        try {
            var emergency=(Map<?,?>)session.query(1012).get("payload");
            if(com.cayleywcs.adapter.ProtocolRecovery.managed() && List.of("emergency","driver_emc","soft_emc").stream().anyMatch(k->Boolean.TRUE.equals(emergency.get(k))))
                throw new com.cayleywcs.adapter.ProtocolRecovery.Abnormal(new com.cayleywcs.adapter.ProtocolRecovery.Observation("AGV_EMERGENCY_STOP","fatal","车辆急停信号尚未解除"));
            var obstacle=(Map<?,?>)session.query(1006).get("payload");
            Map<String,Object> evidence=Map.of("feedback",feedback.evidence(),"obstacle",obstacle,"emergency",emergency);
            boolean validEmergency=emergency.get("emergency") instanceof Boolean;
            boolean stoppedByEmergency=false;
            for(String field:List.of("emergency","driver_emc","soft_emc")) {
                if(emergency.containsKey(field) && !(emergency.get(field) instanceof Boolean))validEmergency=false;
                if(Boolean.TRUE.equals(emergency.get(field)))stoppedByEmergency=true;
            }
            var codes=SeerNavigationTracker.faults(feedback.alarms());
            boolean blocked=Boolean.TRUE.equals(obstacle.get("blocked"));
            if(stoppedByEmergency)throw new NavigationSafetyFailure("AGV_EMERGENCY_STOP","车辆急停信号尚未解除",codes,evidence);
            if(com.cayleywcs.adapter.ProtocolRecovery.managed())com.cayleywcs.adapter.ProtocolRecovery.assess(activity);
            else if(!codes.isEmpty())throw new NavigationSafetyFailure(codes.getFirst(),blocked?"车辆检测到障碍阻挡":"车辆报告故障",codes,evidence);
            if(!validEmergency || !(obstacle.get("blocked") instanceof Boolean))
                throw new NavigationSafetyFailure("AGV_SAFETY_FEEDBACK_UNAVAILABLE","车辆障碍或急停反馈不完整",List.of(),evidence);
            if(blocked)throw new NavigationSafetyFailure("AGV_OBSTACLE_BLOCKED","车辆检测到障碍阻挡",List.of(),evidence);
            if(!SeerNavigationTracker.faultsKnown(feedback.alarms()))
                throw new NavigationSafetyFailure("AGV_FAULT_FEEDBACK_UNAVAILABLE","车辆实时故障反馈不完整",List.of(),evidence);
            return feedback;
        } catch(java.io.IOException ex){throw failure("导航前障碍与急停状态采样",ex);}
    }
    private static boolean mechanismIdle(Map<?,?> jack) {
        if(jack.get("jack_state") instanceof Number state && state.doubleValue()==255)return false;
        if(Boolean.FALSE.equals(jack.get("jack_enable")))return true;
        return jack.get("jack_speed") instanceof Number speed && Double.isFinite(speed.doubleValue()) && Math.abs(speed.doubleValue())<=0.0001
                && jack.get("jack_error_code") instanceof Number code && code.doubleValue()==0 && Boolean.FALSE.equals(jack.get("jack_emc"));
    }
    /** API 1050 is a live alarm source, independent of the last navigation result. */
    @Override public FaultFeedback readFaults(Map<String,Object> feedback) {
        try {
            requireConnected();
            var packet=feedback.get("seer_faults") instanceof String raw?json.readValue(raw,Map.class):session.query(1050);
            if(!(packet.get("payload") instanceof Map<?,?> alarms))return FaultFeedback.unknown("1050");
            var signals=new ArrayList<FaultFeedback.Signal>();
            for(String level:List.of("fatals","errors","warnings")) {
                // An omitted category is unknown, never an all-clear confirmation.
                if(!(alarms.get(level) instanceof List<?> entries))return FaultFeedback.unknown("1050");
                for(Object entry:entries) {
                    if(!(entry instanceof Map<?,?> item))return FaultFeedback.unknown("1050");
                    var codes=item.keySet().stream().filter(k->k instanceof String s && s.matches("[1-9][0-9]{0,8}")).map(Object::toString).toList();
                    if(codes.isEmpty() || item.containsKey("code") && (!(item.get("code") instanceof Number code)
                            || codes.size()!=1 || !codes.contains(code.toString())))return FaultFeedback.unknown("1050");
                    for(String code:codes)signals.add(new FaultFeedback.Signal(Long.parseLong(code),level.equals("fatals")?"fatal":level.equals("errors")?"error":"warn"));
                }
            }
            return FaultFeedback.good(signals,"1050");
        } catch(Exception ex) {
            log.debug("AGV live fault query unavailable: {}",ex.getClass().getSimpleName());
            return FaultFeedback.unknown("1050");
        }
    }
    public SeerNavigationSession.Result navigate(String station,String source,ExecutionStop.Dispatch dispatch) {
        requireConnected();
        var result=SeerNavigationSession.send(SeerConnectionSettings.endpoint(context.application(),endpoints,true,context.timeoutMs()),station,source,dispatch);
        navigationSent=result.status().equals("unknown")?null:result.sent();
        return result;
    }

    @Override public boolean supportsPause(String operation) { return "navigate".equals(operation); }

    @Override public ExecutionPause.Result pauseExecution(ExecutionPause.Request request,ExecutionStop.Dispatch dispatch) {
        return changeNavigationPause(request,dispatch,true);
    }

    @Override public ExecutionPause.Result resumeExecution(ExecutionPause.Request request,ExecutionStop.Dispatch dispatch) {
        return changeNavigationPause(request,dispatch,false);
    }

    private ExecutionPause.Result changeNavigationPause(ExecutionPause.Request request,ExecutionStop.Dispatch dispatch,boolean pause) {
        if (!supportsPause(request.operation())) return ExecutionPause.Result.rejected("APPLICATION_PAUSE_UNSUPPORTED","protocol","当前动作不支持仙工导航暂停和恢复");
        requireConnected();
        var configured=SeerConnectionSettings.endpoint(context.application(),endpoints,false,context.timeoutMs());
        var stateEndpoint=new DeviceEndpoints.Endpoint(configured.host(),configured.port(),Math.min(configured.timeoutMs(),1000),configured.allowMissingRetCode());
        String label=pause?"暂停":"恢复";
        boolean dispatched=false;
        try (var queries=new SeerQuerySession(stateEndpoint,true)) {
            var before=readNavigationFeedback(queries);
            if (!before.matchesRoute(request.station())) return ExecutionPause.Result.rejected("AGV_NAV_CONTROL_MISMATCH","protocol","当前导航反馈与原目标不一致，无法"+label);
            if (Set.of(4,5,6).contains(before.status())) return ExecutionPause.Result.finished();
            var faults=SeerNavigationTracker.faults(before.alarms());
            if (!faults.isEmpty()) return ExecutionPause.Result.rejected(faults.getFirst(),"application","设备实时故障："+faults.getFirst());
            if (pauseReached(before,pause)) return ExecutionPause.Result.confirmed("车辆已"+label+"当前导航");
            boolean canChange=pause?Set.of(1,2,3).contains(before.status()):
                    SeerNavigationTracker.faultsKnown(before.alarms()) && before.status()==3 && before.chassisStopped();
            if (!canChange) {
                return ExecutionPause.Result.rejected("AGV_NAV_CONTROL_STATE","protocol","当前车辆反馈未满足导航"+label+"条件");
            }
            // A suspended vehicle that is still decelerating needs confirmation, not another pause frame.
            if (!pause || before.status()!=3) {
                var receipt=SeerNavigationSession.setPaused(SeerConnectionSettings.endpoint(context.application(),endpoints,true,context.timeoutMs()),pause,dispatch);
                if ("rejected".equals(receipt.status())) return ExecutionPause.Result.rejected(String.valueOf(receipt.retCode()),"application",receipt.message());
                if ("failed".equals(receipt.status())) return ExecutionPause.Result.rejected("AGV_NAV_CONTROL_CONNECTION","protocol",receipt.message());
            }
            dispatched=true;
            long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(6);
            while (System.nanoTime()<until) {
                var sample=readNavigationFeedback(queries);
                if (sample.matchesRoute(request.station())) {
                    if (Set.of(4,5,6).contains(sample.status())) return ExecutionPause.Result.finished();
                    if (pauseReached(sample,pause)) return ExecutionPause.Result.confirmed("车辆已"+label+"当前导航");
                }
                Thread.sleep(100);
            }
        } catch (SeerQuerySession.RemoteError e) {
            return new ExecutionPause.Result(dispatched?ExecutionPause.State.UNCONFIRMED:ExecutionPause.State.REJECTED,
                    String.valueOf(e.code),"application",e.getMessage());
        } catch (java.io.IOException e) {
            if (!dispatched) return ExecutionPause.Result.rejected("AGV_NAV_CONTROL_FEEDBACK","protocol","未取得确认当前导航所需的设备反馈");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return ExecutionPause.Result.unconfirmed("AGV_NAV_CONTROL_UNCONFIRMED","protocol","未确认车辆"+label+"，请查看车辆状态");
    }

    private static boolean pauseReached(SeerNavigationTracker.Feedback feedback,boolean pause) {
        return pause?feedback.status()==3 && feedback.chassisStopped():
                Set.of(1,2).contains(feedback.status()) && SeerNavigationTracker.faultsKnown(feedback.alarms())
                        && SeerNavigationTracker.faults(feedback.alarms()).isEmpty();
    }

    public static final class StationCancelConfirmationRequired extends WcsException {
        private final String signature;
        StationCancelConfirmationRequired(String station,String signature) {
            super(409,"车辆仍有前往 "+station+" 的导航，未提供原生任务编号。请确认是否取消当前导航并重新运行");
            this.signature=signature;
        }
        public String signature(){return signature;}
    }
    private SeerNavigationTracker.Feedback sampleForRestart() {
        requireConnected();
        Map<?,?> jack;
        try {jack=(Map<?,?>)session.query(1027).get("payload");}
        catch(java.io.IOException ex){throw failure("重跑前机构状态采样",ex);}
        var current=navigationPreflight();
        if(!current.consistent())throw new WcsException(409,"车辆导航在采样期间发生变化，请重新核对");
        String reason=restartInterlock(current,jack);
        if(reason!=null)throw new WcsException(409,reason);
        if(!SeerNavigationTracker.localized(current.location()))throw new WcsException(409,"车辆定位未确认（1004）");
        return current;
    }
    private String stationCancelSignature(String requestId,String station,SeerNavigationTracker.Feedback current) {
        var nav=current.navigation();
        try {
            // Only compared on the server. Exclude the device clock, which changes with each frame.
            return CryptoSupport.sha256Hex(json.writeValueAsBytes(Arrays.asList(requestId,station,current.connection(),current.status(),
                    nav.get("task_type"),nav.get("target_id"),nav.get("finished_path"),nav.get("unfinished_path"),
                    current.location().get("current_station"))));
        } catch(com.fasterxml.jackson.core.JsonProcessingException ex){throw new WcsException(409,"无法核对车辆活动导航路径");}
    }
    /** Explicit program retry only. The caller owns the device lease and durably fences the 3003 write. */
    public boolean prepareNavigationRestart(String station,String requestId,Map<String,Object> previousNavigation,
            String confirmedSignature,ExecutionStop.Dispatch cancelDispatch) {
        var current=sampleForRestart();
        if(Set.of(0,4,5,6).contains(current.status()))return false;
        String reason=SeerNavigationTracker.restartOwnerRejection(station,previousNavigation,current);
        if(reason!=null)throw new WcsException(409,reason);
        if(SeerNavigationTracker.bothUnnumbered(previousNavigation,current.navigation())) {
            String signature=stationCancelSignature(requestId,station,current);
            if(confirmedSignature!=null && !signature.equals(confirmedSignature))throw new WcsException(409,"车辆状态、路径或连接已变化，原确认已失效");
            try {Thread.sleep(200);}
            catch(InterruptedException ex){Thread.currentThread().interrupt();throw new WcsException(409,"车辆停稳核对已中断");}
            var next=sampleForRestart();
            if(Set.of(0,4,5,6).contains(next.status()))return false;
            reason=SeerNavigationTracker.restartOwnerRejection(station,previousNavigation,next);
            if(reason!=null)throw new WcsException(409,reason);
            long elapsed=next.sampledAt()-current.sampledAt();
            if(!signature.equals(stationCancelSignature(requestId,station,next)) || elapsed<=0 || elapsed>6000)
                throw new WcsException(409,"车辆状态、路径或连接在停稳核对期间发生变化");
            if(confirmedSignature==null)throw new StationCancelConfirmationRequired(station,signature);
        }
        var receipt=SeerNavigationSession.cancel(SeerConnectionSettings.endpoint(context.application(),endpoints,true,context.timeoutMs()),cancelDispatch);
        if(!"accepted".equals(receipt.status()))throw new WcsException(409,receipt.message());
        var lastReason=new java.util.concurrent.atomic.AtomicReference<String>();
        var result=ExecutionStop.confirm(()->{
            var feedback=restartIdle();
            lastReason.set(Objects.toString(feedback.evidence().get("reason"),null));
            return feedback;
        },receipt.receivedAt(),Map.of("requestId",requestId,"api",3003));
        if(!result.confirmed())throw new WcsException(409,"旧导航取消已受理，"+Objects.toString(lastReason.get(),result.message())+"，请核对车辆反馈");
        return true;
    }

    @Override public ExecutionStop.Result stopExecution(ExecutionStop.Request request) {
        if (!"navigate".equals(request.operation())) return ExecutionStop.Result.unsupported("仙工直连仅支持取消站点导航");
        var receipt=SeerNavigationSession.cancel(SeerConnectionSettings.endpoint(context.application(),endpoints,true,context.timeoutMs()));
        var evidence=Map.<String,Object>of("requestId",request.requestId(),"api",3003,"response",receipt.response());
        if (!"accepted".equals(receipt.status())) {
            return ExecutionStop.Result.failed(Objects.toString(receipt.retCode(),"AGV_STOP_UNCONFIRMED"),
                    receipt.retCode()==null?"protocol":"application",receipt.message(),evidence);
        }
        var configured=SeerConnectionSettings.endpoint(context.application(),endpoints,false,context.timeoutMs());
        var endpoint=new DeviceEndpoints.Endpoint(configured.host(),configured.port(),Math.min(configured.timeoutMs(),1000),configured.allowMissingRetCode());
        try (var queries=new SeerQuerySession(endpoint,true)) {
            return ExecutionStop.confirm(()->stoppedFeedback(queries),receipt.receivedAt(),evidence);
        }
    }

    private ExecutionIdleFeedback stoppedFeedback(SeerQuerySession queries) {
        try {
            var before=(Map<?,?>)queries.query(1020).get("payload");
            var speed=(Map<?,?>)queries.query(1005).get("payload");
            var jack=(Map<?,?>)queries.query(1027).get("payload");
            var after=(Map<?,?>)queries.query(1020).get("payload");
            int status=((Number)after.get("task_status")).intValue();
            Object target=after.get("target_id");
            boolean stopped=Set.of(0,4,5,6).contains(status) && Objects.equals(before.get("task_status"),after.get("task_status"))
                    && Objects.equals(before.get("target_id"),target) && Boolean.TRUE.equals(speed.get("is_stop"))
                    && stoppedSpeed(speed.get("vx")) && stoppedSpeed(speed.get("vy")) && stoppedSpeed(speed.get("w")) && mechanismIdle(jack);
            return new ExecutionIdleFeedback(true,stopped,System.currentTimeMillis(),Map.of("status",status,"target",Objects.toString(target,"")),
                    Map.of("navigation",after,"speed",speed,"mechanism",jack));
        } catch (java.io.IOException e) {
            throw failure("取消导航后停稳采样",e);
        }
    }

    private static boolean stoppedSpeed(Object value) {
        return value instanceof Number speed && Double.isFinite(speed.doubleValue()) && Math.abs(speed.doubleValue())<=0.001;
    }
    @SuppressWarnings("unchecked")
    public SeerNavigationTracker.Feedback navigationFeedback() {
        try {
            requireConnected();
            return readNavigationFeedback(session);
        } catch(SeerQuerySession.RemoteError ex) {throw new ProtocolException(ex.code,ex.getMessage(),ex);}
        catch(java.io.IOException ex) {doDisconnect();throw failure("导航到站状态采样",ex);}
    }
    @SuppressWarnings("unchecked")
    private static SeerNavigationTracker.Feedback readNavigationFeedback(SeerQuerySession active) throws java.io.IOException {
        var before=(Map<String,Object>)active.query(1020).get("payload");
        var generation=active.generation();
        var location=(Map<String,Object>)active.query(1004).get("payload");
        var speed=(Map<String,Object>)active.query(1005).get("payload");
        var alarms=(Map<String,Object>)active.query(1050).get("payload");
        if(com.cayleywcs.adapter.ProtocolRecovery.managed())com.cayleywcs.adapter.ProtocolRecovery.assessFatal(SeerNavigationTracker.activeSignals(alarms));
        for(String level:List.of("fatals","errors","warnings"))if(alarms.containsKey(level) && !(alarms.get(level) instanceof List<?>))
            throw new java.io.IOException("SEER alarm array invalid: "+level);
        for(String level:List.of("fatals","errors"))if(alarms.get(level) instanceof List<?> list)for(Object item:list) {
            if(!(item instanceof Map<?,?> map))
                throw new java.io.IOException("SEER alarm code format unconfirmed: "+level);
            // SRC includes code/desc/time metadata beside the numeric native-code key.
            var codes=map.keySet().stream().filter(key->key instanceof String text && text.matches("[1-9][0-9]{0,8}")).toList();
            if(codes.isEmpty() || map.containsKey("code") && (!(map.get("code") instanceof Number code)
                    || codes.size()!=1 || !codes.contains(code.toString())))
                throw new java.io.IOException("SEER alarm code format unconfirmed: "+level);
        }
        var navigation=(Map<String,Object>)active.query(1020).get("payload");
        if(!Objects.equals(generation,active.generation()))throw new java.io.IOException("导航采样期间状态连接已更换");
        return new SeerNavigationTracker.Feedback(generation,before,location,speed,alarms,navigation,System.currentTimeMillis());
    }
    private static RuntimeException failure(String operation,Throwable cause) {
        if(cause instanceof SeerQuerySession.QueryFailure query)
            return new ProtocolException(4222,"协议点位收发失败："+operation+"（API "+query.api+"："+query.description()+"）",query,query.details());
        if(cause instanceof java.io.IOException && Objects.toString(cause.getMessage(),"").startsWith("SEER alarm"))
            return new ProtocolException(4222,"协议点位收发失败："+operation+"（API 1050：告警数据格式无效）",cause,Map.of("api",1050,"reason","INVALID_ALARM","detail",cause.getMessage()));
        return ProtocolException.io(operation,cause);
    }
}
