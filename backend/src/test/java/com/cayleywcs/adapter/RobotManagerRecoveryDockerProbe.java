package com.cayleywcs.adapter;

import com.cayleywcs.adapter.rm.RobotManagerAdapter;
import com.cayleywcs.protocol.entity.ProtocolEntity;
import com.cayleywcs.application.entity.ApplicationEntity;
import java.util.*;
import java.util.concurrent.*;

/** Standalone probe for a fixture-only Docker network running real WCS adapter, RM, PG and TCP simulator. */
public final class RobotManagerRecoveryDockerProbe {
    public static void main(String[] args)throws Exception{
        if(!"isolated".equals(System.getenv("RM_RECOVERY_FIXTURE")))throw new IllegalArgumentException("isolated fixture required");
        boolean legacy="1".equals(System.getenv("RM_EXPECT_LEGACY"));
        String host=java.net.InetAddress.getByName(legacy?"rm-old":"rm").getHostAddress();
        var app=new ApplicationEntity();
        app.setApp_code("RECOVERY_FIXTURE");
        app.setConn_params(Map.of("rm_ip",host,"rm_http_port",20041,"rm_tcp_port",20042,"robot_id",System.getenv("FIXTURE_ROBOT"),
               "client_id",System.getenv("FIXTURE_CLIENT"),"client_secret",System.getenv("FIXTURE_SECRET")));
        var proto=new ProtocolEntity();proto.setProtocol_code("fixture");proto.setProtocol_type("tcp");proto.setTimeoutMs(1500);
        var adapter=new RobotManagerAdapter();adapter.connect(new AdapterContext(app,proto,List.of()));
        try{
            if(legacy){
                adapter.readAll(List.of());
                if(!"CONNECTED".equals(adapter.deviceConnection().get("state")))throw new AssertionError("old RM read-only device unavailable");
                try {adapter.execute("navigate",Map.of("station","MUST_NOT_DISPATCH"),UUID.randomUUID().toString(),1500).join();throw new AssertionError("old peer admitted");}
                catch(CompletionException expected){if(!(expected.getCause() instanceof RobotManagerAdapter.RmFailure f)||!"RM_CONTRACT_UNSUPPORTED".equals(f.code))throw expected;}
                System.out.println("PASS actual previous RM version remains readable and rejects new-contract WCS motion");return;
            }
            String id=UUID.randomUUID().toString();
            long t=System.nanoTime();
            var pending=adapter.execute("navigate",Map.of("station","AP_LONG"),id,1500);
            boolean sawWaiting=false;
            while(!pending.isDone()&&System.nanoTime()-t<TimeUnit.SECONDS.toNanos(12)){
                if("WAITING_RECOVERY".equals(adapter.recoveryStatus(id).get("phase")))sawWaiting=true;
                Thread.sleep(25);
            }
            var out=pending.get(1,TimeUnit.SECONDS);
            if(!Boolean.TRUE.equals(out.get("arrived"))||!sawWaiting||System.nanoTime()-t<=TimeUnit.MILLISECONDS.toNanos(1500))throw new AssertionError("navigation proof "+out+" wait="+sawWaiting);
            System.out.println("PASS real WCS adapter + RM: obstacle, healthy long-running navigation and original arrival");
            var stop=new ExecutionStop.Scope();String other=UUID.randomUUID().toString();
            var moving=adapter.execute("navigate",Map.of("station","AP_STOP"),other,1600,stop);
            long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(6);
            while(!"IN_PROGRESS".equals(adapter.recoveryStatus(other).get("phase"))&&System.nanoTime()<end)Thread.sleep(25);
            stop.request();boolean cancelled=false;
            try{moving.get(8,TimeUnit.SECONDS);}catch(ExecutionException|CancellationException expected){cancelled=true;}
            var stopped=stop.finish();
            if(!cancelled||stopped==null||!stopped.confirmed())throw new AssertionError("missing stop evidence "+stopped);
            System.out.println("PASS real WCS adapter + RM: concurrent HTTP stop with confirmed physical feedback");
            String lost=UUID.randomUUID().toString();
            var reconnecting=adapter.execute("navigate",Map.of("station","AP_RECONNECT"),lost,1800);
            end=System.nanoTime()+TimeUnit.SECONDS.toNanos(6);
            while(!"IN_PROGRESS".equals(adapter.recoveryStatus(lost).get("phase"))&&System.nanoTime()<end)Thread.sleep(30);
            if(!"IN_PROGRESS".equals(adapter.recoveryStatus(lost).get("phase")))throw new AssertionError("no accepted original navigation");
            adapter.disconnect();Thread.sleep(320);
            adapter.connect(new AdapterContext(app,proto,List.of()));
            var resumed=reconnecting.get(6,TimeUnit.SECONDS);
            if(!Boolean.TRUE.equals(resumed.get("arrived"))||!"AP_RECONNECT".equals(resumed.get("current_station")))throw new AssertionError("reconnect proof "+resumed);
            System.out.println("PASS renewed WCS session reconciles original RM operation across a link break");
        }finally{adapter.disconnect();}
    }
}
