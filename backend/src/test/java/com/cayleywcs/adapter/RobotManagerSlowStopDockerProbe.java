package com.cayleywcs.adapter;

import com.cayleywcs.adapter.rm.RobotManagerAdapter;
import com.cayleywcs.application.entity.ApplicationEntity;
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
    static void expectTimeout(CompletableFuture<?> f)throws Exception{
        try{f.get(3,TimeUnit.SECONDS);throw new AssertionError("expected timeout");}
        catch(ExecutionException e){
            if(!(e.getCause() instanceof RobotManagerAdapter.RmFailure r)||!"PROTOCOL_EXCEPTION_TIMEOUT".equals(r.code))
                throw new AssertionError(e);
        }
    }
    public static void main(String[] args)throws Exception{
        InetAddress loopback=InetAddress.getByName("127.0.0.1");
        var entered=new CountDownLatch(1);var release=new CountDownLatch(1);var finished=new CountDownLatch(1);
        var stops=new AtomicInteger();var prepares=new AtomicInteger();var permits=new AtomicInteger();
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
                            Object data=switch(a){
                                case "auth" -> Map.of();
                                case "ping" -> Map.of("recovery_contract",2,"min_timeout_ms",500,"max_timeout_ms",3600000);
                                case "prepare_action","operation_status" -> {
                                    if(a.equals("prepare_action"))prepares.incrementAndGet();
                                    yield Map.of("action_request_id",ref.get("action_request_id"),"robot_id",1,"operation","navigate",
                                            "phase","WAITING_RECOVERY","remaining_ms",55,"reason","AGV_OBSTACLE_BLOCKED","sent",true);
                                }
                                case "authorize_send" -> {permits.incrementAndGet();yield Map.of();}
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
                expectTimeout(business);
                if(permits.get()!=0||prepares.get()!=1||stops.get()!=1)throw new AssertionError("duplicate action or stop");
                release.countDown();if(!finished.await(1,TimeUnit.SECONDS))throw new AssertionError("physical response failed");
                System.out.println("PASS WCS reports protocol timeout before RM stop receipt, one stop of the original operation");
                expectTimeout(adapter.observeOriginal("navigate",Map.of("station","sim"),"readonly",350,new ExecutionStop.Scope()));
                Thread.sleep(100);
                if(prepares.get()!=1||permits.get()!=0||stops.get()!=1)throw new AssertionError("read-only reconciliation produced a write");
                System.out.println("PASS read-only reconciliation timeout issues zero prepare, permit or stop");
            }finally{release.countDown();adapter.disconnect();}
        }finally{release.countDown();http.stop(0);}
    }
}
