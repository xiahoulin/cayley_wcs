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
    public static final class RmFailure extends RuntimeException {public final String code,source;public RmFailure(String code,String source,String message){super(message);this.code=code;this.source=source;}}
    private static final ObjectMapper JSON=new ObjectMapper();
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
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
        var request=HttpRequest.newBuilder(URI.create(url+"/open/session/token")).timeout(Duration.ofSeconds(5)).header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(Map.of("client_id",ctx.connParam("client_id",""),"client_secret",ctx.connParam("client_secret",""))))).build();
        var result=http.send(request,HttpResponse.BodyHandlers.ofString());var body=JSON.readValue(result.body(),Map.class);check(body);
        Object issued=map(body.get("data")).get("access_token");if(!(issued instanceof String value)||value.isBlank())throw new IOException("RM access_token missing");token=value;
        try{main=socket(5000);auth(main,true);rpc(main,"ping",Map.of(),UUID.randomUUID().toString());}catch(Exception e){doDisconnect();throw e;}
    }
    private Socket socket(int timeout)throws IOException{var s=new Socket();s.connect(new InetSocketAddress(host,port),3000);s.setTcpNoDelay(true);s.setSoTimeout(timeout);return s;}
    private void auth(Socket s,boolean bind)throws Exception{exchange(s,Map.of("action","auth","access_token",token,"bind_session",bind,"request_id",UUID.randomUUID().toString()));}
    private Map<String,Object> rpc(Socket s,String action,Map<String,Object> data,String id)throws Exception{return exchange(s,Map.of("action",action,"robot_id",robot,"data",data,"request_id",id));}
    private Map<String,Object> exchange(Socket s,Map<String,Object> request)throws Exception {
        return exchange(s,request,ExecutionStop.Write::send);
    }
    private Map<String,Object> exchange(Socket s,Map<String,Object> request,ExecutionStop.Dispatch dispatch)throws Exception {
        return exchange(s,request,dispatch,null,0);
    }
    private Map<String,Object> exchange(Socket s,Map<String,Object> request,ExecutionStop.Dispatch dispatch,ExecutionStop.Scope clock,long timeoutMs)throws Exception {
        if (s==null) throw new EOFException("RM not connected");
        byte[] frame=(JSON.writeValueAsString(request)+"\n").getBytes(StandardCharsets.UTF_8);
        dispatch.send(()->s.getOutputStream().write(frame));
        var bytes=new ByteArrayOutputStream();
        var input=s.getInputStream();
        long deadline=clock==null?0:clock.activeTime()+TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        int c;
        while (true) {
            if (clock!=null && clock.activeTime()>=deadline) throw new java.net.SocketTimeoutException("RM active response timeout");
            try { c=input.read(); }
            catch (java.net.SocketTimeoutException e) {
                if (clock==null) throw e;
                continue;
            }
            if (c<0 || c=='\n') break;
            if (bytes.size()>1048576) throw new IOException("RM response too large");
            bytes.write(c);
        }
        if (c<0) throw new EOFException("RM closed");
        var body=JSON.readValue(bytes.toByteArray(),Map.class);
        if ("RM_UNAUTHORIZED".equals(body.get("code"))) check(body);
        if (!Objects.equals(request.get("request_id"),body.get("request_id"))) throw new IOException("RM request_id mismatch");
        check(body);
        return body;
    }
    private static void check(Map<String,Object> b){if(!"0".equals(String.valueOf(b.get("code"))))throw new RmFailure(Objects.toString(b.get("code"),"RM_INVALID_RESPONSE"),Objects.toString(b.get("source"),"rm"),Objects.toString(b.get("message"),"RM调用失败"));}
    @Override public boolean heartbeat(){try{synchronized(this){rpc(main,"ping",Map.of(),UUID.randomUUID().toString());refreshDeviceStatus();}return true;}catch(Exception e){markDisconnected();return false;}}
    @Override protected void doDisconnect(){Socket s=main;main=null;if(s!=null)try{s.close();}catch(IOException ignored){}token=null;latest=Map.of();}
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
        catch(RmFailure e){if("RM_UNAUTHORIZED".equals(e.code))throw e;latest=Map.of("communication","UNAVAILABLE","error",e.getMessage(),"error_code",e.code,"points",Map.of());}
    }
    private boolean deviceOnline(){return "CONNECTED".equals(latest.get("communication"));}
    public Map<String,Object> readDevice(List<ProtocolPointEntity> points){
        var values=readAll(points);
        if(!deviceOnline())throw new RmFailure("RM_DEVICE_OFFLINE","rm","目标机器人未在线："+Objects.toString(latest.get("error"),"暂无有效反馈"));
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
        var future=new CompletableFuture<Map<String,Object>>();
        String currentToken=token;
        stop.onStop(()->stopExecution(new ExecutionStop.Request(action,requestId),currentToken));
        Thread.ofVirtual().name("rm-action").start(()->{
            try (var s=socket(5000)) {
                assertSession(currentToken);
                auth(s,false);
                var data=new LinkedHashMap<>(inputs);
                data.put("timeout_ms",timeoutMs);
                s.setSoTimeout(1000);
                var envelope=exchange(s,Map.of("action",action,"robot_id",robot,"data",data,"request_id",requestId),stop::dispatch,stop,timeoutMs+20000);
                future.complete(RmProtocolCatalog.actionResponse(action,map(map(envelope.get("data")).get("result"))));
            } catch (Exception e) {
                future.completeExceptionally(e instanceof RmFailure || e instanceof CancellationException?e:
                        new RmFailure("RM_WIRE_UNKNOWN","rm","RM动作连接中断，禁止自动重发"));
            }
        });
        return future;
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
        try (var socket=socket(25000)) {
            assertSession(currentToken);
            auth(socket,false);
            long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
            while (true) {
                try {
                    var result=map(exchange(socket,envelope,dispatch).get("data"));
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
        return stopExecution(request,token);
    }

    private ExecutionStop.Result stopExecution(ExecutionStop.Request request,String actionToken) {
        var data=Map.<String,Object>of("action_request_id",request.requestId(),"operation",request.operation());
        String id=UUID.randomUUID().toString();
        try (var s=socket(18000)) {
            assertSession(actionToken);
            auth(s,false);
            long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);
            while (true) {
                try {
                    var result=map(rpc(s,"stop",data,id).get("data"));
                    if (!Boolean.TRUE.equals(result.get("confirmed"))) throw new RmFailure("RM_STOP_UNCONFIRMED","rm","RM未确认机器人已停止");
                    return ExecutionStop.Result.stopped("RM已确认机器人停止",result);
                } catch (RmFailure e) {
                    // A second TCP connection can reach RM before the original request is registered.
                    if (!"RM_ACTION_NOT_FOUND".equals(e.code) || System.nanoTime()>=until) throw e;
                    Thread.sleep(50);
                }
            }
        } catch (RmFailure e) {
            return ExecutionStop.Result.failed(e.code,e.source,e.getMessage(),data);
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
    @Override public FaultFeedback readFaults(Map<String,Object> feedback){if(!deviceOnline()||Boolean.FALSE.equals(latest.get("faults_known"))||!(latest.get("faults") instanceof List<?> list))return FaultFeedback.unknown("RM");var signals=new ArrayList<FaultFeedback.Signal>();for(Object x:list){var m=map(x);try{signals.add(new FaultFeedback.Signal(Long.parseLong(m.get("code").toString()),"fatals".equals(m.get("level"))?"fatal":"warnings".equals(m.get("level"))?"warn":"error"));}catch(Exception e){return FaultFeedback.unknown("RM");}}return FaultFeedback.good(signals,"RM");}
    @Override public ExecutionIdleFeedback executionIdle(){
        readAll(context.points());var fields=new LinkedHashMap<String,Object>();
        for(Object item:map(latest.get("points")).values()){var p=map(item);if("GOOD".equals(p.get("quality")))fields.put(Objects.toString(p.get("field")),p.get("value"));}
        var faults=readFaults(Map.of());boolean idle=deviceOnline()&&"IDLE".equals(latest.get("operation"))&&faults.valid()
                && faults.signals().stream().noneMatch(s->!"warn".equals(s.severity())&&!"info".equals(s.severity()))
                && Boolean.TRUE.equals(fields.get("speed_is_stop"))&&zero(fields.get("speed_vx"))&&zero(fields.get("speed_vy"))&&zero(fields.get("speed_w"))&&zero(fields.get("jack_jack_speed"))&&fields.get("jack_jack_error_code") instanceof Number code&&code.doubleValue()==0&&Boolean.FALSE.equals(fields.get("jack_jack_emc"));
        var state=Map.<String,Object>of("operation",Objects.toString(latest.get("operation"),"UNKNOWN"),"station",Objects.toString(fields.get("loc_current_station"),""),"faults",faults.signals());
        long observed=latest.get("observed_at") instanceof Number n?n.longValue():0;
        return new ExecutionIdleFeedback(true,idle,observed,state,Map.of("robotId",robot,"observedAt",observed,"state",state));
    }
    private static boolean zero(Object value){return value instanceof Number n&&Double.isFinite(n.doubleValue())&&Math.abs(n.doubleValue())<=0.0001;}
}
