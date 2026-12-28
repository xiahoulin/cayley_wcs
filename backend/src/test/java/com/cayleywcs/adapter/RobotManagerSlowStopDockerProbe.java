package com.cayleywcs.adapter;

import com.cayleywcs.adapter.rm.RobotManagerAdapter;
import com.cayleywcs.adapter.rm.RmProtocolCatalog;
import com.cayleywcs.application.entity.ApplicationEntity;
import com.cayleywcs.protocol.contract.PointContractValidator;
import com.cayleywcs.protocol.entity.ProtocolEntity;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Isolated timing fixture. The slow physical-stop response is held by a latch, never by the real device. */
public final class RobotManagerSlowStopDockerProbe {
    private static final ObjectMapper JSON=new ObjectMapper();
    static Map<String,Object> ok(Object id,Object data){return Map.of("code","0","request_id",id,"data",data);}
    static void answer(HttpExchange ex,Object body)throws IOException{
        byte[] bytes=JSON.writeValueAsBytes(body);ex.sendResponseHeaders(200,bytes.length);
        try(var out=ex.getResponseBody()){out.write(bytes);}
    }
    static void expectTimeout(CompletableFuture<?> f,String reason)throws Exception{
        try{f.get(3,TimeUnit.SECONDS);throw new AssertionError("expected timeout");}
        catch(ExecutionException e){
            if(!(e.getCause() instanceof RobotManagerAdapter.RmFailure r)||!"PROTOCOL_EXCEPTION_TIMEOUT".equals(r.code))
                throw new AssertionError(e);
            if(!reason.equals(r.recovery.get("reason"))||!"WAITING_RECOVERY".equals(r.recovery.get("phase"))
                    ||!r.recovery.keySet().equals(Set.of("phase","reason","startedAt","deadlineAt"))
                    ||!r.getMessage().contains(reason.equals("RM_RESPONSE_UNAVAILABLE")?"响应超时":reason))
                throw new AssertionError(r);
            if(!reason.equals(r.rmError.get("code")) || r.rmError.containsKey("permit"))throw new AssertionError(r.rmError);
            if(Set.of("AGV_OBSTACLE_BLOCKED","RM_NAV_PREVIOUS_ARRIVAL").contains(reason)&&(!"原始状态反馈".equals(r.rmError.get("message"))
                    ||!"protocol".equals(r.rmError.get("source"))||!Boolean.TRUE.equals(r.rmError.get("sent"))))
                throw new AssertionError(r.rmError);
        }
    }
    private record Navigation(Map<String,Object> result,Boolean sent,boolean afterWait,boolean valid){}
    private static Navigation sameStation(String key,Object value,boolean valid){
        var result=new LinkedHashMap<String,Object>(Map.of("arrived",true,"target_id","LM7","current_station","LM7",
                "is_stop",true,"task_status",4,"already_at_target",true));
        result.put(key,value);
        return new Navigation(result,false,false,valid);
    }
    public static void main(String[] args)throws Exception{
        InetAddress loopback=InetAddress.getByName("127.0.0.1");
        var entered=new CountDownLatch(1);var release=new CountDownLatch(1);var finished=new CountDownLatch(1);
        var stops=new AtomicInteger();var prepares=new AtomicInteger();var permits=new AtomicInteger();
        var polls=new AtomicInteger();var failedPolls=new AtomicInteger();
        var confirmed=Map.<String,Object>of("arrived",true,"target_id","LM7","current_station","LM7","is_stop",true,"task_status",4);
        var same=sameStation("task_status",4,true);
        var navigationResults=Map.ofEntries(
                Map.entry("confirmed",new Navigation(confirmed,null,true,true)),
                Map.entry("sent",new Navigation(confirmed,true,true,true)),
                Map.entry("wrong-target",new Navigation(Map.of("arrived",true,"target_id","AP2","current_station","AP2","is_stop",true,"task_status",4),true,true,false)),
                Map.entry("accepted-only",new Navigation(Map.of("ret_code",0,"accepted",true,"target_id","LM7"),true,true,false)),
                Map.entry("already-arrived",same),
                Map.entry("already-idle",sameStation("task_status",0,true)),
                Map.entry("wrong-destination",sameStation("target_id","AP2",false)),
                Map.entry("wrong-location",sameStation("current_station","AP2",false)),
                Map.entry("moving",sameStation("is_stop",false,false)),
                Map.entry("active",sameStation("task_status",2,false)),
                Map.entry("not-arrived",sameStation("arrived",false,false)),
                Map.entry("device-error",sameStation("ret_code",1,false)),
                Map.entry("missing-marker",new Navigation(confirmed,false,false,false)),
                Map.entry("conflicting-marker",new Navigation(same.result(),true,false,false)),
                Map.entry("previously-sent",new Navigation(same.result(),false,true,false)));
        var authorized=ConcurrentHashMap.<String>newKeySet();
        var releaseResult=ConcurrentHashMap.<String>newKeySet();
        var http=HttpServer.create(new InetSocketAddress(loopback,0),0);
        http.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        http.createContext("/open/session/token",ex->answer(ex,Map.of("code","0","data",Map.of("access_token","fixture-session"))));
        http.createContext("/open/request",ex->{
            try{
                var req=JSON.readValue(ex.getRequestBody(),Map.class);
                if(!"stop_action".equals(req.get("action")))throw new AssertionError(req);
                if(!"original".equals(((Map<?,?>)req.get("data")).get("action_request_id")))throw new AssertionError(req);
                stops.incrementAndGet();entered.countDown();
                if(!release.await(4,TimeUnit.SECONDS))throw new AssertionError("business waited for physical stop");
                answer(ex,ok(req.get("request_id"),Map.of("confirmed",true)));
            }catch(InterruptedException e){Thread.currentThread().interrupt();}finally{finished.countDown();ex.close();}
        });
        try(var tcp=new ServerSocket(0,32,loopback)){
            http.start();
            Thread.ofVirtual().start(()->{
                try{while(!tcp.isClosed()){
                    var s=tcp.accept();
                    Thread.ofVirtual().start(()->{try(s){
                        var in=new BufferedReader(new InputStreamReader(s.getInputStream(),StandardCharsets.UTF_8));
                        var out=s.getOutputStream();String line;
                        while((line=in.readLine())!=null){
                            var q=JSON.readValue(line,Map.class);String a=q.get("action").toString();
                            var ref=(Map<?,?>)q.get("data");
                            if(a.equals("operation_status")&&"silent".equals(ref.get("action_request_id")))return;
                            Object data=switch(a){
                                case "auth" -> Map.of();
                                case "ping" -> Map.of("recovery_contract",2,"min_timeout_ms",500,"max_timeout_ms",3600000);
                                case "prepare_action","operation_status" -> {
                                    if(a.equals("prepare_action"))prepares.incrementAndGet();
                                    String id=String.valueOf(ref.get("action_request_id"));
                                    if("wrong-id".equals(id))yield Map.of("action_request_id","other","robot_id",1,"operation","navigate",
                                            "phase","SUCCEEDED","message","不属于本次动作的响应");
                                    if("unknown-sent".equals(id))yield Map.of("action_request_id",id,"robot_id",1,"operation","navigate",
                                            "phase","IN_PROGRESS");
                                    Navigation scenario=navigationResults.get(id);
                                    if(scenario!=null){
                                        if(a.equals("prepare_action"))yield Map.of("action_request_id",id,"robot_id",1,"operation","navigate",
                                                "phase","WAITING_AUTHORIZATION","permit","permit-"+id);
                                        if(!authorized.contains(id))throw new AssertionError("missing authorization for "+id);
                                        if(scenario.afterWait()&&!releaseResult.contains(id))yield Map.of("action_request_id",id,"robot_id",1,"operation","navigate",
                                                "phase","WAITING_RECOVERY","reason","RM_NAV_PREVIOUS_ARRIVAL","remaining_ms",2000,"sent",true);
                                        var response=new LinkedHashMap<String,Object>(Map.of("action_request_id",id,"robot_id",1,"operation","navigate",
                                                "phase","SUCCEEDED","result",scenario.result()));
                                        if(scenario.sent()!=null)response.put("sent",scenario.sent());
                                        yield response;
                                    }
                                    if("failed".equals(ref.get("action_request_id"))){
                                        boolean failed=failedPolls.incrementAndGet()>1;
                                        yield Map.of("action_request_id","failed","robot_id",1,"operation","navigate",
                                                "phase",failed?"FAILED":"WAITING_RECOVERY","remaining_ms",500,
                                                "reason",failed?"RM_ACTION_UNCONFIRMED":"RM_INVALID_FEEDBACK","message",failed?"原动作须核对":"缺少定位字段");
                                    }
                                    boolean changing="readonly".equals(ref.get("action_request_id"));
                                    String reason=changing?(polls.incrementAndGet()==1?"RM_INVALID_FEEDBACK":"RM_NAV_PREVIOUS_ARRIVAL"):"AGV_OBSTACLE_BLOCKED";
                                    yield Map.of("action_request_id",ref.get("action_request_id"),"robot_id",1,"operation","navigate",
                                            "phase","WAITING_RECOVERY","remaining_ms",changing?300:55,"reason",reason,"sent",true,"permit","fixture-only",
                                            "source","protocol","message","原始状态反馈");
                                }
                                case "authorize_send" -> {
                                    permits.incrementAndGet();
                                    String id=String.valueOf(ref.get("action_request_id"));
                                    if(("permit-"+id).equals(ref.get("permit")))authorized.add(id);
                                    yield Map.of();
                                }
                                default -> throw new AssertionError(a);
                            };
                            out.write(JSON.writeValueAsBytes(ok(q.get("request_id"),data)));out.write('\n');out.flush();
                        }
                    }catch(IOException e){if(!s.isClosed())throw new UncheckedIOException(e);}});
                }}catch(IOException e){if(!tcp.isClosed())throw new UncheckedIOException(e);}
            });
            var app=new ApplicationEntity();app.setApp_code("RM_STOP_TEST");
            app.setConn_params(Map.of("rm_ip","127.0.0.1","rm_http_port",http.getAddress().getPort(),"rm_tcp_port",tcp.getLocalPort(),"client_id","fixture","client_secret","fixture","robot_id",1));
            var p=new ProtocolEntity();p.setProtocol_type("tcp");p.setProtocol_code("PROBE");p.setTimeoutMs(2500);
            var adapter=new RobotManagerAdapter();adapter.connect(new AdapterContext(app,p,List.of()));
            try{
                var business=adapter.execute("navigate",Map.of("station","sim"),"original",2500);
                if(!entered.await(3,TimeUnit.SECONDS))throw new AssertionError("missing stop intent");
                if(!business.isDone()||finished.getCount()==0)throw new AssertionError("business deadline waited for slow stop response");
                expectTimeout(business,"AGV_OBSTACLE_BLOCKED");
                if(permits.get()!=0||prepares.get()!=1||stops.get()!=1)throw new AssertionError("duplicate action or stop");
                release.countDown();if(!finished.await(1,TimeUnit.SECONDS))throw new AssertionError("physical response failed");
                System.out.println("PASS WCS reports protocol timeout before RM stop receipt, one stop of the original operation");
                expectTimeout(adapter.observeOriginal("navigate",Map.of("station","sim"),"readonly",350,new ExecutionStop.Scope()),"RM_NAV_PREVIOUS_ARRIVAL");
                expectTimeout(adapter.observeOriginal("navigate",Map.of("station","sim"),"silent",200,new ExecutionStop.Scope()),"RM_RESPONSE_UNAVAILABLE");
                expectTimeout(adapter.observeOriginal("navigate",Map.of("station","sim"),"wrong-id",250,new ExecutionStop.Scope()),"RM_QUERY_MISMATCH");
                expectTimeout(adapter.observeOriginal("navigate",Map.of("station","sim"),"unknown-sent",250,new ExecutionStop.Scope()),"RM_SEND_STATE_UNKNOWN");
                try{
                    adapter.observeOriginal("navigate",Map.of("station","sim"),"failed",700,new ExecutionStop.Scope()).get(2,TimeUnit.SECONDS);
                    throw new AssertionError("expected RM failure");
                }catch(ExecutionException e){
                    if(!(e.getCause() instanceof RobotManagerAdapter.RmFailure r)||!"RM_ACTION_UNCONFIRMED".equals(r.code)
                            ||!"RM_INVALID_FEEDBACK".equals(r.rmError.get("original_code"))||!"缺少定位字段".equals(r.rmError.get("original_message"))
                            ||!"原动作须核对".equals(r.rmError.get("message"))
                            ||!"RM_INVALID_FEEDBACK".equals(r.recovery.get("reason"))||!r.getMessage().contains("RM_INVALID_FEEDBACK"))
                        throw new AssertionError(e);
                }
                System.out.println("PASS WCS keeps the latest RM reason on timeout and remote failure, distinguishes no response");
                Thread.sleep(100);
                if(prepares.get()!=1||permits.get()!=0||stops.get()!=1)throw new AssertionError("read-only reconciliation produced a write");
                System.out.println("PASS read-only reconciliation timeout issues zero prepare, permit or stop");
                for(String id:navigationResults.keySet()){
                    Navigation scenario=navigationResults.get(id);
                    int beforePrepare=prepares.get(),beforePermit=permits.get();
                    var navigation=adapter.execute("navigate",Map.of("station","LM7"),id,2500);
                    if(scenario.afterWait()){
                        long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);
                        while(!navigation.isDone()&&System.nanoTime()<until
                                &&!"WAITING_RECOVERY".equals(adapter.recoveryStatus(id).get("phase")))Thread.sleep(10);
                        if(navigation.isDone()||!"RM_NAV_PREVIOUS_ARRIVAL".equals(adapter.recoveryStatus(id).get("reason")))
                            throw new AssertionError("missing previous-arrival wait for "+id);
                        releaseResult.add(id);
                    }
                    try{
                        var result=PointContractValidator.payload("tcp","agv",RmProtocolCatalog.points(null,"navigate"),
                                navigation.get(3,TimeUnit.SECONDS),"response");
                        if(!scenario.valid()||!Boolean.TRUE.equals(result.get("arrived"))||!"LM7".equals(result.get("target_id"))
                                ||!"LM7".equals(result.get("current_station"))||!Boolean.TRUE.equals(result.get("is_stop"))
                                ||!Objects.equals(scenario.result().get("task_status"),result.get("task_status")))
                            throw new AssertionError("unconfirmed navigation succeeded: "+id);
                    }catch(ExecutionException e){
                        if(scenario.valid()||!(e.getCause() instanceof RobotManagerAdapter.RmFailure r)||!"RM_INVALID_RESULT".equals(r.code))
                            throw new AssertionError(id,e);
                    }
                    if(prepares.get()!=beforePrepare+1||permits.get()!=beforePermit+1||stops.get()!=1)
                        throw new AssertionError("unexpected prepare, authorization or stop count for "+id);
                }
                System.out.println("PASS WCS resumes only on confirmed arrival at the requested target, one prepare and one authorization per operation");
                System.out.println("PASS WCS accepts unsent, stationary same-target completion for idle and arrived states under the existing response contract");
            }finally{release.countDown();adapter.disconnect();}
        }finally{release.countDown();http.stop(0);}
    }
}
