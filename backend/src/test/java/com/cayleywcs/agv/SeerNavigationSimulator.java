package com.cayleywcs.agv;

import com.cayleywcs.adapter.seer.SeerQuerySession;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.*;
import java.net.*;
import java.nio.*;
import java.util.*;
import java.util.concurrent.*;

/** Loopback-only two-port SRC fixture. Records real 3051 bytes and never connects to field equipment. */
final class SeerNavigationSimulator implements AutoCloseable {
    final ServerSocket state, navigation;
    final List<String> expectedSources=new CopyOnWriteArrayList<>();
    final List<Map<String,Object>> commands=new CopyOnWriteArrayList<>();
    final List<Integer> controlApis=new CopyOnWriteArrayList<>();
    final List<Integer> cancellations=new CopyOnWriteArrayList<>();
    final List<Integer> pauses=new CopyOnWriteArrayList<>(),resumes=new CopyOnWriteArrayList<>();
    final List<Integer> stateApis=new CopyOnWriteArrayList<>();
    volatile String mode="ok";
    volatile boolean moving;
    volatile String currentStation="AP0",targetStation="AP0";
    volatile List<String> unfinishedPath=List.of();
    volatile String viaStation;
    volatile boolean reportsTaskId;
    volatile String taskId;
    volatile boolean blocked,emergency;
    volatile boolean reportsObstacle=true;
    volatile Integer taskStatus;
    volatile Boolean stopped;
    volatile int errorCode,queryError;
    volatile int cancelError;
    volatile boolean keepMovingAfterCancel;
    volatile java.util.concurrent.CountDownLatch allowCancelReply;
    volatile int silentAfterCommand;
    volatile Map<String,Object> errorDetails;
    private final Set<Socket> sockets=ConcurrentHashMap.newKeySet();
    private final ExecutorService workers=Executors.newVirtualThreadPerTaskExecutor();
    private final ObjectMapper json=new ObjectMapper();
    SeerNavigationSimulator() {
        try {state=new ServerSocket(0,20,InetAddress.getLoopbackAddress());navigation=new ServerSocket(0,20,InetAddress.getLoopbackAddress());}
        catch(IOException ex){throw new UncheckedIOException(ex);}
        workers.execute(()->accept(state,false));workers.execute(()->accept(navigation,true));
    }
    private void accept(ServerSocket server,boolean command) {
        while(!server.isClosed())try {Socket socket=server.accept();sockets.add(socket);workers.execute(()->serve(socket,command));}
        catch(IOException ignored){return;}
    }
    private void serve(Socket socket,boolean command) {
        try(socket) {
            var in=new DataInputStream(socket.getInputStream());var out=socket.getOutputStream();
            while(true) {
                byte[] raw=in.readNBytes(16);if(raw.length!=16)return;
                var h=ByteBuffer.wrap(raw).order(ByteOrder.BIG_ENDIAN);int sequence=Short.toUnsignedInt(h.getShort(2)),length=h.getInt(4),api=Short.toUnsignedInt(h.getShort(8));
                if(raw[0]!=0x5a || raw[1]!=1 || length<0 || length>4096 || h.getShort(10)!=0 || h.getInt(12)!=0)return;
                var body=in.readNBytes(length);if(body.length!=length)return;
                Object reply;
                String responseMode=mode;
                if(command) {
                    controlApis.add(api);
                    if (api==3001 || api==3002) {
                        boolean pause=api==3001;
                        (pause?pauses:resumes).add(length);
                        moving=!pause;
                        taskStatus=pause?3:2;
                        reply=Map.of();
                    } else if (api==3003) {
                        cancellations.add(length);
                        var gate=allowCancelReply;if(gate!=null)try{if(!gate.await(8,TimeUnit.SECONDS))return;}catch(InterruptedException e){Thread.currentThread().interrupt();return;}
                        if (cancelError==0 && !keepMovingAfterCancel) {
                            moving=false;
                            taskStatus=6;
                            unfinishedPath=List.of();
                        }
                        reply=cancelError==0?Map.of():Map.of("ret_code",cancelError,"err_msg","拒绝取消导航");
                    } else {
                    if(api!=3051)return;
                    expectedSources.add(currentStation.isEmpty()?"SELF_POSITION":currentStation);
                    commands.add(json.readValue(body,Map.class));
                    if(responseMode.equals("missing-station")) {
                        targetStation=String.valueOf(commands.getLast().get("id"));moving=false;taskStatus=5;
                        errorDetails=Map.of("52701",1497698402,"code",52701,"dateTime","2026-01-01T00:00:00Z",
                                "desc",json.writeValueAsString(List.of("can not find target id {1}",targetStation)),
                                "describe","","method","","reason","","times",1,"timestamp",1497698402);
                    }
                    if(responseMode.equals("journey") || responseMode.equals("hold") || responseMode.equals("hold-noack")) {
                        if(reportsTaskId)taskId=UUID.randomUUID().toString();
                        targetStation=String.valueOf(commands.getLast().get("id"));taskStatus=null;stopped=null;moving=true;
                        if(viaStation!=null)unfinishedPath=List.of(viaStation,targetStation);
                        if(responseMode.equals("journey"))workers.execute(()->{try{Thread.sleep(300);currentStation=targetStation;unfinishedPath=List.of();moving=false;}catch(InterruptedException ex){Thread.currentThread().interrupt();}});
                    }
                    if(responseMode.equals("timeout") || responseMode.equals("hold-noack"))continue;
                    reply=switch(responseMode) {
                        case "reject","generic" -> Map.of("ret_code",60002,"err_msg","站点不存在");
                        case "missing" -> Map.of("err_msg","");
                        case "missing-error" -> Map.of("err_msg","refused");
                        case "string" -> Map.of("ret_code","0");
                        default -> Map.of("ret_code",0);
                    };
                    }
                } else {
                    if(length!=0)return;stateApis.add(api);
                    if(silentAfterCommand>0 && commands.size()>=silentAfterCommand)continue;
                    reply=switch(api) {
                        case 1004 -> Map.of("ret_code",0,"x",1.25,"y",2.5,"angle",0.1,"confidence",0.95,"current_station",currentStation);
                        case 1005 -> Map.of("ret_code",0,"vx",moving?0.2:0.0,"vy",0,"w",0,"is_stop",stopped==null?!moving:stopped);
                        case 1006 -> reportsObstacle?Map.of("ret_code",0,"blocked",blocked,"block_reason",blocked?1:0):Map.of("ret_code",0);
                        case 1012 -> Map.of("ret_code",0,"emergency",emergency,"driver_emc",false,"soft_emc",false,"electric",false);
                        case 1020 -> Map.of("ret_code",queryError,"err_msg",queryError==0?"":"query rejected","task_status",taskStatus==null?(moving?2:4):taskStatus,"task_type",3,"target_id",targetStation);
                        case 1027 -> Map.of("ret_code",0,"jack_state",mode.equals("failed-lift")?255:3,"jack_enable",true,"jack_speed",0,"jack_height",0,"jack_error_code",0,"jack_emc",false);
                        case 1050 -> Map.of("ret_code",0,"fatals",List.of(),"errors",errorDetails!=null?List.of(errorDetails):errorCode==0?List.of():List.of(Map.of(String.valueOf(errorCode),1497698402)),"warnings",blocked?List.of(Map.of("54231",1497698402,"code",54231,"desc","robot is blocked","times",1)):List.of());
                        default -> throw new IOException("unexpected state API");
                    };
                    var withMetadata=new java.util.LinkedHashMap<String,Object>((Map<String,Object>)reply);
                    if(api==1020) {
                        if(reportsTaskId && taskId!=null)withMetadata.put("task_id",taskId);
                        if(unfinishedPath!=null)withMetadata.put("unfinished_path",unfinishedPath);
                    }
                    withMetadata.put("create_on","sample-"+System.nanoTime());reply=withMetadata;
                }
                byte[] frame=SeerQuerySession.frame(command && responseMode.equals("sequence")?sequence+1:sequence,
                        command && responseMode.equals("generic")?60000:api+10000,json.writeValueAsBytes(reply));
                // SRC echo request API; deliberately fragmented header and payload.
                ByteBuffer.wrap(frame).putShort(10,(short)api);
                out.write(frame,0,5);out.flush();out.write(frame,5,frame.length-5);out.flush();
            }
        } catch(IOException ignored) { } finally {sockets.remove(socket);}
    }
    @Override public void close() {
        try {state.close();navigation.close();} catch(IOException ignored) { }
        for(var socket:sockets)try{socket.close();}catch(IOException ignored){}
        workers.shutdownNow();
    }
}
