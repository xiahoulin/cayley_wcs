package com.cayleywcs.adapter;

import com.cayleywcs.adapter.rm.*;
import com.cayleywcs.application.entity.ApplicationEntity;
import com.cayleywcs.protocol.entity.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import static org.assertj.core.api.Assertions.*;

/** Real HTTP/TCP platform frames; the platform's downstream device is deliberately offline. */
class RobotManagerPlatformConnectionTest {
    private Platform platform;
    private RobotManagerAdapter adapter;
    private List<ProtocolPointEntity> points;
    @BeforeEach void start()throws Exception{platform=new Platform();adapter=new RobotManagerAdapter();points=RmProtocolCatalog.points(1L,"collect");}
    @AfterEach void stop(){adapter.disconnect();platform.close();}
    Map<String,Object> parameters(){return new LinkedHashMap<>(Map.of("rm_ip","127.0.0.1","rm_http_port",platform.http.getAddress().getPort(),"rm_tcp_port",platform.tcp.getLocalPort(),"client_id","test","client_secret","test-only","robot_id",1));}
    void connect()throws Exception{
        var app=new ApplicationEntity();app.setId(1L);app.setApp_code("RM_PLATFORM_TEST");app.setAdapter_type("robot_manager");app.setConn_params(parameters());
        var protocol=new ProtocolEntity();protocol.setId(1L);protocol.setProtocol_type("tcp");protocol.setProtocol_code("RM_COLLECT");
        adapter.connect(new AdapterContext(app,protocol,points));
    }
    CollectionContract.Operation operation(){var protocol=new ProtocolEntity();protocol.setId(1L);protocol.setProtocol_type("tcp");return new CollectionContract.Operation(1L,protocol,points,"POLL",1000,true);}

    @Test void platformConnectsWithoutAnyRobotReadAndOfflineCollectionKeepsSession()throws Exception{
        connect();assertThat(platform.actions).containsExactly("auth","ping");assertThat(adapter.isConnected()).isTrue();
        var batch=adapter.collect(operation());assertThat(batch.values()).containsEntry("loc_x",null).containsEntry("seer_location",null);
        assertThat(batch.qualities().get("loc_x")).isEqualTo("BAD");assertThat(batch.faults().valid()).isFalse();
        assertThat(adapter.deviceConnection()).containsEntry("state","DISCONNECTED");assertThat(adapter.heartbeat()).isTrue();assertThat(adapter.isConnected()).isTrue();
        assertThat(platform.actions).doesNotContain("collect");assertThat(platform.owners.get()).isEqualTo(1);
    }
    @Test void deviceRecoveryAndLossClearOldValuesWithoutReconnectingPlatform()throws Exception{
        connect();adapter.collect(operation());platform.online=true;
        var good=adapter.collect(operation());assertThat(good.values()).containsEntry("loc_x",1.25);assertThat(good.qualities().get("loc_x")).isEqualTo("GOOD");assertThat(good.faults().valid()).isTrue();
        platform.online=false;var bad=adapter.collect(operation());assertThat(bad.values()).containsEntry("loc_x",null).containsEntry("rm_faults",null);
        assertThat(bad.faults().valid()).isFalse();assertThat(adapter.heartbeat()).isTrue();assertThat(platform.owners.get()).isEqualTo(1);
    }
    @Test void incompleteDeviceFaultFeedbackIsUnknownWithoutBreakingPlatform()throws Exception{
        connect();platform.online=true;platform.faultsKnown=false;
        var batch=adapter.collect(operation());assertThat(batch.faults().valid()).isFalse();assertThat(adapter.isConnected()).isTrue();
        platform.faultsKnown=true;assertThat(adapter.collect(operation()).faults().valid()).isTrue();
    }
    @Test void downstreamConfigurationErrorsDoNotBreakPlatformHeartbeat()throws Exception{
        connect();platform.statusCode="RM_NOT_FOUND";adapter.readAll(points);assertThat(adapter.deviceConnection()).containsEntry("code","RM_NOT_FOUND").containsEntry("state","UNAVAILABLE");
        platform.statusCode="RM_FORBIDDEN";assertThat(adapter.heartbeat()).isTrue();assertThat(adapter.deviceConnection()).containsEntry("code","RM_FORBIDDEN");assertThat(adapter.isConnected()).isTrue();
    }
    @Test void idleEvidenceNeedsPhysicalFeedbackBeyondAConnectedPlatform()throws Exception{
        connect();platform.online=true;assertThat(adapter.executionIdle().idle()).isFalse();
        platform.physicalIdle=true;var idle=adapter.executionIdle();assertThat(idle.idle()).isTrue();assertThat(idle.fresh(System.currentTimeMillis())).isTrue();
        platform.faultsKnown=false;assertThat(adapter.executionIdle().idle()).isFalse();
        platform.faultsKnown=true;platform.online=false;assertThat(adapter.executionIdle().idle()).isFalse();assertThat(adapter.isConnected()).isTrue();
    }
    @Test void actualPlatformSocketLossAndTokenRevocationInvalidatePlatform()throws Exception{
        connect();platform.dropClients();assertThat(adapter.heartbeat()).isFalse();assertThat(adapter.isConnected()).isFalse();
        adapter.disconnect();connect();platform.unauthorized=true;
        assertThatThrownBy(()->adapter.readAll(points)).isInstanceOf(RobotManagerAdapter.RmFailure.class).satisfies(e->assertThat(((RobotManagerAdapter.RmFailure)e).code).isEqualTo("RM_UNAUTHORIZED"));
        assertThat(adapter.isConnected()).isFalse();
    }
    @Test void offlineActionReturnsDeviceErrorAndLeavesPlatformUsable()throws Exception{
        connect();assertThatThrownBy(()->adapter.execute("navigate",Map.of("station","AP0"),"offline-action",1000).get(3,TimeUnit.SECONDS))
            .hasCauseInstanceOf(RobotManagerAdapter.RmFailure.class).satisfies(e->{
                var failure=(RobotManagerAdapter.RmFailure)e.getCause();
                assertThat(failure.code).isEqualTo("RM_DEVICE_OFFLINE");
                assertThat(failure.rmError).containsEntry("code","RM_DEVICE_OFFLINE").containsEntry("source","rm")
                        .containsEntry("message","机器人未连接").containsEntry("suggestion","检查 RM 的设备连接。");
            });
        assertThat(platform.actions).containsOnlyOnce("prepare_action").doesNotContain("navigate","authorize_send");
        assertThat(platform.issued).isEmpty();
        assertThat(adapter.heartbeat()).isTrue();assertThat(adapter.isConnected()).isTrue();
    }
    @Test void explicitTaskReadReportsOfflineWithoutInvalidatingPlatform()throws Exception{
        connect();assertThatThrownBy(()->adapter.readDevice(points)).isInstanceOf(RobotManagerAdapter.RmFailure.class)
            .satisfies(e->{
                var failure=(RobotManagerAdapter.RmFailure)e;
                assertThat(failure.code).isEqualTo("RM_DEVICE_OFFLINE");
                assertThat(failure.rmError).containsEntry("message","机器人未连接").containsEntry("code","RM_DEVICE_OFFLINE");
            });
        assertThat(adapter.heartbeat()).isTrue();assertThat(adapter.isConnected()).isTrue();
    }
    @Test void navigationWithLegacyVendorMetadataPassesTheStrictNodeContract()throws Exception{
        connect();platform.actionsSucceed=true;
        var result=adapter.execute("navigate",Map.of("station","AP0"),"metadata-nav",1000).get(3,TimeUnit.SECONDS);
        assertThat(result).doesNotContainKeys("create_on","vendor_metadata").containsEntry("arrived",true).containsEntry("current_station","AP0");
        assertThat(com.cayleywcs.protocol.contract.PointContractValidator.payload("tcp","agv",RmProtocolCatalog.points(null,"navigate"),result,"response")).containsEntry("ret_code",0);
        assertThat(platform.actions).containsOnlyOnce("prepare_action","authorize_send").contains("operation_status").doesNotContain("navigate");
        assertThat(platform.issued).containsExactly("navigate");
    }
    @Test void liftWithVendorMetadataMapsActualHeightAndPassesTheStrictNodeContract()throws Exception{
        connect();platform.actionsSucceed=true;
        var result=adapter.execute("lift",Map.of("height",.06),"metadata-lift",1000).get(3,TimeUnit.SECONDS);
        assertThat(result).doesNotContainKeys("create_on","vendor_metadata","height").containsEntry("actual_height",.06).containsEntry("reached",true);
        assertThat(com.cayleywcs.protocol.contract.PointContractValidator.payload("tcp","agv",RmProtocolCatalog.points(null,"lift"),result,"response")).containsEntry("jack_error_code",0);
        assertThat(platform.actions).containsOnlyOnce("prepare_action","authorize_send").contains("operation_status").doesNotContain("lift");
        assertThat(platform.issued).containsExactly("lift");
    }
    @Test void extraMetadataDoesNotDisableRequiredFieldOrTypeValidation(){
        var points=RmProtocolCatalog.points(null,"navigate");
        var raw=new LinkedHashMap<String,Object>(Map.of("create_on","diagnostic","arrived","not-a-boolean","task_status",4,"target_id","AP0","current_station","AP0","is_stop",true));
        var result=RmProtocolCatalog.actionResponse("navigate",raw);
        assertThatThrownBy(()->com.cayleywcs.protocol.contract.PointContractValidator.payload("tcp","agv",points,result,"response")).hasMessageContaining("arrived");
        result.put("arrived",true);result.remove("target_id");
        assertThatThrownBy(()->com.cayleywcs.protocol.contract.PointContractValidator.payload("tcp","agv",points,result,"response")).hasMessageContaining("target_id");
        raw.put("ret_code",null);
        assertThat(RmProtocolCatalog.actionResponse("navigate",raw)).containsEntry("ret_code",null);
    }
    @Test void platformSettingsRequireNumericIpAndValidPorts(){
        RobotManagerAdapter.validate(parameters());
        for(String ip:List.of("rm-gateway","localhost","1.2.3.999","0.0.0.0","http://127.0.0.1")){
            var p=parameters();p.put("rm_ip",ip);assertThatThrownBy(()->RobotManagerAdapter.validate(p)).hasMessageContaining("平台IP");
        }
        var p=parameters();p.put("rm_http_port",70000);assertThatThrownBy(()->RobotManagerAdapter.validate(p)).hasMessageContaining("rm_http_port");
    }

    static final class Platform implements AutoCloseable {
        static final ObjectMapper JSON=new ObjectMapper();
        final HttpServer http;final ServerSocket tcp;final Set<Socket> clients=ConcurrentHashMap.newKeySet();
        final Queue<String> actions=new ConcurrentLinkedQueue<>();final AtomicInteger owners=new AtomicInteger();
        final Queue<String> issued=new ConcurrentLinkedQueue<>();
        final Map<String,String> prepared=new ConcurrentHashMap<>();
        final Set<String> authorized=ConcurrentHashMap.newKeySet();
        volatile boolean online,unauthorized,actionsSucceed,physicalIdle;volatile Boolean faultsKnown;volatile String statusCode="0";
        Platform()throws Exception{
            http=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
            http.createContext("/open/session/token",x->{byte[] bytes=JSON.writeValueAsBytes(Map.of("code","0","data",Map.of("access_token","test-token","expires",false)));x.getRequestBody().close();x.sendResponseHeaders(200,bytes.length);x.getResponseBody().write(bytes);x.close();});http.start();
            tcp=new ServerSocket(0,20,InetAddress.getByName("127.0.0.1"));
            Thread.ofVirtual().start(()->{while(!tcp.isClosed())try{Socket s=tcp.accept();clients.add(s);Thread.ofVirtual().start(()->serve(s));}catch(IOException ignored){break;}});
        }
        void serve(Socket s){try(s;var in=new BufferedReader(new InputStreamReader(s.getInputStream(),StandardCharsets.UTF_8))){
            String line;while((line=in.readLine())!=null){var request=JSON.readValue(line,Map.class);String action=Objects.toString(request.get("action"));actions.add(action);
                if(action.equals("auth")&&Boolean.TRUE.equals(request.get("bind_session")))owners.incrementAndGet();
                String code=unauthorized?"RM_UNAUTHORIZED":action.equals("status")?statusCode:action.equals("prepare_action")&&!actionsSucceed?"RM_DEVICE_OFFLINE":"0";
                Map<String,Object> state=new LinkedHashMap<>();state.put("communication",online?"CONNECTED":"DISCONNECTED");state.put("operation",online?"IDLE":"UNKNOWN");state.put("observed_at",System.currentTimeMillis());state.put("error",online?"":"机器人未连接");state.put("faults",List.of());if(faultsKnown!=null)state.put("faults_known",faultsKnown);
                // Keep an old value in offline state to prove the adapter cannot present it as current.
                state.put("points",Map.of("1",Map.of("field","loc_x","value",1.25,"quality","GOOD")));
                if(physicalIdle){var physical=new LinkedHashMap<String,Object>();int point=1;for(var field:Map.<String,Object>of("loc_current_station","AP0","speed_is_stop",true,"speed_vx",0,"speed_vy",0,"speed_w",0,"jack_jack_speed",0,"jack_jack_error_code",0,"jack_jack_emc",false).entrySet())physical.put(Integer.toString(point++),Map.of("field",field.getKey(),"value",field.getValue(),"quality","GOOD"));state.put("points",physical);}
                Object data=!code.equals("0")?Map.of():switch(action){
                    case "auth" -> Map.of();
                    case "ping" -> Map.of("recovery_contract",2,"min_timeout_ms",500,"max_timeout_ms",3600000);
                    case "status" -> state;
                    case "prepare_action","authorize_send","operation_status" -> operation(action,(Map<?,?>)request.get("data"));
                    default -> throw new IOException("Unexpected action "+action);
                };
                String message=code.equals("0")?"正常":code.equals("RM_DEVICE_OFFLINE")?"机器人未连接":"设备或认证不可用";
                var reply=new LinkedHashMap<String,Object>(Map.of("request_id",unauthorized?"":request.get("request_id"),"code",code,"source","rm","message",message,"data",data));
                if(code.equals("RM_DEVICE_OFFLINE"))reply.put("diagnostic",Map.of("code",code,"reason",message,"suggestion","检查 RM 的设备连接。"));
                s.getOutputStream().write((JSON.writeValueAsString(reply)+"\n").getBytes(StandardCharsets.UTF_8));
            }
        }catch(Exception ignored){}finally{clients.remove(s);}}
        Map<String,Object> operation(String action,Map<?,?> data)throws IOException{
            String id=(String)data.get("action_request_id"),op=(String)data.get("operation");
            var view=new LinkedHashMap<String,Object>(Map.of("action_request_id",id,"robot_id",1,"operation",op,"sent",false));
            if(action.equals("prepare_action")){
                if(prepared.putIfAbsent(id,op)!=null)throw new IOException("Duplicate prepare");
                view.put("phase","ADMITTED");
            }else if(!op.equals(prepared.get(id))){
                throw new IOException("Unknown operation");
            }else if(action.equals("authorize_send")){
                if(!("permit-"+id).equals(data.get("permit")))throw new IOException("Wrong permit");
                issued.add(op);authorized.add(id);view.put("phase","AUTHORIZED");
            }else if(!authorized.contains(id)){
                view.put("phase","WAITING_AUTHORIZATION");view.put("permit","permit-"+id);
            }else{
                var result=new LinkedHashMap<String,Object>();result.put("ret_code",0);result.put("create_on","2026-11-17T18:00:45");result.put("vendor_metadata",Map.of("version",1));
                if(op.equals("navigate"))result.putAll(Map.of("arrived",true,"task_status",4,"target_id","AP0","current_station","AP0","is_stop",true));
                if(op.equals("lift"))result.putAll(Map.of("reached",true,"height",.06,"jack_state",2,"jack_error_code",0));
                view.put("phase","SUCCEEDED");view.put("sent",true);view.put("result",result);
            }
            return view;
        }
        void dropClients(){clients.forEach(s->{try{s.close();}catch(IOException ignored){}});}
        @Override public void close(){http.stop(0);try{tcp.close();}catch(IOException ignored){}dropClients();}
    }
}
