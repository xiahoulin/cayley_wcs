package com.cayleywcs.adapter.rm;

import com.cayleywcs.adapter.*;
import com.cayleywcs.protocol.entity.ProtocolPointEntity;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.Socket;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

public class RobotManagerAdapter extends AbstractProtocolAdapter {
    public static final class RmFailure extends RuntimeException {
        public final String code,source;
        public final Map<String,Object> recovery;
        public final Map<String,Object> rmError;
        public RmFailure(String code,String source,String message){this(code,source,message,Map.of(),Map.of());}
        private RmFailure(String code,String source,String message,Map<String,Object> recovery,Map<String,Object> rmError){
            super(com.cayleywcs.common.diagnostic.Diagnostics.publicMessage(message));
            this.code=code;this.source=source;this.recovery=recovery;
            this.rmError=rmError.isEmpty()?RmErrorEvidence.from(Map.of(),code,source,message,Map.of()):rmError;
        }
    }
    // A short recovery interval can start and end between two WCS progress polls.
    // Timing is kept separate from the safe, delivery-independent RM evidence.
    private static Map<String,Object> waitingEvidence(String reason,long end,long timeoutMs){
        long deadline=System.currentTimeMillis()+TimeUnit.NANOSECONDS.toMillis(end-System.nanoTime());
        return Map.of("phase","WAITING_RECOVERY","reason",reason,"startedAt",deadline-timeoutMs,"deadlineAt",deadline);
    }
    private static RmFailure timeoutFailure(String reason,long end,long timeoutMs,boolean late,Map<String,Object> error){
        String message=late?"截止后才收到原操作反馈":reason==null?"等待 RM 原操作响应超时":"等待 RM 原操作恢复超时";
        if(reason!=null)message+="，最近等待原因："+reason;
        if(error.isEmpty())error=RmErrorEvidence.from(Map.of(),reason==null?"RM_RESPONSE_UNAVAILABLE":reason,"rm",message,Map.of());
        return new RmFailure("PROTOCOL_EXCEPTION_TIMEOUT","rm",message+"，已停止自动核对，请按原操作号确认结果",
                waitingEvidence(reason==null?"RM_RESPONSE_UNAVAILABLE":reason,end,timeoutMs),error);
    }
    private static final ObjectMapper JSON=new ObjectMapper();
    private final HttpClient http=HttpClient.newHttpClient();
    private volatile boolean recoveryV2;
    private volatile long minTimeout,maxTimeout;
    private record Route(String host,int port,String endpoint,long robot,String client){}
    private Route route(){return new Route(host,port,url,robot,context.connParam("client_id",""));}
    private void assertRoute(Route pinned){if(!pinned.equals(route()))throw new RmFailure("RM_ROUTE_CHANGED","rm","原 RM 身份或执行设备已变更，保留原操作待核对");}
    private final ConcurrentMap<String,Map<String,Object>> observations=new ConcurrentHashMap<>();
    public Map<String,Object> recoveryStatus(String requestId){return observations.getOrDefault(requestId,Map.of());}
    /** A single scoped read, bounded by the caller's remaining budget. No device control is registered. */
    public Map<String,Object> readOriginalState(String action,String requestId,long remainingMs){
        if(remainingMs<1||remainingMs>3600000)throw new RmFailure("RM_QUERY_DEADLINE","rm","原操作核对的预算已耗尽");
        Route pinned=route();
        try {
            var ref=Map.<String,Object>of("operation",action,"action_request_id",requestId);
            var view=request(pinned,"operation_status",ref,ExecutionStop.Write::send,System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(remainingMs));
            if(!requestId.equals(view.get("action_request_id"))||!action.equals(view.get("operation"))||!(view.get("robot_id") instanceof Number n)||n.longValue()!=pinned.robot())
                throw new RmFailure("RM_QUERY_MISMATCH","rm","原操作与当前反馈不匹配");
            return view;
        }catch(RmFailure e){throw e;}catch(Exception e){if(e instanceof InterruptedException)Thread.currentThread().interrupt();throw new RmFailure("RM_QUERY_UNAVAILABLE","rm","未取得原操作反馈");}
    }
    private int configured(){return context.timeoutMs();}
    private static int remaining(long deadline)throws java.net.SocketTimeoutException{
        long delta=deadline-System.nanoTime();
        if(delta<=0)throw new java.net.SocketTimeoutException("RM protocol deadline");
        return (int)Math.max(1,Math.min(Integer.MAX_VALUE,TimeUnit.NANOSECONDS.toMillis(delta)));
    }
    private volatile Socket main;private volatile String token;private String host,url;private int port;private long robot;private volatile Map<String,Object> latest=Map.of();
    @Override public String protocolType(){return "tcp";}
    @SuppressWarnings("unchecked") private static Map<String,Object> map(Object value){return value instanceof Map<?,?> m?(Map<String,Object>)m:Map.of();}
    public static void validate(Map<String,Object> p){
        if(p==null)throw new com.cayleywcs.common.exception.WcsException(4223,"请配置RM连接参数");
        for(String field:List.of("rm_ip","client_id","client_secret","robot_id"))if(p.get(field)==null||p.get(field).toString().isBlank())throw new com.cayleywcs.common.exception.WcsException(4223,"RM连接参数缺少"+field);
        String ip=p.get("rm_ip").toString().trim();
        if(!ip.matches("(?:0|[1-9][0-9]{0,2})(?:\\.(?:0|[1-9][0-9]{0,2})){3}")||Arrays.stream(ip.split("\\.")).anyMatch(part->Integer.parseInt(part)>255)||Integer.parseInt(ip.split("\\.")[0])<1||Integer.parseInt(ip.split("\\.")[0])>=224)
            throw new com.cayleywcs.common.exception.WcsException(4223,"RM平台IP须为有效的IPv4地址，不支持容器名称");
        if(!Set.of("http","https").contains(p.getOrDefault("rm_http_scheme","http")))throw new com.cayleywcs.common.exception.WcsException(4223,"RM HTTP协议须为http或https");
        number(p,"rm_http_port",20041,65535);number(p,"rm_tcp_port",20042,65535);number(p,"robot_id",0,Long.MAX_VALUE);
    }
    private static long number(Map<String,Object> p,String field,long fallback,long max){
        try{long value=new java.math.BigDecimal(p.getOrDefault(field,fallback).toString()).longValueExact();if(value>0&&value<=max)return value;}catch(RuntimeException ignored){}
        throw new com.cayleywcs.common.exception.WcsException(4223,"RM参数无效："+field);
    }
    @Override protected void doConnect(AdapterContext ctx)throws Exception{
        validate(ctx.connParams());host=ctx.connParam("rm_ip","").trim();port=(int)number(ctx.connParams(),"rm_tcp_port",20042,65535);robot=number(ctx.connParams(),"robot_id",0,Long.MAX_VALUE);latest=Map.of();
        url=ctx.connParam("rm_http_scheme","http")+"://"+host+":"+number(ctx.connParams(),"rm_http_port",20041,65535);
        long deadline=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(ctx.timeoutMs());
        var request=HttpRequest.newBuilder(URI.create(url+"/open/session/token")).timeout(Duration.ofMillis(remaining(deadline))).header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(Map.of("client_id",ctx.connParam("client_id",""),"client_secret",ctx.connParam("client_secret",""))))).build();
        var result=http.send(request,HttpResponse.BodyHandlers.ofString());var body=JSON.readValue(result.body(),Map.class);check(body);
        Object issued=map(body.get("data")).get("access_token");if(!(issued instanceof String value)||value.isBlank())throw new IOException("RM access_token missing");token=value;
        try{main=socket(remaining(deadline));auth(main,true,deadline);var info=map(exchangeUntil(main,Map.of("action","ping","robot_id",robot,"data",Map.of(),"request_id",UUID.randomUUID().toString()),ExecutionStop.Write::send,deadline).get("data"));minTimeout=info.get("min_timeout_ms") instanceof Number lo?lo.longValue():Long.MAX_VALUE;maxTimeout=info.get("max_timeout_ms") instanceof Number hi?hi.longValue():0;recoveryV2=minTimeout>0&&maxTimeout>=minTimeout&&info.get("recovery_contract") instanceof Number n&&n.intValue()>=2;}catch(Exception e){doDisconnect();throw e;}
    }
    private Socket socket(int timeout)throws IOException{var s=new Socket();try{s.connect(new InetSocketAddress(host,port),timeout);}catch(IOException e){s.close();throw e;}s.setTcpNoDelay(true);s.setSoTimeout(timeout);return s;}
    private void auth(Socket s,boolean bind)throws Exception{exchange(s,Map.of("action","auth","access_token",token,"bind_session",bind,"request_id",UUID.randomUUID().toString()));}
    private void auth(Socket s,boolean bind,long deadline)throws Exception{exchangeUntil(s,Map.of("action","auth","access_token",token,"bind_session",bind,"request_id",UUID.randomUUID().toString()),ExecutionStop.Write::send,deadline);}
    private Map<String,Object> rpc(Socket s,String action,Map<String,Object> data,String id)throws Exception{return exchange(s,Map.of("action",action,"robot_id",robot,"data",data,"request_id",id));}
    private Map<String,Object> exchange(Socket s,Map<String,Object> request)throws Exception {
        return exchange(s,request,ExecutionStop.Write::send);
    }
    private Map<String,Object> exchange(Socket s,Map<String,Object> request,ExecutionStop.Dispatch dispatch)throws Exception {
        return exchangeUntil(s,request,dispatch,System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(ProtocolTimeout.current(configured())));
    }
    private Map<String,Object> exchangeUntil(Socket s,Map<String,Object> request,ExecutionStop.Dispatch dispatch,long until)throws Exception {
        if(s==null)throw new EOFException("RM not connected");
        byte[] frame=(JSON.writeValueAsString(request)+"\n").getBytes(StandardCharsets.UTF_8);
        s.setSoTimeout(remaining(until));dispatch.send(()->s.getOutputStream().write(frame));
        var bytes=new ByteArrayOutputStream();
        var input=new BufferedInputStream(s.getInputStream());int c;int count=0;
        while(true){
            if((count++ & 127)==0||input.available()==0)s.setSoTimeout(remaining(until));
            c=input.read();if(c<0||c=='\n')break;
            if(bytes.size()>=1048576)throw new IOException("RM response too large");bytes.write(c);
        }
        if(c<0)throw new EOFException("RM closed");remaining(until);
        var body=JSON.readValue(bytes.toByteArray(),Map.class);
        if("RM_UNAUTHORIZED".equals(body.get("code")))check(body);
        if(!Objects.equals(request.get("request_id"),body.get("request_id")))throw new IOException("RM request_id mismatch");
        check(body);
        return body;
    }
    private static void check(Map<String,Object> b){
        if("0".equals(String.valueOf(b.get("code"))))return;
        var error=RmErrorEvidence.from(b,Objects.toString(b.get("code"),"RM_INVALID_RESPONSE"),
                Objects.toString(b.get("source"),"rm"),Objects.toString(b.get("message"),"RM调用失败"),Map.of());
        throw new RmFailure(error.get("code").toString(),error.get("source").toString(),
                Objects.toString(error.get("message"),"RM调用失败"),Map.of(),error);
    }
    @Override public boolean heartbeat(){try{synchronized(this){rpc(main,"ping",Map.of(),UUID.randomUUID().toString());refreshDeviceStatus();}return true;}catch(Exception e){markDisconnected();return false;}}
    @Override protected void doDisconnect(){Socket s=main;main=null;if(s!=null)try{s.close();}catch(IOException ignored){}token=null;recoveryV2=false;latest=Map.of();}
    /** RM owns physical collection; cached device status cannot invalidate the platform session. */
    @Override public Map<String,Object> readAll(List<ProtocolPointEntity> points){
        requireConnected();
        try{synchronized(this){refreshDeviceStatus();}}
        catch(RmFailure e){markDisconnected();throw e;}
        catch(Exception e){markDisconnected();throw new ProtocolException(4222,"RM平台通信失败："+e.getClass().getSimpleName());}
        return values(points);
    }
    private void refreshDeviceStatus()throws Exception{
        try{latest=map(rpc(main,"status",Map.of(),UUID.randomUUID().toString()).get("data"));}
        catch(RmFailure e){if("RM_UNAUTHORIZED".equals(e.code))throw e;latest=Map.of("communication","UNAVAILABLE","error",e.getMessage(),"error_code",e.code,"error_source",e.source,"rmError",e.rmError,"points",Map.of());}
    }
    private boolean deviceOnline(){return "CONNECTED".equals(latest.get("communication"));}
    public Map<String,Object> readDevice(List<ProtocolPointEntity> points){
        var values=readAll(points);
        if(!deviceOnline()){
            String code=Objects.toString(latest.get("error_code"),"");
            if(code.isBlank()||"0".equals(code))code="RM_DEVICE_OFFLINE";
            String source=Objects.toString(latest.get("error_source"),"rm");
            String message=Objects.toString(latest.get("error"),"暂无有效反馈");
            var error=map(latest.get("rmError"));
            if(error.isEmpty())error=RmErrorEvidence.from(latest,code,source,message,Map.of());
            throw new RmFailure(code,source,"目标机器人未在线："+message,Map.of(),error);
        }
        return values;
    }
    @Override public Map<String,Object> deviceConnection(){return Map.of("robotId",robot,"state",isConnected()?Objects.toString(latest.get("communication"),"UNKNOWN"):"UNKNOWN","code",Objects.toString(latest.get("error_code"),""),"message",Objects.toString(latest.get("error"),""),"observedAt",latest.get("observed_at") instanceof Number n?n.longValue():0L);}
    private Map<String,Object> values(List<ProtocolPointEntity> points){var fields=new LinkedHashMap<String,Object>();if(deviceOnline())for(Object p:map(latest.get("points")).values()){var v=map(p);if("GOOD".equals(v.get("quality")))fields.put(String.valueOf(v.get("field")),v.get("value"));}
        fields.put("rm_operation_state",deviceOnline()?latest.getOrDefault("operation","UNKNOWN"):"UNKNOWN");if(deviceOnline())fields.put("rm_faults",Map.of("items",latest.getOrDefault("faults",List.of())));
        if(deviceOnline())for(var raw:Map.of("seer_location","loc_","seer_speed","speed_","seer_navigation","nav_").entrySet()){var payload=new LinkedHashMap<String,Object>();fields.forEach((k,v)->{if(k.startsWith(raw.getValue()))payload.put(k.substring(raw.getValue().length()),v);});payload.put("ret_code",0);int api=raw.getValue().equals("loc_")?1004:raw.getValue().equals("speed_")?1005:1020;try{fields.put(raw.getKey(),JSON.writeValueAsString(Map.of("api",api,"payload",payload,"receivedAt",java.time.Instant.ofEpochMilli(((Number)latest.getOrDefault("observed_at",0)).longValue()).toString())));}catch(Exception e){throw new IllegalStateException(e);}}
        var out=new LinkedHashMap<String,Object>();for(var point:points)if("response".equals(point.getDirection()))out.put(point.getField_name(),fields.get(point.getField_name()));return out;
    }
    public CompletableFuture<Map<String,Object>> execute(String action,Map<String,Object> inputs,String requestId,long timeoutMs) {
        return execute(action,inputs,requestId,timeoutMs,new ExecutionStop.Scope());
    }
    public CompletableFuture<Map<String,Object>> execute(String action,Map<String,Object> inputs,String requestId,long timeoutMs,ExecutionStop.Scope stop) {
        return executeTracked(action,inputs,requestId,timeoutMs,stop).thenApply(ActionResult::response);
    }
    /** Metadata stays outside the point contract, including when completion races the last progress poll. */
    public record ActionResult(Map<String,Object> response,Integer attempt){}
    public CompletableFuture<ActionResult> executeTracked(String action,Map<String,Object> inputs,String requestId,long timeoutMs,ExecutionStop.Scope stop) {
        return follow(action,inputs,requestId,timeoutMs,stop,true,null);
    }
    /** After a process interruption only the original operation may be queried. Never prepare or grant a send. */
    public CompletableFuture<Map<String,Object>> observeOriginal(String action,Map<String,Object> inputs,String requestId,long remainingMs,ExecutionStop.Scope stop) {
        return observeOriginal(action,inputs,requestId,remainingMs,stop,null).thenApply(ActionResult::response);
    }
    public CompletableFuture<ActionResult> observeOriginal(String action,Map<String,Object> inputs,String requestId,long remainingMs,ExecutionStop.Scope stop,Integer previousAttempt) {
        return follow(action,inputs,requestId,remainingMs,stop,false,previousAttempt);
    }
    private static boolean navigationComplete(Object target,Map<String,Object> operation,Map<String,Object> result,boolean previouslySent){
        if(!(target instanceof String station)||station.isBlank()||!station.equals(result.get("target_id"))
                ||!Boolean.TRUE.equals(result.get("arrived"))||!station.equals(result.get("current_station"))
                ||!Boolean.TRUE.equals(result.get("is_stop"))||!Integer.valueOf(0).equals(result.getOrDefault("ret_code",0))
                ||!Objects.toString(result.get("err_msg"),"").isBlank()||Boolean.TRUE.equals(operation.get("cancelled")))return false;
        boolean unsent=Boolean.FALSE.equals(operation.get("sent"));
        boolean alreadyThere=Boolean.TRUE.equals(result.get("already_at_target"));
        Object status=result.get("task_status");
        if(unsent||alreadyThere)return unsent&&alreadyThere&&!previouslySent&&(Integer.valueOf(0).equals(status)||Integer.valueOf(4).equals(status));
        // Older RM versions may omit the sent flag on an ordinary confirmed arrival.
        return Integer.valueOf(4).equals(status)&&(Boolean.TRUE.equals(operation.get("sent"))
                ||!operation.containsKey("attempt")&&!operation.containsKey("sent"));
    }
    private CompletableFuture<ActionResult> follow(String action,Map<String,Object> inputs,String requestId,long timeoutMs,ExecutionStop.Scope stop,boolean mayPrepare,Integer previousAttempt) {
        var future=new CompletableFuture<ActionResult>();
        if(!recoveryV2)return CompletableFuture.failedFuture(new RmFailure("RM_CONTRACT_UNSUPPORTED","rm","RM 未协商恢复合同 2；已禁止写入"));
        if(timeoutMs<1||mayPrepare&&(timeoutMs<minTimeout||timeoutMs>maxTimeout))return CompletableFuture.failedFuture(new RmFailure("RM_TIMEOUT_UNSUPPORTED","rm","本步超时超出 RM 已声明的支持范围，未下发"));
        Route pinned=route();if(mayPrepare)stop.onStop(()->stopExecution(new ExecutionStop.Request(action,requestId),pinned,timeoutMs));
        Thread.ofVirtual().name("rm-action-"+requestId).start(()->{
            long budget=TimeUnit.MILLISECONDS.toNanos(timeoutMs),end=mayPrepare?Long.MAX_VALUE:System.nanoTime()+budget;
            var progress=new RmActionProgress(action,requestId,pinned.robot(),previousAttempt);
            boolean prepared=!mayPrepare;String waitingReason=null;
            Map<String,Object> lastError=Map.of();
            var ref=new LinkedHashMap<String,Object>();ref.put("operation",action);ref.put("action_request_id",requestId);
            try{
                while(true){
                    stop.checkpoint();long start=System.nanoTime();
                    if(start>=end)throw timeoutFailure(waitingReason,end,timeoutMs,false,lastError);
                    long wire=Math.min(end,start+budget);
                    boolean terminal=false;
                    try{
                        String verb=prepared?"operation_status":"prepare_action";
                        var data=new LinkedHashMap<>(ref);
                        if(!prepared){
                            var original=new LinkedHashMap<>(inputs);original.put("timeout_ms",timeoutMs);
                            data.put("inputs",original);prepared=true;
                        }
                        var result=request(pinned,verb,data,verb.equals("prepare_action")?stop::dispatch:ExecutionStop.Write::send,wire);
                        progress.accept(result);
                        String phase=Objects.toString(result.get("phase"),"UNKNOWN");long observed=System.nanoTime();
                        if(observed>=end){
                            if(Set.of("WAITING_RECOVERY","FAILED","UNCERTAIN","CANCELLED","STOPPING_FATAL").contains(phase)){
                                lastError=RmErrorEvidence.from(result,Objects.toString(result.get("reason"),"RM_ACTION_UNCONFIRMED"),
                                        Objects.toString(result.get("source"),"rm"),Objects.toString(result.get("message"),""),lastError);
                                waitingReason=Objects.toString(lastError.get("original_code"),lastError.get("code").toString());
                            }
                            throw timeoutFailure(waitingReason,end,timeoutMs,true,lastError);
                        }
                        if("WAITING_RECOVERY".equals(phase)){
                            waitingReason=result.get("reason") instanceof String code && code.matches("[A-Za-z0-9_.-]{1,96}")?code:"RM_RECOVERY_REASON_UNKNOWN";
                            lastError=RmErrorEvidence.from(result,waitingReason,Objects.toString(result.get("source"),"rm"),
                                    Objects.toString(result.get("message"),""),Map.of());
                        }
                        var view=new LinkedHashMap<String,Object>();
                        for(String field:List.of("phase","sent","remaining_ms","timeout_ms","action_request_id"))
                            if(result.get(field)!=null)view.put(field,result.get(field));
                        if("WAITING_RECOVERY".equals(phase)){
                            view.put("reason",waitingReason);
                            view.put("rmError",lastError);
                        }
                        switch(phase){
                            case "SUCCEEDED" -> {
                                var res=map(result.get("result"));
                                if(action.equals("navigate")&&!navigationComplete(inputs.get("station"),result,res,progress.sent())
                                        ||action.equals("lift")&&!Boolean.TRUE.equals(res.get("reached")))
                                    throw new RmFailure("RM_INVALID_RESULT","rm","缺少原动作完成证据");
                                stop.checkpoint();
                                future.complete(new ActionResult(RmProtocolCatalog.actionResponse(action,res),progress.attempt()));return;
                            }
                            case "FAILED","UNCERTAIN","CANCELLED","STOPPING_FATAL" -> {
                                terminal=true;
                                String code=Objects.toString(result.get("reason"),"RM_ACTION_UNCONFIRMED");
                                String source=Objects.toString(result.get("source"),"rm");
                                String message=Objects.toString(result.get("message"),"原动作须核对");
                                var error=RmErrorEvidence.from(result,code,source,message,lastError);
                                String original=Objects.toString(error.get("original_code"),waitingReason);
                                if(original==null||"CANCELLED".equals(phase))throw new RmFailure(code,source,message,Map.of(),error);
                                long until=end==Long.MAX_VALUE?observed:end;
                                throw new RmFailure(code,source,message+"，最近等待原因："+original,
                                        waitingEvidence(original,until,timeoutMs),error);
                            }
                            case "WAITING_RECOVERY" -> {
                                if(!(result.get("remaining_ms") instanceof Number left))throw new RmFailure("RM_RECOVERY_WINDOW_MISSING","rm","RM 等待状态未提供剩余时间 remaining_ms");
                                end=Math.min(end,start+TimeUnit.MILLISECONDS.toNanos(Math.min(timeoutMs,Math.max(0,left.longValue()))));
                            }
                            case "WAITING_AUTHORIZATION" -> {
                                if(mayPrepare){
                                    var approval=new LinkedHashMap<>(ref);approval.put("permit",progress.claimPermit(result));
                                    var ack=request(pinned,"authorize_send",approval,stop::dispatch,wire);
                                    // A fast RM may already report sent=true or a newer attempt in this reply.
                                    if(!ack.isEmpty())progress.accept(ack);
                                }
                            }
                            case "IN_PROGRESS" -> {
                                if(!Boolean.TRUE.equals(result.get("sent")))throw new RmFailure("RM_SEND_STATE_UNKNOWN","rm","RM 报告执行中但未确认指令已发送");
                                waitingReason=null;lastError=Map.of();
                                if(mayPrepare)end=Long.MAX_VALUE;
                            }
                            case "ADMITTED","AUTHORIZED" -> { }
                            default -> throw new RmFailure("RM_PHASE_UNKNOWN","rm","RM 返回的操作阶段缺失或无法识别");
                        }
                        if(end==Long.MAX_VALUE||"WAITING_RECOVERY".equals(phase))
                            observations.put(requestId,progress.withAttempt(Map.copyOf(view)));
                    }catch(RmFailure e){
                        if(terminal||!Set.of("RM_ACTION_NOT_FOUND","RM_UNAUTHORIZED","RM_SESSION_CHANGED","RM_PERMIT_STALE","RM_STANDBY",
                                "RM_QUERY_MISMATCH","RM_NAV_ATTEMPT_MISMATCH","RM_RECOVERY_WINDOW_MISSING","RM_PERMIT_MISSING","RM_SEND_STATE_UNKNOWN","RM_PHASE_UNKNOWN").contains(e.code))throw e;
                        if(!e.code.equals(waitingReason)){
                            lastError=lastError.isEmpty()?e.rmError:RmErrorEvidence.from(Map.of(),e.code,e.source,e.getMessage(),lastError);
                            waitingReason=e.code;
                        }
                        end=Math.min(end,start+budget);
                    }catch(IOException e){end=Math.min(end,start+budget);}
                    long now=System.nanoTime();
                    if(now>=end)continue;
                    var latestStatus=observations.getOrDefault(requestId,Map.of());
                    if(end!=Long.MAX_VALUE&&(!"WAITING_RECOVERY".equals(latestStatus.get("phase"))||!Objects.equals(lastError,latestStatus.get("rmError"))
                            ||!Objects.equals(progress.attempt(),latestStatus.get("attempt")))){
                        observations.put(requestId,progress.withAttempt(Map.of("phase","WAITING_RECOVERY","reason",waitingReason==null?"RM_RESPONSE_UNAVAILABLE":waitingReason,
                                "rmError",lastError,"action_request_id",requestId,"remaining_ms",TimeUnit.NANOSECONDS.toMillis(end-now),"timeout_ms",timeoutMs)));
                    }
                    Thread.sleep(Math.max(1,Math.min(150,Math.min(timeoutMs/8,TimeUnit.NANOSECONDS.toMillis(end-now)))));
                }
            }catch(Exception e){
                if(e instanceof InterruptedException)Thread.currentThread().interrupt();
                var businessFailure=e instanceof RmFailure||e instanceof CancellationException?e:new RmFailure("RM_WIRE_UNKNOWN","rm",progress.permitAttempted()?"原动作可能已发，须核对":"首次下发未获确认");
                if(businessFailure instanceof RmFailure f&&progress.attempt()!=null)
                    businessFailure=new RmFailure(f.code,f.source,f.getMessage(),progress.withAttempt(f.recovery),f.rmError);
                if(mayPrepare&&e instanceof RmFailure f&&"PROTOCOL_EXCEPTION_TIMEOUT".equals(f.code)&&prepared){
                    // The WCS business result becomes available at the deadline. Slow or lost physical
                    // confirmation cannot postpone it or release the reservation on this original operation.
                    future.whenCompleteAsync((ignored,cause)->stopExecution(new ExecutionStop.Request(action,requestId),pinned,timeoutMs),
                            command->Thread.ofVirtual().name("rm-timeout-stop").start(command));
                }
                future.completeExceptionally(businessFailure);
            }finally{observations.remove(requestId);}
        });
        return future;
    }

    private Map<String,Object> request(Route pinned,String verb,Map<String,Object> data,ExecutionStop.Dispatch dispatch,long deadline)throws Exception{
        // Capture the current authenticated application. Reconnection may rotate its token.
        assertRoute(pinned);String session=token;if(session==null)throw new EOFException("RM session disconnected");
        try(var s=socket(remaining(deadline))){
            assertSession(session);auth(s,false,deadline);
            assertRoute(pinned);var frame=Map.<String,Object>of("action",verb,"robot_id",pinned.robot(),"request_id",UUID.randomUUID().toString(),"data",data);
            return map(exchangeUntil(s,frame,dispatch,deadline).get("data"));
        }
    }
    @Override public boolean supportsPause(String operation) { return "navigate".equals(operation); }

    @Override public ExecutionPause.Result pauseExecution(ExecutionPause.Request request,ExecutionStop.Dispatch dispatch) {
        return changePause(request,dispatch,"pause");
    }

    @Override public ExecutionPause.Result resumeExecution(ExecutionPause.Request request,ExecutionStop.Dispatch dispatch) {
        return changePause(request,dispatch,"resume");
    }

    private ExecutionPause.Result changePause(ExecutionPause.Request request,ExecutionStop.Dispatch dispatch,String action) {
        if (!supportsPause(request.operation())) return ExecutionPause.Result.rejected("RM_PAUSE_UNSUPPORTED","protocol","当前动作不支持RM导航暂停和恢复");
        String currentToken=token;
        var data=Map.<String,Object>of("action_request_id",request.requestId(),"operation",request.operation());
        var envelope=Map.<String,Object>of("action",action,"robot_id",robot,"data",data,"request_id",UUID.randomUUID().toString());
        long duration=observations.getOrDefault(request.requestId(),Map.of()).get("timeout_ms") instanceof Number n?n.longValue():configured();
        long until=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(duration);
        try (var socket=socket(remaining(until))) {
            assertSession(currentToken);
            auth(socket,false,until);
            remaining(until);
            while (true) {
                try {
                    var result=map(exchangeUntil(socket,envelope,dispatch,until).get("data"));
                    var state=ExecutionPause.State.valueOf(Objects.toString(result.get("state"),"UNCONFIRMED"));
                    return new ExecutionPause.Result(state,Objects.toString(result.get("code"),"0"),
                            Objects.toString(result.get("source"),"rm"),Objects.toString(result.get("message"),"RM未提供导航控制结果"));
                } catch (RmFailure e) {
                    if (!Set.of("RM_ACTION_NOT_FOUND","RM_ACTION_NOT_READY").contains(e.code) || System.nanoTime()>=until) throw e;
                    Thread.sleep(80);
                }
            }
        } catch (CancellationException e) {
            throw e;
        } catch (RmFailure e) {
            return "RM_NAV_CONTROL_PENDING".equals(e.code)?ExecutionPause.Result.unconfirmed(e.code,e.source,e.getMessage()):
                    ExecutionPause.Result.rejected(e.code,e.source,e.getMessage());
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            return ExecutionPause.Result.unconfirmed("RM_NAV_CONTROL_UNCONFIRMED","rm","未取得RM导航控制结果");
        }
    }

    @Override public ExecutionStop.Result stopExecution(ExecutionStop.Request request) {
        var current=observations.getOrDefault(request.requestId(),Map.of());
        return stopExecution(request,route(),current.get("timeout_ms") instanceof Number n?n.longValue():configured());
    }

    private ExecutionStop.Result stopExecution(ExecutionStop.Request request,Route pinned,long timeoutMs) {
        var data=Map.<String,Object>of("action_request_id",request.requestId(),"operation",request.operation());
        try {
            assertRoute(pinned);String session=token;assertSession(session);
            var envelope=Map.of("action","stop_action","request_id",UUID.randomUUID().toString(),"robot_id",pinned.robot(),"data",data);
            var req=HttpRequest.newBuilder(URI.create(pinned.endpoint()+"/open/request")).timeout(Duration.ofMillis(timeoutMs))
                .header("Content-Type","application/json").header("Authorization","Bearer "+session)
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(envelope))).build();
            // Independent from the TCP accept slot, heartbeat lock and active motion socket.
            var reply=http.send(req,HttpResponse.BodyHandlers.ofString());
            var response=JSON.readValue(reply.body(),Map.class);check(response);
            if(!Objects.equals(envelope.get("request_id"),response.get("request_id")))throw new IOException("RM stop response mismatch");
            var result=map(response.get("data"));
            if(!Boolean.TRUE.equals(result.get("confirmed")))throw new RmFailure("RM_STOP_UNCONFIRMED","rm","RM未确认机器人停止");
            return ExecutionStop.Result.stopped("RM已确认本次停止处置",result);
        } catch (RmFailure e) {
            return ExecutionStop.Result.failed(e.code,e.source,e.getMessage(),Map.of("operation",request.operation(),
                    "action_request_id",request.requestId(),"rmError",e.rmError));
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            return ExecutionStop.Result.failed("RM_STOP_UNCONFIRMED","rm","未取得RM停止结果",data);
        }
    }

    private void assertSession(String expected) {
        if (expected==null || !Objects.equals(expected,token)) throw new RmFailure("RM_SESSION_CHANGED","rm","RM连接已更换");
    }
    @Override public Object read(ProtocolPointEntity p){return values(List.of(p)).get(p.getField_name());}
    @Override public void write(ProtocolPointEntity p,Object v){throw new ProtocolException(4223,"RM动作通过独立任务协议执行");}
    @Override public CollectionContract.Capability collectionCapability(AdapterContext def){if(!RmProtocolCatalog.operation(def.points()).equals("collect"))return CollectionContract.Capability.unsupported("导航/顶升为动作，不进入周期采集");return new CollectionContract.Capability(true,"",List.of("POLL"),def.points().stream().filter(p->"response".equals(p.getDirection())).toList(),true);}
    @Override public CollectionContract.Sample collect(CollectionContract.Operation op){var values=readAll(op.points());var times=new LinkedHashMap<String,Long>();var qualities=new LinkedHashMap<String,String>();for(var p:op.points()){times.put(p.getField_name(),((Number)latest.getOrDefault("observed_at",0L)).longValue());qualities.put(p.getField_name(),!deviceOnline()?"BAD":values.get(p.getField_name())==null?"UNKNOWN":"GOOD");}return new CollectionContract.Sample(values,times,readFaults(values),qualities);}
    @Override public FaultFeedback readFaults(Map<String,Object> feedback){
        if(!deviceOnline()||!(latest.get("faults") instanceof List<?> list))return FaultFeedback.unknown("RM");
        boolean complete=!Boolean.FALSE.equals(latest.get("faults_known"));var signals=new ArrayList<FaultFeedback.Signal>();
        for(Object x:list){
            var m=map(x);try{
                String level=Objects.toString(m.get("configured_level"),"warnings".equals(m.get("level"))?"warn":"error");
                if("fatals".equals(m.get("level")))level="fatal";
                signals.add(new FaultFeedback.Signal(Long.parseLong(m.get("code").toString()),level));
            }catch(RuntimeException malformed){complete=false;}
        }
        return new FaultFeedback(true,complete?"GOOD":"UNKNOWN",signals,latest.get("observed_at") instanceof Number n?n.longValue():null,"RM");
    }
    @Override public ExecutionIdleFeedback executionIdle(){
        readAll(context.points());var fields=new LinkedHashMap<String,Object>();
        for(Object item:map(latest.get("points")).values()){var p=map(item);if("GOOD".equals(p.get("quality")))fields.put(Objects.toString(p.get("field")),p.get("value"));}
        var faults=readFaults(Map.of());boolean idle=deviceOnline()&&"IDLE".equals(latest.get("operation"))&&faults.valid()
                && faults.signals().stream().noneMatch(s->!"info".equals(s.severity()))
                && Boolean.TRUE.equals(fields.get("speed_is_stop"))&&zero(fields.get("speed_vx"))&&zero(fields.get("speed_vy"))&&zero(fields.get("speed_w"))&&zero(fields.get("jack_jack_speed"))&&fields.get("jack_jack_error_code") instanceof Number code&&code.doubleValue()==0&&Boolean.FALSE.equals(fields.get("jack_jack_emc"));
        var state=Map.<String,Object>of("operation",Objects.toString(latest.get("operation"),"UNKNOWN"),"station",Objects.toString(fields.get("loc_current_station"),""),"faults",faults.signals());
        long observed=latest.get("observed_at") instanceof Number n?n.longValue():0;
        return new ExecutionIdleFeedback(true,idle,observed,state,Map.of("robotId",robot,"observedAt",observed,"state",state));
    }
    private static boolean zero(Object value){return value instanceof Number n&&Double.isFinite(n.doubleValue())&&Math.abs(n.doubleValue())<=0.0001;}
}
