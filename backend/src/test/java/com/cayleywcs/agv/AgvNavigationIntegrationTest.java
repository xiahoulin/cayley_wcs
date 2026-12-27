package com.cayleywcs.agv;

import com.cayleywcs.auth.*;
import com.cayleywcs.application.mapper.ApplicationMapper;
import com.cayleywcs.connection.ConnectionManager;
import com.cayleywcs.program.OpenProgramService;
import com.cayleywcs.protocol.ProtocolService;
import com.cayleywcs.support.PublishedDeviceFixtures;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.*;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={
        "cayleywcs.task.engine-interval-ms=3600000","cayleywcs.task.recovery-interval-ms=3600000"})
@ActiveProfiles("test-flyway")
class AgvNavigationIntegrationTest {
    static final SeerNavigationSimulator SIM=new SeerNavigationSimulator();
    static final ObjectMapper JSON=new ObjectMapper();
    static final HttpClient HTTP=HttpClient.newHttpClient();
    @DynamicPropertySource static void config(DynamicPropertyRegistry registry) {
        registry.add("cayleywcs.endpoints.nav-test.host",()->"127.0.0.1");
        registry.add("cayleywcs.endpoints.nav-test.port",()->SIM.state.getLocalPort());
        registry.add("spring.datasource.url",()->System.getenv().getOrDefault("WCS_TEST_DB_URL",System.getProperty("nav.test.datasource-url","jdbc:h2:mem:navigation;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH")));
        registry.add("spring.datasource.username",()->System.getenv().getOrDefault("WCS_TEST_DB_USER",System.getProperty("nav.test.db-user","sa")));
        registry.add("spring.datasource.password",()->System.getenv().getOrDefault("WCS_TEST_DB_PASSWORD",System.getenv().getOrDefault("NAV_TEST_DB_PASSWORD","")));
        registry.add("spring.datasource.driver-class-name",()->System.getenv("WCS_TEST_DB_URL")!=null?"org.postgresql.Driver":System.getProperty("nav.test.db-driver","org.h2.Driver"));
        if(System.getenv("WCS_TEST_REDIS_PORT")!=null)registry.add("spring.data.redis.port",()->System.getenv("WCS_TEST_REDIS_PORT"));
    }
    @LocalServerPort int port;
    @Autowired JwtService jwt;
    @Autowired ConnectionManager connections;
    @Autowired JdbcTemplate jdbc;
    final List<Long> opened=new ArrayList<>();
    @BeforeEach void reset() {
        SIM.mode="ok";SIM.moving=false;SIM.currentStation="AP0";SIM.targetStation="AP0";SIM.commands.clear();SIM.expectedSources.clear();SIM.stateApis.clear();
        SIM.taskStatus=null;SIM.stopped=null;SIM.errorCode=0;SIM.queryError=0;SIM.errorDetails=null;SIM.silentAfterCommand=0;
        SIM.reportsTaskId=false;SIM.taskId=null;SIM.blocked=false;SIM.emergency=false;SIM.reportsObstacle=true;
        SIM.unfinishedPath=List.of();SIM.viaStation=null;
        SIM.controlApis.clear();SIM.cancellations.clear();SIM.cancelError=0;SIM.keepMovingAfterCancel=false;
        SIM.pauses.clear();SIM.resumes.clear();SIM.allowCancelReply=null;
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(new JwtUser(1L,"admin","admin","admin",1L,1L),null,List.of()));
    }
    @AfterEach void cleanup() {for(var id:opened)if(connections.isOpen(id))connections.close(id);SecurityContextHolder.clearContext();
        assertThat(SIM.commands).allSatisfy(frame -> assertThat(frame).containsOnlyKeys("id","source_id"));
        assertThat(SIM.commands).extracting(frame -> frame.get("source_id")).containsExactlyElementsOf(SIM.expectedSources);
    }
    @AfterAll static void close(){SIM.close();}
    JsonNode call(long tenant,String role,String path,Object body)throws Exception {
        String token=jwt.generateToken(new JwtUser(1L,"tester","tester",role,tenant,1L),10);
        var response=HTTP.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+path)).timeout(Duration.ofSeconds(15))
                .header("Authorization","Bearer "+token).header("Content-Type","application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body))).build(),HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);return JSON.readTree(response.body());
    }
    JsonNode ok(String path,Object body)throws Exception {
        var reply=call(1,"admin",path,body);assertThat(reply.path("isSuccess").asBoolean()).as(reply.toString()).isTrue();return reply.path("data");
    }
    long create()throws Exception {
        return create(250);
    }
    long create(int timeout)throws Exception {
        long id=ok("/agv/create",Map.of("appCode","NAV_TEST_"+System.nanoTime(),"appName","导航测试车","endpointRef","nav-test")).path("appId").asLong();
        var app=(ObjectNode)ok("/application/detail",Map.of("id",id));
        ((ObjectNode)app.path("conn_params")).remove("timeoutMs");
        ((ObjectNode)app.path("conn_params")).put("ip","127.0.0.1").put("navigationPort",SIM.navigation.getLocalPort()).put("physicalDeviceKey","simulated-robot-"+id).put("recoverySiteAccepted",true).put("recoverySiteEvidence","isolated SRC simulator regression");
        jdbc.update("update wcs_protocol set timeout_ms=? where app_id=? and is_valid=true",timeout,id);
        ok("/application/update",app);ok("/connection/open",Map.of("id",id));opened.add(id);return id;
    }
    Map<String,Object> command(long id,String requestId)throws Exception {
        var s=ok("/agv/navigation/state",Map.of("appId",id));
        return Map.of("appId",id,"protocolId",s.path("protocolId").asLong(),"configurationEpoch",s.path("configurationEpoch").asLong(),"requestId",requestId,"stationName","测试站点");
    }
    @Test void ipAndPublishedNavigationOperateThroughHttpWithDurableDedupAndPermissions()throws Exception {
        long id=create();var before=ok("/application/detail",Map.of("id",id));
        var reconnect=(ObjectNode)before.deepCopy();
        ((ObjectNode)reconnect.path("conn_params")).put("timeoutMs",400);
        assertThat(call(1,"admin","/application/update",reconnect).path("code").asInt()).isEqualTo(4223);
        ((ObjectNode)reconnect.path("conn_params")).remove("timeoutMs");
        assertThat(ok("/application/update",reconnect).path("desired_state").asText()).isEqualTo("open");
        assertThat(ok("/connection/state",Map.of("id",id)).path("state").asText()).isEqualTo("RUNNING");
        var changed=(ObjectNode)before.deepCopy();((ObjectNode)changed.path("conn_params")).put("ip","127.0.0.2");
        // Inactive configuration switch and reconnect are tested without contacting any real network.
        ok("/connection/close",Map.of("id",id));ok("/application/update",changed);
        assertThat(ok("/application/detail",Map.of("id",id)).path("conn_params").path("ip").asText()).isEqualTo("127.0.0.2");
        ok("/application/update",before);ok("/connection/open",Map.of("id",id));
        var enabled=ok("/agv/navigation/enable",Map.of("appId",id));
        assertThat(enabled.path("navigationEnabled").asBoolean()).isTrue();
        assertThat(ok("/agv/upgrade",Map.of("appId",id)).path("motionEnabled").asBoolean()).isTrue();
        assertThat(ok("/agv/navigation/enable",Map.of("appId",id)).path("protocolId")).isEqualTo(enabled.path("protocolId"));
        var points=ok("/connection/state",Map.of("id",id)).path("points");assertThat(points.size()).isEqualTo(56);
        var cmd=command(id,"request-success");var result=ok("/agv/navigation/send",cmd);
        assertThat(result.path("sent").asBoolean()).isTrue();assertThat(result.path("status").asText()).isEqualTo("accepted");
        assertThat(SIM.commands).containsExactly(Map.of("id","测试站点","source_id","AP0"));
        assertThat(ok("/agv/navigation/send",cmd)).isEqualTo(result);assertThat(SIM.commands).hasSize(1);
        assertThat(call(2,"admin","/agv/navigation/send",cmd).path("code").asInt()).isEqualTo(404);
        assertThat(call(1,"viewer","/agv/navigation/send",cmd).path("code").asInt()).isEqualTo(403);
        assertThat(call(1,"admin","/agv/navigation/send",command(id,"request-blocked")).path("code").asInt()).isEqualTo(409);
        var duplicate=new HashMap<>(cmd);duplicate.put("stationName","AP0");
        assertThat(call(1,"admin","/agv/navigation/send",duplicate).path("code").asInt()).isEqualTo(409);
        var changingDuringNavigation=(ObjectNode)before.deepCopy();((ObjectNode)changingDuringNavigation.path("conn_params")).put("ip","127.0.0.2");
        assertThat(call(1,"admin","/application/update",changingDuringNavigation).path("code").asInt()).isEqualTo(409);
        SIM.moving=true;
        assertThat(call(1,"admin","/agv/navigation/acknowledge",Map.of("appId",id,"requestId","request-success")).path("code").asInt()).isEqualTo(409);
        SIM.moving=false;
        assertThat(ok("/agv/navigation/acknowledge",Map.of("appId",id,"requestId","request-success")).path("needsAcknowledgement").asBoolean()).isFalse();
        SIM.mode="reject";assertThat(ok("/agv/navigation/send",command(id,"request-rejected")).path("sent").asBoolean()).isFalse();
        assertThat(SIM.commands).hasSize(2);
        ok("/connection/close",Map.of("id",id));
        assertThat(call(1,"admin","/application/delete",Map.of("id",id)).path("code").asInt()).isEqualTo(409);
    }
    @Test void uncertainResponseAndInterruptedProcessRemainFencedAcrossReconnection()throws Exception {
        long id=create();ok("/agv/navigation/enable",Map.of("appId",id));SIM.mode="timeout";
        var cmd=command(id,"request-timeout");var result=ok("/agv/navigation/send",cmd);
        assertThat(result.path("status").asText()).isEqualTo("unknown");assertThat(result.path("sent").asBoolean()).isFalse();
        ok("/connection/reconnect",Map.of("id",id));
        assertThat(ok("/agv/navigation/send",cmd)).isEqualTo(result);assertThat(SIM.commands).hasSize(1);
        // Represents the durable state left by termination after admission and before response persistence.
        jdbc.update("update wcs_agv_navigation_command set status='sending' where app_id=?",id);
        assertThat(ok("/agv/navigation/send",cmd).path("status").asText()).isEqualTo("sending");
        assertThat(SIM.commands).hasSize(1);
        assertThat(call(1,"admin","/agv/navigation/send",command(id,"request-new-one")).path("code").asInt()).isEqualTo(409);
        ok("/agv/navigation/acknowledge",Map.of("appId",id,"requestId","request-timeout"));
    }
    @Test void failedLiftBlocksMotionAndOffStationLocationUsesCurrentPosition()throws Exception {
        long id=create();
        SIM.mode="failed-lift";
        assertThat(call(1,"admin","/agv/navigation/send",command(id,"failed-lift")).path("code").asInt()).isEqualTo(409);
        assertThat(SIM.commands).isEmpty();
        SIM.mode="ok";
        SIM.currentStation="";
        assertThat(ok("/agv/navigation/send",command(id,"off-station")).path("sent").asBoolean()).isTrue();
        assertThat(SIM.commands).containsExactly(Map.of("id","测试站点","source_id","SELF_POSITION"));
    }
    @Test void movingVehicleBadIpAndStaleRevisionNeverSend()throws Exception {
        long id=create();ok("/agv/navigation/enable",Map.of("appId",id));
        var app=(ObjectNode)ok("/application/detail",Map.of("id",id));((ObjectNode)app.path("conn_params")).put("ip","invalid");
        assertThat(call(1,"admin","/application/update",app).path("code").asInt()).isEqualTo(4223);
        var cmd=new HashMap<>(command(id,"request-moving"));SIM.moving=true;
        assertThat(call(1,"admin","/agv/navigation/send",cmd).path("code").asInt()).isEqualTo(409);
        SIM.moving=false;cmd.put("configurationEpoch",-1);
        assertThat(call(1,"admin","/agv/navigation/send",cmd).path("code").asInt()).isEqualTo(409);
        assertThat(SIM.commands).isEmpty();
    }
    @Test void obstacleDuringRunningNavigationClearsAndSame3051Completes() throws Exception {
        long app=create(1200);SIM.mode="hold";SIM.reportsTaskId=true;
        String run=start(navigationProgram(app,4000));waiting(run);
        SIM.blocked=true;
        long waitUntil=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(4);
        JsonNode row;
        do{row=ok("/program/detail",Map.of("runId",run));if("WAITING_RECOVERY".equals(row.path("protocol_operation").path("phase").asText()))break;Thread.sleep(40);}while(System.nanoTime()<waitUntil);
        assertThat(row.path("protocol_operation").path("phase").asText()).as(row.toString()).isEqualTo("WAITING_RECOVERY");
        assertThat(SIM.commands).hasSize(1);assertThat(SIM.cancellations).isEmpty();
        SIM.blocked=false;SIM.mode="journey";SIM.currentStation="AP17";SIM.moving=false;
        var done=awaitProgram(run);assertThat(done.path("state").asText()).as(done.toString()).isEqualTo("completed");
        assertThat(SIM.commands).extracting(packet3051->packet3051.get("id")).containsExactly("AP17");assertThat(done.path("parameters").path("next").asBoolean()).isTrue();
    }
    @Test void jsProgramNavigatesThroughRealSrcFramesAndPropagatesNativeRejection()throws Exception {
        long id=create();var enabled=ok("/agv/navigation/enable",Map.of("appId",id));
        var node=Map.of("id","navigate","type","PROTOCOL","appId",id,"protocolId",enabled.path("protocolId").asLong(),"operation","execute","timeoutMs",10000,
                "inputs",Map.of("nav_station","AP17"),"outputs",Map.of("ret_code","task.receipt"),"completionOutputs",Map.of("current_station","task.station","arrived","task.arrived"));
        var program=ok("/program/save",Map.of("name","SRC任务程序","definition",Map.of("nodes",List.of(node))));
        SIM.mode="journey";
        var run=ok("/program/start",Map.of("programId",program.path("id").asText(),"requestId",UUID.randomUUID().toString()));
        var done=awaitProgram(run.path("id").asText());
        assertThat(done.path("state").asText()).as(done.toString()).isEqualTo("completed");
        assertThat(done.path("parameters").path("station").asText()).isEqualTo("AP17");assertThat(SIM.commands).extracting(packet3051->packet3051.get("id")).containsExactly("AP17");
        assertThat(done.path("parameters").path("receipt").asInt()).isZero();assertThat(done.path("parameters").path("arrived").asBoolean()).isTrue();
        assertThat(SIM.stateApis).contains(1050);
        assertThat(jdbc.queryForObject("select count(*) from wcs_program_app_lease where app_id=?",Long.class,id)).isZero();
        SIM.mode="reject";
        run=ok("/program/start",Map.of("programId",program.path("id").asText(),"requestId",UUID.randomUUID().toString()));done=awaitProgram(run.path("id").asText());
        assertThat(done.path("state").asText()).isEqualTo("failed");assertThat(done.path("error_code").asText()).isEqualTo("60002");assertThat(done.path("error_source").asText()).isEqualTo("application");
        assertThat(jdbc.queryForObject("select count(*) from wcs_program_app_lease where app_id=?",Long.class,id)).isZero();
    }
    JsonNode navigationProgram(long app,long timeout)throws Exception {
        return navigationProgram(app,timeout,"AP17");
    }
    JsonNode navigationProgram(long app,long timeout,String station)throws Exception {
        long revision=ok("/agv/navigation/enable",Map.of("appId",app)).path("protocolId").asLong();
        return ok("/program/save",Map.of("name","导航终态测试","storage","local","definition",Map.of("nodes",List.of(
            Map.of("id","navigate","type","PROTOCOL","appId",app,"protocolId",revision,"operation","execute","timeoutMs",timeout,"navigationTimeoutMs",timeout,
                "inputs",Map.of("nav_station",station),"completionOutputs",Map.of("current_station","task.station","arrived","task.arrived")),
            Map.of("id","next","type","SET","target","task.next","value",true)))));
    }
    @Test void owningProgramCanRepeatNavigationWhileConfigurationAndOtherSendersRemainBlocked()throws Exception {
        long app=create(),revision=ok("/agv/navigation/enable",Map.of("appId",app)).path("protocolId").asLong();
        var steps=new ArrayList<Map<String,Object>>();
        for(String station:List.of("AP0","AP12"))steps.add(Map.of("id",station,"type","PROTOCOL","appId",app,"protocolId",revision,"operation","execute",
                "inputs",Map.of("nav_station",station),"completionOutputs",Map.of("current_station","task.station")));
        var repeat=Map.of("id","repeat","type","REPEAT","repeatMode","count","repeatCount",3,"children",steps);
        var program=ok("/program/save",Map.of("name","往返测试","storage","local","definition",Map.of("nodes",List.of(repeat))));
        SIM.mode="hold";String run=start(program),other=null;
        try {
            var active=waiting(run);assertThat(active.path("current_node").asText()).isEqualTo("AP0");
            assertThat(SIM.commands).extracting(packet3051->packet3051.get("id")).containsExactly("AP0");
            long protocol=revision;
            var before=ok("/protocol/detail",Map.of("id",protocol));var change=(ObjectNode)before.deepCopy();change.put("version","guard-check");
            var blocked=call(1,"admin","/protocol/update",change);
            assertThat(blocked.path("code").asInt()).isEqualTo(409);
            assertThat(ok("/protocol/detail",Map.of("id",protocol))).isEqualTo(before);
            assertThat(call(1,"admin","/agv/navigation/send",command(app,"manual-during-program")).path("code").asInt()).isEqualTo(409);
            other=start(program);JsonNode queued=null;
            for(int i=0;i<60;i++){queued=ok("/program/detail",Map.of("runId",other));if(queued.path("state").asText().equals("waiting_application"))break;Thread.sleep(30);}
            assertThat(queued.path("state").asText()).isEqualTo("waiting_application");assertThat(SIM.commands).hasSize(1);
            ok("/program/control",Map.of("runId",other,"action","stop"));awaitProgram(other);
            assertThat(SIM.cancellations).isEmpty();
            SIM.mode="journey";SIM.moving=false;
            var done=awaitProgram(run);assertThat(done.path("state").asText()).as(done.toString()).isEqualTo("completed");
            assertThat(done.path("parameters").path("station").asText()).isEqualTo("AP12");
            assertThat(SIM.commands).extracting(packet3051->packet3051.get("id")).containsExactly("AP0","AP12","AP0","AP12","AP0","AP12");
            assertThat(done.path("leases")).isEmpty();
            assertThat(jdbc.queryForObject("select count(*) from wcs_agv_navigation_command where app_id=? and acknowledged_at is null",Long.class,app)).isZero();
        } finally {
            for(String id:other==null?List.of(run):List.of(run,other))if(ok("/program/detail",Map.of("runId",id)).path("finished_at").isNull()){
                ok("/program/control",Map.of("runId",id,"action","stop"));awaitProgram(id);
            }
        }
    }
    @Test void publishedStackerInputTaskCanDriveOnlyAgvRoundTrips(
            @Autowired ProtocolService protocols, @Autowired ApplicationMapper apps,
            @Autowired OpenProgramService openPrograms) throws Exception {
        var caller=PublishedDeviceFixtures.ensure(protocols,apps,4L,"none");
        long agv=create(), revision=ok("/agv/navigation/enable",Map.of("appId",agv)).path("protocolId").asLong();
        var legs=new ArrayList<Map<String,Object>>();
        for(String station:List.of("AP12","AP0")) {
            legs.add(Map.of("id",station,"type","PROTOCOL","operation","execute","appId",agv,"protocolId",revision,
                    "inputs",Map.of("nav_station",station)));
        }
        var repeat=Map.of("id","roundtrip","type","REPEAT","repeatMode","count","repeatCount",3,"children",legs);
        var task=Map.of("id","task","type","TASK","ownerAppId",caller.getId(),"protocolMode","stacker",
                "protocolCode","stacker","protocolId",caller.getProtocol_id(),"taskCode","ROUNDTRIP","children",List.of(repeat));
        var saved=ok("/program/save",Map.of("name","AGV 往返任务","storage","local","definition",Map.of("nodes",List.of(task))));
        var published=ok("/program/task/publish",Map.of("programId",saved.path("id").asText()));
        var input=Map.<String,Object>of("taskCode","ROUNDTRIP","taskVersion",published.path("taskVersion").asLong(),
                "clientTaskNo",UUID.randomUUID().toString(),"parameters",PublishedDeviceFixtures.stackerPayload());
        SIM.mode="journey";
        var owner=new OpenProgramService.Caller(1,caller.getId());
        String runId=(String)openPrograms.invoke(owner,input).get("runId");
        var done=awaitProgram(runId);
        assertThat(done.path("state").asText()).as(done.toString()).isEqualTo("completed");
        assertThat(openPrograms.invoke(owner,input)).containsEntry("runId",runId).containsEntry("status","COMPLETED");
        assertThat(SIM.commands).extracting(packet3051->packet3051.get("id")).containsExactly("AP12","AP0","AP12","AP0","AP12","AP0");
    }
    @Test void stopSendsCancelWhileNavigationAcknowledgementIsStillPending() throws Exception {
        long app=create(3000);
        var program=navigationProgram(app,15000);
        SIM.mode="hold-noack";
        String id=start(program);
        for (int i=0;i<100 && !SIM.moving;i++) Thread.sleep(20);
        assertThat(SIM.moving).isTrue();
        var stop=Map.of("runId",id,"action","stop");
        assertThat(ok("/program/control",stop).path("state").asText()).isEqualTo("stopping");
        ok("/program/control",stop);
        for (int i=0;i<60 && SIM.moving;i++) Thread.sleep(20);
        assertThat(SIM.cancellations).containsExactly(0);
        assertThat(SIM.moving).isFalse();
        assertThat(SIM.currentStation).isEqualTo("AP0");
        assertThat(ok("/agv/navigation/state",Map.of("appId",app)).path("lastCommand").path("status").asText()).isEqualTo("sending");
        var done=awaitProgram(id);
        assertThat(done.path("state").asText()).as(done.toString()).isEqualTo("cancelled");
        assertThat(done.path("current_node").asText()).isEqualTo("navigate");
        assertThat(done.path("parameters").has("next")).isFalse();
        assertThat(done.path("events").findValuesAsText("type")).contains("protocolStopped");
        assertThat(done.path("leases")).isEmpty();
        assertThat(ok("/agv/navigation/state",Map.of("appId",app)).path("lastCommand").path("needsAcknowledgement").asBoolean()).isFalse();
        assertThat(SIM.commands).extracting(packet3051->packet3051.get("id")).containsExactly("AP17");
    }

    @Test void businessFailureIsVisibleWhileProtectiveStopIsStillUnconfirmed() throws Exception {
        long app=create(5000);SIM.mode="hold";String id=start(navigationProgram(app,5000));
        waiting(id);var gate=new java.util.concurrent.CountDownLatch(1);SIM.allowCancelReply=gate;
        try {
            SIM.emergency=true;
            for(int i=0;i<100 && SIM.cancellations.isEmpty();i++)Thread.sleep(25);
            assertThat(SIM.cancellations).hasSize(1);assertThat(SIM.moving).isTrue();
            var visible=ok("/program/detail",Map.of("runId",id));
            assertThat(visible.path("state").asText()).isEqualTo("failed");
            assertThat(visible.path("fault").path("rawCode").asText()).isEqualTo("AGV_EMERGENCY_STOP");
            assertThat(visible.path("physicalDisposition").asText()).isEqualTo("RECONCILIATION_REQUIRED");
            assertThat(jdbc.queryForObject("select count(*) from wcs_program_run where id=? and finished_at is null",Long.class,id)).isOne();
            assertThat(visible.path("leases")).hasSize(1);
            assertThat(visible.path("parameters").has("next")).isFalse();
        } finally {gate.countDown();SIM.emergency=false;}
        for(int i=0;i<120 && jdbc.queryForObject("select count(*) from wcs_program_run where id=? and finished_at is null",Long.class,id)>0;i++)Thread.sleep(50);
        assertThat(SIM.commands).hasSize(1);
    }
    @Test void pausesOnDeviceAndContinuesSameNavigationAfterItsOriginalDeadline() throws Exception {
        long app=create();
        var program=navigationProgram(app,2400);
        SIM.mode="hold";
        String id=start(program);
        waiting(id);
        ok("/program/control",Map.of("runId",id,"action","pause"));
        var paused=awaitState(id,"paused");
        assertThat(paused.path("current_node").asText()).isEqualTo("navigate");
        assertThat(paused.path("leases")).hasSize(1);
        assertThat(SIM.pauses).containsExactly(0);
        assertThat(SIM.moving).isFalse();
        assertThat(SIM.currentStation).isEqualTo("AP0");
        Thread.sleep(2500);
        assertThat(ok("/program/detail",Map.of("runId",id)).path("parameters").has("next")).isFalse();
        awaitState(id,"paused");
        ok("/program/control",Map.of("runId",id,"action","resume"));
        awaitState(id,"waiting_navigation");
        assertThat(SIM.resumes).containsExactly(0);
        assertThat(SIM.moving).isTrue();
        SIM.currentStation="AP17";
        SIM.moving=false;
        SIM.taskStatus=4;
        var done=awaitProgram(id);
        assertThat(done.path("state").asText()).as(done.toString()).isEqualTo("completed");
        assertThat(done.path("parameters").path("next").asBoolean()).isTrue();
        assertThat(SIM.commands).extracting(packet3051->packet3051.get("id")).containsExactly("AP17");
    }

    @Test void stopCancelsPausedNavigationWithoutContinuingIt() throws Exception {
        long app=create();
        var program=navigationProgram(app,10000);
        SIM.mode="hold";
        String id=start(program);
        waiting(id);
        ok("/program/control",Map.of("runId",id,"action","pause"));
        awaitState(id,"paused");
        ok("/program/control",Map.of("runId",id,"action","stop"));
        var done=awaitProgram(id);
        assertThat(done.path("state").asText()).as(done.toString()).isEqualTo("cancelled");
        assertThat(done.path("leases")).isEmpty();
        assertThat(done.path("parameters").has("next")).isFalse();
        assertThat(SIM.cancellations).containsExactly(0);
        assertThat(SIM.resumes).isEmpty();
        assertThat(SIM.commands).hasSize(1);
    }

    private JsonNode awaitState(String id,String state) throws Exception {
        JsonNode last=null;
        long deadline=System.nanoTime()+Duration.ofSeconds(5).toNanos();
        while (System.nanoTime()<deadline) {
            last=ok("/program/detail",Map.of("runId",id));
            if (state.equals(last.path("state").asText())) return last;
            if (!last.path("finished_at").isNull()) break;
            Thread.sleep(50);
        }
        throw new AssertionError("Expected "+state+": "+last);
    }

    @Test void stopRejectionPreservesNativeCodeAndCurrentOccupation() throws Exception {
        long app=create();
        var program=navigationProgram(app,15000);
        SIM.mode="hold";
        SIM.cancelError=40020;
        String id=start(program);
        waiting(id);
        ok("/program/control",Map.of("runId",id,"action","stop"));
        var done=awaitProgram(id);
        assertThat(SIM.cancellations).containsExactly(0);
        assertThat(SIM.moving).isTrue();
        assertThat(done.path("state").asText()).isEqualTo("failed");
        assertThat(done.path("error_code").asText()).isEqualTo("40020");
        assertThat(done.path("error_source").asText()).isEqualTo("application");
        assertThat(done.path("leases").get(0).path("uncertain").asBoolean()).isTrue();
        assertThat(ok("/agv/navigation/state",Map.of("appId",app)).path("lastCommand").path("needsAcknowledgement").asBoolean()).isTrue();
        assertThat(done.path("parameters").has("next")).isFalse();
    }

    @Test void stopReceiptWithoutPhysicalStopDoesNotReleaseOccupation() throws Exception {
        long app=create();
        var program=navigationProgram(app,15000);
        SIM.mode="hold";
        SIM.keepMovingAfterCancel=true;
        String id=start(program);
        waiting(id);
        ok("/program/control",Map.of("runId",id,"action","stop"));
        var done=awaitProgram(id);
        assertThat(SIM.cancellations).containsExactly(0);
        assertThat(SIM.moving).isTrue();
        assertThat(done.path("state").asText()).isEqualTo("failed");
        assertThat(done.path("error_code").asText()).isEqualTo("APPLICATION_STOP_UNCONFIRMED");
        assertThat(done.path("leases").get(0).path("uncertain").asBoolean()).isTrue();
        assertThat(done.path("parameters").has("next")).isFalse();
    }
    @Test void oldNavigationLockRejectsBeforeSendWithoutRetainingNewProgramLease()throws Exception {
        long app=create();var program=navigationProgram(app,5000);
        var prior=ok("/agv/navigation/send",command(app,"old-command-before-program"));
        assertThat(prior.path("status").asText()).isEqualTo("accepted");
        var done=awaitProgram(start(program));
        assertThat(done.path("state").asText()).isEqualTo("failed");
        assertThat(done.path("error_code").asText()).isEqualTo("409");
        assertThat(done.path("error_source").asText()).isEqualTo("engine");
        assertThat(done.path("parameters").has("next")).isFalse();
        assertThat(SIM.commands).extracting(packet3051->packet3051.get("id")).containsExactly("测试站点");
        assertThat(jdbc.queryForObject("select count(*) from wcs_agv_navigation_command where app_id=?",Long.class,app)).isOne();
        assertThat(jdbc.queryForObject("select count(*) from wcs_program_app_lease where app_id=?",Long.class,app)).isZero();
        assertThat(ok("/agv/navigation/state",Map.of("appId",app)).path("lastCommand")).isEqualTo(prior);
        ok("/agv/navigation/acknowledge",Map.of("appId",app,"requestId","old-command-before-program"));
        SIM.mode="journey";
        assertThat(awaitProgram(start(program)).path("state").asText()).isEqualTo("completed");
        assertThat(SIM.commands).extracting(packet3051->packet3051.get("id")).containsExactly("测试站点","AP17");
    }
    String orphanNavigation(long app)throws Exception {
        ok("/agv/navigation/enable",Map.of("appId",app));String request="orphan-"+UUID.randomUUID();
        var cmd=new LinkedHashMap<>(command(app,request));cmd.put("stationName","CP18");SIM.mode="hold";
        assertThat(ok("/agv/navigation/send",cmd).path("status").asText()).isEqualTo("accepted");
        SIM.currentStation="CP18";SIM.targetStation="CP18";SIM.moving=false;
        jdbc.update("update wcs_agv_navigation_command set created_at=created_at-5000,received_at=received_at-5000 where app_id=? and request_id=?",app,request);
        assertThat(jdbc.queryForObject("select count(*) from wcs_program_app_lease where app_id=?",Long.class,app)).isZero();
        return request;
    }
    @Test void programReconcilesAnIdleOrphanCommandBeforeSendingOnlyTheNewNavigation()throws Exception {
        long app=create();var program=navigationProgram(app,10000);String old=orphanNavigation(app);SIM.mode="journey";
        var done=awaitProgram(start(program));assertThat(done.path("state").asText()).as(done.toString()).isEqualTo("completed");
        assertThat(SIM.commands).extracting(packet3051->packet3051.get("id")).containsExactly("CP18","AP17");
        assertThat(done.path("parameters").path("station").asText()).isEqualTo("AP17");assertThat(done.path("leases")).isEmpty();
        assertThat(jdbc.queryForObject("select acknowledged_at from wcs_agv_navigation_command where app_id=? and request_id=?",Long.class,app,old)).isNotNull();
        assertThat(jdbc.queryForObject("select status from wcs_agv_navigation_command where app_id=? and request_id=?",String.class,app,old)).isEqualTo("accepted");
        assertThat(done.path("events").findValuesAsText("type")).contains("applicationReconciled");
        assertThat(done.path("events").findValuesAsText("source")).contains("navigation_command");
    }
    @Test void manualNavigationAlsoReconcilesAnIdleOrphanWithoutReplayingIt()throws Exception {
        long app=create();String old=orphanNavigation(app);SIM.mode="journey";
        var cmd=new LinkedHashMap<>(command(app,"manual-after-orphan"));cmd.put("stationName","AP17");
        var result=ok("/agv/navigation/send",cmd);assertThat(result.path("status").asText()).isEqualTo("accepted");
        assertThat(result.path("reconciliation").path("requestId").asText()).isEqualTo(old);
        assertThat(result.path("reconciliation").path("automaticResend").asBoolean()).isFalse();
        assertThat(SIM.commands).extracting(packet3051->packet3051.get("id")).containsExactly("CP18","AP17");
        for(int i=0;i<40 && SIM.moving;i++)Thread.sleep(30);
        ok("/agv/navigation/acknowledge",Map.of("appId",app,"requestId","manual-after-orphan"));
    }
    @Test void aDifferentProtocolsCompletedDestinationRetiresOldCp18BeforeTheNextProgram()throws Exception {
        long app=create();var program=navigationProgram(app,10000);String old=orphanNavigation(app);
        SIM.currentStation="AP0";SIM.targetStation="AP0";SIM.taskStatus=4;SIM.mode="journey";
        // The external/RM operation has completed at AP0, rather than at the old CP18 target.
        SIM.taskStatus=null;
        var done=awaitProgram(start(program));assertThat(done.path("state").asText()).as(done.toString()).isEqualTo("completed");
        assertThat(SIM.commands).extracting(packet3051->packet3051.get("id")).containsExactly("CP18","AP17");
        assertThat(jdbc.queryForObject("select acknowledged_at from wcs_agv_navigation_command where app_id=? and request_id=?",Long.class,app,old)).isNotNull();
        assertThat(done.path("events").toString()).contains("CP18","AP0","automaticResend");
    }
    @Test void explicitReadOnlyReconcileAcceptsAnotherProtocolsFinalStationWithoutSendingAnyAction()throws Exception {
        long app=create();String old=orphanNavigation(app);SIM.currentStation="AP12";SIM.targetStation="AP12";
        var state=ok("/agv/navigation/reconcile",Map.of("appId",app));
        assertThat(state.path("reconciliation").path("requestId").asText()).isEqualTo(old);
        assertThat(state.path("reconciliation").path("feedback").path("location").path("current_station").asText()).isEqualTo("AP12");
        assertThat(SIM.commands).extracting(packet3051->packet3051.get("id")).containsExactly("CP18");
    }
    @Test void reconciliationEndpointRetiresOnlyTheOldRecordWithoutSendingNavigation()throws Exception {
        long app=create();String old=orphanNavigation(app);
        assertThat(call(1,"viewer","/agv/navigation/reconcile",Map.of("appId",app)).path("code").asInt()).isEqualTo(403);
        assertThat(call(2,"admin","/agv/navigation/reconcile",Map.of("appId",app)).path("code").asInt()).isEqualTo(404);
        var result=ok("/agv/navigation/reconcile",Map.of("appId",app));
        assertThat(result.path("lastCommand").path("needsAcknowledgement").asBoolean()).isFalse();
        assertThat(result.path("reconciliation").path("requestId").asText()).isEqualTo(old);
        assertThat(SIM.commands).extracting(packet3051->packet3051.get("id")).containsExactly("CP18");
        assertThat(ok("/agv/navigation/reconcile",Map.of("appId",app)).path("reconciliation").isEmpty()).isTrue();
        assertThat(SIM.commands).hasSize(1);
    }
    @Test void justAcceptedNavigationCannotBeRetiredUsingAnUnchangedArrival()throws Exception {
        long app=create();String old=orphanNavigation(app);long now=System.currentTimeMillis();
        jdbc.update("update wcs_agv_navigation_command set created_at=?,received_at=? where app_id=? and request_id=?",now,now,app,old);
        assertThat(call(1,"admin","/agv/navigation/reconcile",Map.of("appId",app)).path("code").asInt()).isEqualTo(409);
        assertThat(jdbc.queryForObject("select acknowledged_at from wcs_agv_navigation_command where app_id=? and request_id=?",Long.class,app,old)).isNull();
        assertThat(SIM.commands).extracting(packet3051->packet3051.get("id")).containsExactly("CP18");
    }
    @Test void orphanCommandsStayLockedWhenMotionTargetEpochOrMultiplicityIsUnconfirmed()throws Exception {
        for(String reason:List.of("moving","target","epoch","multiple")) {
            SIM.commands.clear();SIM.expectedSources.clear();SIM.moving=false;SIM.currentStation="AP0";SIM.targetStation="AP0";
            long app=create();var program=navigationProgram(app,5000);String old=orphanNavigation(app);
            switch(reason) {
                case "moving" -> SIM.moving=true;
                case "target" -> {SIM.currentStation="AP0";SIM.targetStation="AP12";}
                case "epoch" -> jdbc.update("update wcs_agv_navigation_command set configuration_epoch=configuration_epoch+1 where app_id=? and request_id=?",app,old);
                case "multiple" -> jdbc.update("insert into wcs_agv_navigation_command(app_id,protocol_revision_id,configuration_epoch,request_id,station_name,status,message,created_at,creator,tenant_id) select app_id,protocol_revision_id,configuration_epoch,?,station_name,status,message,created_at-1,creator,tenant_id from wcs_agv_navigation_command where app_id=? and request_id=?","second-"+old,app,old);
            }
            var done=awaitProgram(start(program));assertThat(done.path("state").asText()).as(reason+done).isEqualTo("failed");
            assertThat(done.path("error_code").asText()).isEqualTo("409");assertThat(done.path("leases")).isEmpty();
            assertThat(SIM.commands).extracting(packet3051->packet3051.get("id")).containsExactly("CP18");
            assertThat(jdbc.queryForObject("select acknowledged_at from wcs_agv_navigation_command where app_id=? and request_id=?",Long.class,app,old)).isNull();
        }
    }
    @Test void busyVehicleRejectedBeforeAdmissionDoesNotRetainLeaseOrCreateCommand()throws Exception {
        long app=create();var program=navigationProgram(app,5000);SIM.moving=true;
        var done=awaitProgram(start(program));
        assertThat(done.path("state").asText()).isEqualTo("failed");
        assertThat(done.path("error_code").asText()).isEqualTo("409");
        assertThat(done.path("message").asText()).contains("车辆正在执行任务");
        assertThat(SIM.commands).isEmpty();
        assertThat(jdbc.queryForObject("select count(*) from wcs_agv_navigation_command where app_id=?",Long.class,app)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from wcs_program_app_lease where app_id=?",Long.class,app)).isZero();
    }
    @Test void lostNavigationAcknowledgementRetainsLeaseAndDoesNotReplay()throws Exception {
        long app=create();var program=navigationProgram(app,60000);SIM.mode="timeout";
        var done=awaitProgram(start(program));
        assertThat(done.path("state").asText()).isEqualTo("failed");
        assertThat(done.path("error_code").asText()).isEqualTo("AGV_SEND_UNKNOWN");
        assertThat(done.path("error_source").asText()).isEqualTo("engine");
        assertThat(done.path("parameters").has("next")).isFalse();
        assertThat(done.path("leases").size()).isEqualTo(1);
        assertThat(done.path("leases").get(0).path("uncertain").asBoolean()).isTrue();
        var command=ok("/agv/navigation/state",Map.of("appId",app)).path("lastCommand");
        assertThat(command.path("status").asText()).isEqualTo("unknown");
        assertThat(command.path("needsAcknowledgement").asBoolean()).isTrue();
        assertThat(jdbc.queryForObject("select count(*) from wcs_agv_navigation_command where app_id=?",Long.class,app)).isOne();
        assertThat(jdbc.queryForObject("select count(*) from wcs_program_app_lease where app_id=?",Long.class,app)).isOne();
        assertThat(SIM.commands).extracting(packet3051->packet3051.get("id")).containsExactly("AP17");
        var blocked=awaitProgram(start(program));
        assertThat(blocked.path("error_code").asText()).isEqualTo("APPLICATION_RECONCILIATION_REQUIRED");
        assertThat(blocked.path("finished_at").asLong()-blocked.path("started_at").asLong()).isLessThan(10000);
        assertThat(blocked.path("leases")).isEmpty();
        assertThat(blocked.path("events").toString()).contains("blockingRunId",done.path("id").asText());
        assertThat(SIM.commands).extracting(packet3051->packet3051.get("id")).containsExactly("AP17");
        assertThat(jdbc.queryForObject("select count(*) from wcs_program_app_lease where app_id=?",Long.class,app)).isOne();
    }
    String start(JsonNode program)throws Exception {return ok("/program/start",Map.of("programId",program.path("id").asText(),"requestId",UUID.randomUUID().toString())).path("id").asText();}

    @Test void obstaclePersistsAcrossOperatorRetriesAndOnlyTheLatestRunHoldsTheFence() throws Exception {
        long app=create();
        var program=navigationProgram(app,10000,"AP12");
        String faultName="机器人被阻挡（本车维护）";
        var dictionary=ok("/fault-code/application/list",Map.of("id",app));
        var obstacle=(ObjectNode)dictionary.valueStream().filter(entry->entry.path("code").asInt()==52200)
                .findFirst().orElseThrow();
        obstacle.put("name",faultName);
        ok("/fault-code/update",obstacle);
        SIM.mode="hold";
        String original=start(program);
        waiting(original);
        SIM.blocked=true;
        SIM.errorCode=52200;
        var first=awaitProgram(original);
        var retry=awaitProgram(start(program));
        var nextRetry=awaitProgram(start(program));
        for(var result:List.of(first,retry,nextRetry)) {
            assertThat(result.path("error_code").asText()).isEqualTo("52200");
            assertThat(result.path("error_source").asText()).isEqualTo("application");
            assertThat(result.path("message").asText()).contains(faultName,"52200").doesNotContain("历史运行暂不能自动释放");
        }
        assertThat(ok("/program/detail",Map.of("runId",original)).path("leases")).isEmpty();
        assertThat(ok("/program/detail",Map.of("runId",retry.path("id").asText())).path("leases")).isEmpty();
        assertThat(nextRetry.path("leases")).hasSize(1);
        assertThat(jdbc.queryForObject("select run_id from wcs_program_app_lease where app_id=?",String.class,app))
                .isEqualTo(nextRetry.path("id").asText());
        var oldCommand=ok("/agv/navigation/state",Map.of("appId",app)).path("lastCommand");
        assertThat(oldCommand.path("needsAcknowledgement").asBoolean()).isTrue();
        var origin=nextRetry.path("snapshot").path("restartNavigationOrigins").path(String.valueOf(app));
        assertThat(origin.path("runId").asText()).isEqualTo(original);
        assertThat(origin.path("requestId").asText()).isEqualTo(oldCommand.path("requestId").asText());
        assertThat(nextRetry.path("leases").get(0).path("uncertain").asBoolean()).isTrue();
        assertThat(SIM.controlApis).containsExactly(3051);
        SIM.blocked=false;
        SIM.errorCode=0;
        SIM.moving=false;
        SIM.taskStatus=6;
        SIM.currentStation="";
        SIM.mode="journey";
        assertThat(ok("/program/detail",Map.of("runId",nextRetry.path("id").asText())).path("state").asText()).isEqualTo("failed");
        assertThat(SIM.controlApis).containsExactly(3051);
        var recovered=awaitProgram(start(program));
        assertThat(recovered.path("state").asText()).as(recovered.path("message").asText()).isEqualTo("completed");
        assertThat(recovered.path("leases")).isEmpty();
        assertThat(SIM.controlApis).containsExactly(3051,3051);
        assertThat(SIM.commands).extracting(packet3051->packet3051.get("id")).containsExactly("AP12","AP12");
    }

    @Test void freshNavigationWithOnlyObstacleSignalDoesNotInventAManufacturerCodeOrSendMotion() throws Exception {
        long app=create();
        var program=navigationProgram(app,10000);
        SIM.blocked=true;
        var result=awaitProgram(start(program));
        assertThat(result.path("error_code").asText()).isEqualTo("AGV_OBSTACLE_BLOCKED");
        assertThat(result.path("error_source").asText()).isEqualTo("engine");
        assertThat(result.path("message").asText()).contains("阻").doesNotContain("52200","历史运行暂不能自动释放");
        assertThat(result.path("leases")).isEmpty();
        assertThat(SIM.controlApis).isEmpty();
    }

    private String failDuringActiveNavigation(JsonNode program) throws Exception {
        SIM.mode="hold";
        String run=start(program);
        waiting(run);
        SIM.errorCode=52202;
        JsonNode failed=awaitProgram(run);
        assertThat(failed.path("error_code").asText()).isEqualTo("52202");
        assertThat(failed.path("leases").get(0).path("uncertain").asBoolean()).isTrue();
        assertThat(SIM.controlApis).containsExactly(3051);
        return run;
    }

    @Test void rerunCancelsItsOwnFailedNavigationBeforeStartingTheProgramAgain() throws Exception {
        long app=create();
        var program=navigationProgram(app,10000);
        SIM.reportsTaskId=true;
        String oldRun=failDuringActiveNavigation(program);
        SIM.errorCode=0;
        SIM.currentStation="";
        SIM.mode="journey";
        var click=Map.of("programId",program.path("id").asText(),"requestId",UUID.randomUUID().toString());
        String retry=ok("/program/start",click).path("id").asText();
        assertThat(ok("/program/start",click).path("id").asText()).isEqualTo(retry);
        var done=awaitProgram(retry);
        assertThat(done.path("state").asText()).as(done.path("message").asText()).isEqualTo("completed");
        assertThat(done.path("parameters").path("next").asBoolean()).isTrue();
        assertThat(done.path("leases")).isEmpty();
        assertThat(SIM.controlApis).containsExactly(3051,3003,3051);
        assertThat(SIM.commands).extracting(packet3051->packet3051.get("id")).containsExactly("AP17","AP17");
        var historical=ok("/program/detail",Map.of("runId",oldRun));
        assertThat(historical.path("error_code").asText()).isEqualTo("52202");
        assertThat(historical.path("leases")).isEmpty();
    }

    @Test void rerunAfterTheVehicleWasCancelledBetweenStationsSendsOnlyTheNewNavigation() throws Exception {
        long app=create();
        var program=navigationProgram(app,10000);
        failDuringActiveNavigation(program);
        SIM.errorCode=0;
        SIM.moving=false;
        SIM.currentStation="";
        SIM.targetStation="";
        SIM.taskStatus=6;
        SIM.mode="journey";
        var done=awaitProgram(start(program));
        assertThat(done.path("state").asText()).as(done.path("message").asText()).isEqualTo("completed");
        assertThat(SIM.controlApis).containsExactly(3051,3051);
        assertThat(done.path("leases")).isEmpty();
    }

    @Test void rerunCannotCancelAnotherProgramAnUnrelatedRouteOrAFaultedDevice() throws Exception {
        long app=create();
        var program=navigationProgram(app,10000);
        var other=navigationProgram(app,10000,"AP12");
        SIM.reportsTaskId=true;
        String oldRun=failDuringActiveNavigation(program);
        var faulted=awaitProgram(start(program));
        assertThat(faulted.path("state").asText()).isEqualTo("failed");
        assertThat(SIM.controlApis).containsExactly(3051);
        SIM.errorCode=0;
        SIM.blocked=true;
        var obstacle=awaitProgram(start(program));
        assertThat(obstacle.path("state").asText()).isEqualTo("failed");
        assertThat(obstacle.path("message").asText()).contains("阻");
        assertThat(SIM.controlApis).containsExactly(3051);
        SIM.blocked=false;
        SIM.emergency=true;
        var emergency=awaitProgram(start(program));
        assertThat(emergency.path("state").asText()).isEqualTo("failed");
        assertThat(emergency.path("message").asText()).contains("急停");
        assertThat(SIM.controlApis).containsExactly(3051);
        SIM.emergency=false;
        SIM.reportsObstacle=false;
        var missingObstacleFeedback=awaitProgram(start(program));
        assertThat(missingObstacleFeedback.path("state").asText()).isEqualTo("failed");
        assertThat(SIM.controlApis).containsExactly(3051);
        SIM.reportsObstacle=true;
        var manualCommand=call(1,"admin","/agv/navigation/send",command(app,"manual-while-prog-owns-navigation"));
        assertThat(manualCommand.path("code").asInt()).isEqualTo(409);
        assertThat(SIM.controlApis).containsExactly(3051);
        var unrelatedProgram=awaitProgram(start(other));
        assertThat(unrelatedProgram.path("state").asText()).isEqualTo("failed");
        assertThat(SIM.controlApis).containsExactly(3051);
        SIM.targetStation="AP12";
        var unrelatedRoute=awaitProgram(start(program));
        assertThat(unrelatedRoute.path("state").asText()).isEqualTo("failed");
        assertThat(SIM.controlApis).containsExactly(3051);
        SIM.targetStation="AP17";
        SIM.taskId=UUID.randomUUID().toString();
        var sameDestinationWithNewIdentity=awaitProgram(start(program));
        assertThat(sameDestinationWithNewIdentity.path("state").asText()).isEqualTo("failed");
        assertThat(SIM.controlApis).containsExactly(3051);
        assertThat(ok("/program/detail",Map.of("runId",oldRun)).path("leases")).isEmpty();
        assertThat(sameDestinationWithNewIdentity.path("leases")).hasSize(1);
    }

    @Test void rerunRequiresPhysicalStopAfterCancellationBeforeDispatching() throws Exception {
        long app=create();
        var program=navigationProgram(app,10000);
        SIM.reportsTaskId=true;
        String oldRun=failDuringActiveNavigation(program);
        SIM.errorCode=0;
        SIM.keepMovingAfterCancel=true;
        String retry=start(program);
        for(int i=0;i<150 && SIM.cancellations.isEmpty();i++)Thread.sleep(20);
        assertThat(SIM.cancellations).containsExactly(0);
        var anotherClick=call(1,"admin","/program/start",Map.of("programId",program.path("id").asText(),"requestId",UUID.randomUUID().toString()));
        assertThat(anotherClick.path("code").asInt()).as(anotherClick.toString()).isEqualTo(409);
        var done=awaitProgram(retry);
        assertThat(done.path("state").asText()).as(done.path("message").asText()).isEqualTo("failed");
        assertThat(SIM.controlApis).containsExactly(3051,3003);
        assertThat(ok("/program/detail",Map.of("runId",oldRun)).path("leases")).isEmpty();
        assertThat(done.path("leases")).hasSize(1);
        var stillRunning=awaitProgram(start(program));
        assertThat(stillRunning.path("state").asText()).isEqualTo("failed");
        assertThat(SIM.controlApis).containsExactly(3051,3003);
        SIM.taskStatus=6;
        SIM.moving=false;
        SIM.currentStation="";
        SIM.mode="journey";
        var stoppedLater=awaitProgram(start(program));
        assertThat(stoppedLater.path("state").asText()).as(stoppedLater.path("message").asText()).isEqualTo("completed");
        assertThat(SIM.controlApis).containsExactly(3051,3003,3051);
    }

    @Test void rerunReportsTheControllersNewRejectionAfterRecoveringTheOldNavigation() throws Exception {
        long app=create();
        var program=navigationProgram(app,10000);
        SIM.reportsTaskId=true;
        String oldRun=failDuringActiveNavigation(program);
        SIM.errorCode=0;
        SIM.mode="reject";
        var done=awaitProgram(start(program));
        assertThat(done.path("state").asText()).isEqualTo("failed");
        assertThat(done.path("error_code").asText()).isEqualTo("60002");
        assertThat(done.path("error_source").asText()).isEqualTo("application");
        assertThat(SIM.controlApis).containsExactly(3051,3003,3051);
        assertThat(ok("/program/detail",Map.of("runId",oldRun)).path("error_code").asText()).isEqualTo("52202");
    }

    @Test void sameStationAloneCannotAuthorizeCancellationOfAnActiveNavigation() throws Exception {
        long app=create();
        var program=navigationProgram(app,10000);
        String oldRun=failDuringActiveNavigation(program);
        SIM.errorCode=0;
        var retry=awaitProgram(start(program));
        assertThat(retry.path("state").asText()).isEqualTo("failed");
        assertThat(SIM.controlApis).containsExactly(3051);
        assertThat(ok("/program/detail",Map.of("runId",oldRun)).path("leases")).isEmpty();
        assertThat(retry.path("leases")).hasSize(1);
    }

    private JsonNode requestStationaryNavigationConfirmation(JsonNode program,long app) throws Exception {
        SIM.errorCode=0;
        SIM.moving=false;
        SIM.taskStatus=2;
        SIM.currentStation="";
        var failed=awaitProgram(start(program));
        assertThat(failed.path("state").asText()).isEqualTo("failed");
        assertThat(SIM.controlApis).containsExactly(3051);
        for(JsonNode event:failed.path("events")) {
            JsonNode confirmation=event.path("detail").path("evidence").path("navigationRestartConfirmation");
            if(!confirmation.isObject())continue;
            assertThat(confirmation.path("appId").asLong()).isEqualTo(app);
            assertThat(confirmation.path("stationName").asText()).isEqualTo("AP17");
            assertThat(confirmation.path("token").asText()).isNotBlank();
            return confirmation;
        }
        throw new AssertionError("缺少 WCS 人工确认信息：" + failed.path("message").asText());
    }

    @Test void operatorCanConfirmAStationaryLegacyNavigationInWcsAndRestartItOnce() throws Exception {
        long app=create();
        var program=navigationProgram(app,10000);
        SIM.viaStation="LM1";
        String oldRun=failDuringActiveNavigation(program);
        var confirmation=requestStationaryNavigationConfirmation(program,app);
        var click=Map.of("programId",program.path("id").asText(),"requestId",UUID.randomUUID().toString(),
                "navigationRestartConfirmation",confirmation.path("token").asText());
        SIM.mode="journey";
        String run=ok("/program/start",click).path("id").asText();
        assertThat(ok("/program/start",click).path("id").asText()).isEqualTo(run);
        var done=awaitProgram(run);
        assertThat(done.path("state").asText()).as(done.path("message").asText()).isEqualTo("completed");
        assertThat(SIM.controlApis).containsExactly(3051,3003,3051);
        var replay=new LinkedHashMap<String,Object>(click);
        replay.put("requestId",UUID.randomUUID().toString());
        assertThat(call(1,"admin","/program/start",replay).path("code").asInt()).isEqualTo(409);
        assertThat(SIM.controlApis).containsExactly(3051,3003,3051);
        var historical=ok("/program/detail",Map.of("runId",oldRun));
        assertThat(historical.path("error_code").asText()).isEqualTo("52202");
        assertThat(historical.path("leases")).isEmpty();
    }

    @Test void operatorConfirmationCannotCancelAChangedRouteOnALegacyVehicle() throws Exception {
        long app=create();
        var program=navigationProgram(app,10000);
        SIM.viaStation="LM1";
        String oldRun=failDuringActiveNavigation(program);
        var confirmation=requestStationaryNavigationConfirmation(program,app);
        SIM.unfinishedPath=List.of("LM2","AP17");
        var click=Map.of("programId",program.path("id").asText(),"requestId",UUID.randomUUID().toString(),
                "navigationRestartConfirmation",confirmation.path("token").asText());
        var reply=call(1,"admin","/program/start",click);
        if(reply.path("isSuccess").asBoolean()) {
            var failed=awaitProgram(reply.path("data").path("id").asText());
            assertThat(failed.path("state").asText()).isEqualTo("failed");
        } else {
            assertThat(reply.path("code").asInt()).isEqualTo(409);
        }
        assertThat(SIM.controlApis).containsExactly(3051);
        assertThat(ok("/program/detail",Map.of("runId",oldRun)).path("leases")).isEmpty();
        assertThat(jdbc.queryForObject("select count(*) from wcs_program_app_lease where app_id=? and uncertain=true",Long.class,app)).isOne();
    }

    @Test void legacyVehicleStillNavigatingAfterConfirmedCancelDoesNotPromptOrCancelAgain() throws Exception {
        long app=create();
        var program=navigationProgram(app,10000);
        SIM.viaStation="LM1";
        String oldRun=failDuringActiveNavigation(program);
        var confirmation=requestStationaryNavigationConfirmation(program,app);
        SIM.keepMovingAfterCancel=true;
        var click=Map.of("programId",program.path("id").asText(),"requestId",UUID.randomUUID().toString(),
                "navigationRestartConfirmation",confirmation.path("token").asText());
        String retry=ok("/program/start",click).path("id").asText();
        assertThat(awaitProgram(retry).path("state").asText()).isEqualTo("failed");
        var stillNavigating=awaitProgram(start(program));
        assertThat(stillNavigating.path("state").asText()).isEqualTo("failed");
        assertThat(stillNavigating.path("events").findValues("navigationRestartConfirmation")).isEmpty();
        assertThat(SIM.controlApis).containsExactly(3051,3003);
        assertThat(ok("/program/detail",Map.of("runId",oldRun)).path("leases")).isEmpty();
        assertThat(stillNavigating.path("leases")).hasSize(1);
    }

    @Test void stationlessCancellationNeedsAnExplicitlyEmptyRoute() throws Exception {
        long app=create();
        var program=navigationProgram(app,10000);
        String oldRun=failDuringActiveNavigation(program);
        SIM.errorCode=0;
        SIM.moving=false;
        SIM.currentStation="";
        SIM.targetStation="";
        SIM.taskStatus=6;
        SIM.unfinishedPath=List.of("AP17");
        assertThat(awaitProgram(start(program)).path("state").asText()).isEqualTo("failed");
        SIM.unfinishedPath=null;
        var missingPath=awaitProgram(start(program));
        assertThat(missingPath.path("state").asText()).isEqualTo("failed");
        assertThat(SIM.controlApis).containsExactly(3051);
        assertThat(ok("/program/detail",Map.of("runId",oldRun)).path("leases")).isEmpty();
        assertThat(missingPath.path("leases")).hasSize(1);
    }
    @Test void manualRerunReconcilesOldCommunicationFailureAfterFreshIdleRecovery()throws Exception {
        long app=create();var program=navigationProgram(app,10000);SIM.mode="hold";SIM.silentAfterCommand=1;
        var failed=awaitProgram(start(program));String previous=failed.path("id").asText();
        assertThat(failed.path("error_code").asText()).isEqualTo("4222");
        assertThat(failed.path("leases").get(0).path("uncertain").asBoolean()).isTrue();
        var oldCommand=ok("/agv/navigation/state",Map.of("appId",app)).path("lastCommand");
        var disconnected=awaitProgram(start(program));
        assertThat(disconnected.path("error_code").asText()).isEqualTo("APPLICATION_RECONCILIATION_REQUIRED");
        assertThat(SIM.commands).hasSize(1);
        SIM.silentAfterCommand=0;SIM.moving=false;SIM.taskStatus=0;SIM.targetStation="";Thread.sleep(2100);
        ok("/connection/reconnect",Map.of("id",app));assertThat(SIM.commands).hasSize(1);
        String retry=start(program);
        for(int i=0;i<150 && SIM.commands.size()<2;i++)Thread.sleep(20);
        assertThat(SIM.commands).hasSize(2);
        SIM.taskStatus=2;waiting(retry);
        SIM.currentStation="AP17";SIM.moving=false;SIM.taskStatus=4;
        var done=awaitProgram(retry);
        assertThat(done.path("state").asText()).as(done.toString()).isEqualTo("completed");
        assertThat(done.path("leases")).isEmpty();
        assertThat(done.path("events").toString()).contains("applicationReconciled",previous,"historyPreserved");
        var historical=ok("/program/detail",Map.of("runId",previous));
        assertThat(historical.path("state").asText()).isEqualTo("failed");assertThat(historical.path("error_code").asText()).isEqualTo("4222");assertThat(historical.path("leases")).isEmpty();
        assertThat(jdbc.queryForObject("select acknowledged_at from wcs_agv_navigation_command where app_id=? and request_id=?",Long.class,app,oldCommand.path("requestId").asText())).isNotNull();
        assertThat(SIM.commands).extracting(packet3051->packet3051.get("id")).containsExactly("AP17","AP17");
    }
    @Test void manualRerunKeepsThePhysicalFenceWhileNavigationRemainsActiveEvenWhenStopped()throws Exception {
        long app=create();var program=navigationProgram(app,10000);SIM.mode="hold";SIM.silentAfterCommand=1;
        var failed=awaitProgram(start(program));SIM.silentAfterCommand=0;
        SIM.taskStatus=2;SIM.moving=false;SIM.stopped=true;Thread.sleep(2100);
        ok("/connection/reconnect",Map.of("id",app));
        var blocked=awaitProgram(start(program));
        assertThat(blocked.path("error_code").asText()).isEqualTo("APPLICATION_RECONCILIATION_REQUIRED");
        assertThat(blocked.path("message").asText()).contains("原程序缺少该站点的活动导航反馈");
        assertThat(ok("/program/detail",Map.of("runId",failed.path("id").asText())).path("leases")).isEmpty();
        assertThat(blocked.path("leases")).hasSize(1);
        assertThat(ok("/agv/navigation/state",Map.of("appId",app)).path("lastCommand").path("needsAcknowledgement").asBoolean()).isTrue();
        assertThat(SIM.commands).hasSize(1);
    }
    @Test void manualRerunCannotReconcileNavigationFromAnotherConfiguration()throws Exception {
        long app=create();var program=navigationProgram(app,10000);SIM.mode="hold";SIM.silentAfterCommand=1;
        var failed=awaitProgram(start(program));SIM.silentAfterCommand=0;SIM.moving=false;SIM.taskStatus=0;SIM.targetStation="";Thread.sleep(2100);
        ok("/connection/reconnect",Map.of("id",app));
        jdbc.update("update wcs_agv_navigation_command set configuration_epoch=configuration_epoch+1 where app_id=?",app);
        var blocked=awaitProgram(start(program));
        assertThat(blocked.path("error_code").asText()).isEqualTo("APPLICATION_RECONCILIATION_REQUIRED");
        assertThat(blocked.path("message").asText()).contains("导航记录或配置与原运行不一致");
        assertThat(ok("/program/detail",Map.of("runId",failed.path("id").asText())).path("leases")).hasSize(1);
        assertThat(ok("/agv/navigation/state",Map.of("appId",app)).path("lastCommand").path("needsAcknowledgement").asBoolean()).isTrue();
        assertThat(SIM.commands).hasSize(1);
    }
    JsonNode waiting(String id)throws Exception {
        for(int i=0;i<70;i++){var run=ok("/program/detail",Map.of("runId",id));if(run.path("state").asText().equals("waiting_navigation"))return run;Thread.sleep(50);}
        throw new AssertionError("未进入导航等待");
    }
    @Test void nodeCatalogSeparatesNativeReceiptFromStateQueryAndRejectsOldOutputMapping()throws Exception {
        long app=create();long revision=ok("/agv/navigation/enable",Map.of("appId",app)).path("protocolId").asLong();
        JsonNode catalog=null;for(JsonNode p:ok("/program/protocols",Map.of()))if(p.path("app_id").asLong()==app && p.path("protocol_id").asLong()==revision)catalog=p;
        assertThat(catalog).isNotNull();var fields=new ArrayList<String>();catalog.at("/operation_schemas/execute/outputs").forEach(f->fields.add(f.path("field_name").asText()));
        assertThat(fields).containsExactlyInAnyOrder("ret_code","err_msg");
        assertThat(catalog.at("/operation_schemas/read").isMissingNode()).isTrue();
        assertThat(catalog.at("/operation_schemas/execute/completion_outputs").size()).isEqualTo(5);
        var invalid=Map.of("name","旧输出","definition",Map.of("nodes",List.of(Map.of("id","n","type","PROTOCOL","appId",app,"protocolId",revision,
            "operation","execute","inputs",Map.of("nav_station","AP17"),"outputs",Map.of("loc_x","task.x")))));
        assertThat(call(1,"admin","/program/save",invalid).path("code").asInt()).isEqualTo(4223);assertThat(SIM.commands).isEmpty();
    }
    @Test void allFiveFunctionsAreIndependentAndQueriesReturnOnlyTheirOwnFields()throws Exception {
        long app=create();
        assertThat(jdbc.queryForObject("select count(*) from wcs_fault_code where app_id=?",Integer.class,app)).isEqualTo(302);
        assertThat(jdbc.queryForList("select level from wcs_fault_code where app_id=? and code in (52235,54233,54234) order by code",String.class,app)).containsExactly("error","warn","warn");
        var entries=new ArrayList<JsonNode>();for(var row:ok("/program/protocols",Map.of()))if(row.path("app_id").asLong()==app)entries.add(row);
        assertThat(entries).hasSize(5);assertThat(entries.stream().map(p->p.path("function_api").asInt())).containsExactlyInAnyOrder(3051,1020,1004,1005,1050);
        for(var row:entries) {
            int api=row.path("function_api").asInt();assertThat(row.path("available").asBoolean()).isTrue();
            var points=ok("/protocol/point/list",Map.of("id",row.path("protocol_id").asLong()));
            for(var point:points)assertThat(point.path("address").asText()).matches(api+"(?::/.*)?");
            if(api==3051){
                assertThat(points.size()).isEqualTo(4);
                assertThat(points.toString()).contains("3051:/source_id");
                continue;
            }
            var n=Map.of("id","query","type","PROTOCOL","appId",app,"protocolId",row.path("protocol_id").asLong(),"operation","read","inputs",Map.of(),"outputs",Map.of("ret_code","task.code"));
            var program=ok("/program/save",Map.of("name","独立查询 "+api,"definition",Map.of("nodes",List.of(n))));
            var done=awaitProgram(start(program));assertThat(done.path("state").asText()).as(done.toString()).isEqualTo("completed");
            JsonNode result=null;for(var event:done.path("events"))if(event.path("event_type").asText().equals("protocolResult"))result=event.path("detail").path("result");
            assertThat(result).isNotNull();assertThat(result.path("ret_code").asInt()).isZero();
            assertThat(result.has("loc_x")).isEqualTo(api==1004);assertThat(result.has("speed_vx")).isEqualTo(api==1005);assertThat(result.has("nav_task_status")).isEqualTo(api==1020);
        }
        long other=create();var foreign=Map.of("name","越权混用","definition",Map.of("nodes",List.of(Map.of("id","q","type","PROTOCOL","appId",other,"protocolId",entries.getFirst().path("protocol_id").asLong(),"operation","execute","inputs",Map.of("nav_station","AP17")))));
        assertThat(call(1,"admin","/program/save",foreign).path("code").asInt()).isEqualTo(4223);assertThat(SIM.commands).isEmpty();
    }
    @Test void acknowledgementBlockedPauseAndFalseStopNeverFinishNodeUntilActualArrival()throws Exception {
        long app=create();var program=navigationProgram(app,10000);SIM.mode="hold";String run=start(program);
        var wait=waiting(run);assertThat(wait.path("current_node").asText()).isEqualTo("navigate");assertThat(wait.path("finished_at").isNull()).isTrue();
        assertThat(wait.path("parameters").has("next")).isFalse();assertThat(wait.path("leases").size()).isEqualTo(1);
        var command=ok("/agv/navigation/state",Map.of("appId",app)).path("lastCommand");
        assertThat(command.path("response").path("ret_code").asInt()).isZero();
        SIM.moving=false;SIM.taskStatus=2;Thread.sleep(250);assertThat(ok("/program/detail",Map.of("runId",run)).path("finished_at").isNull()).isTrue();
        SIM.taskStatus=3;Thread.sleep(200);assertThat(ok("/program/detail",Map.of("runId",run)).path("message").asText()).contains("暂停");
        SIM.taskStatus=4;SIM.currentStation="AP17";SIM.stopped=true;SIM.moving=true;Thread.sleep(250);
        assertThat(ok("/program/detail",Map.of("runId",run)).path("finished_at").isNull()).isTrue();
        SIM.moving=false;var done=awaitProgram(run);assertThat(done.path("state").asText()).isEqualTo("completed");
        assertThat(done.path("parameters").path("next").asBoolean()).isTrue();assertThat(done.path("leases")).isEmpty();assertThat(SIM.commands).hasSize(1);
    }
    @Test void unchangedPreviousArrivalTimesOutWithoutReplayOrRelease()throws Exception {
        long app=create();SIM.currentStation="AP17";SIM.targetStation="AP17";String run=start(navigationProgram(app,700));
        var done=awaitProgram(run);assertThat(done.path("state").asText()).isEqualTo("failed");assertThat(done.path("error_code").asText()).isEqualTo("PROTOCOL_EXCEPTION_TIMEOUT");assertThat(done.path("fault").path("rawCode").asText()).isEqualTo("AGV_NAV_UNCONFIRMED");
        assertThat(done.path("parameters").has("next")).isFalse();assertThat(done.path("leases").size()).isEqualTo(1);assertThat(SIM.commands).hasSize(1);
    }
    @Test void executionFailureReturnsNativeAlarmAndPersistsEvidence()throws Exception {
        long app=create();var program=navigationProgram(app,5000);SIM.mode="hold";String run=start(program);waiting(run);
        SIM.errorCode=52235;SIM.taskStatus=5;SIM.moving=false;
        var done=awaitProgram(run);
        assertThat(done.path("error_code").asText()).isEqualTo("PROTOCOL_EXCEPTION_TIMEOUT");
        assertThat(done.path("error_source").asText()).isEqualTo("engine");
        assertThat(done.path("fault").path("rawCode").asText()).isEqualTo("52235");
        assertThat(done.path("parameters").has("next")).isFalse();
        assertThat(done.path("leases").size()).isEqualTo(1);
        var persisted=ok("/program/detail",Map.of("runId",run));
        assertThat(persisted.path("protocol_operation").path("rawCode").asText()).isEqualTo("52235");
        assertThat(SIM.commands).hasSize(1);
    }
    @Test void missingStationMetadataReturns52701InsteadOfProtocol4222()throws Exception {
        long app=create();SIM.currentStation="CP18";SIM.targetStation="CP18";SIM.mode="missing-station";
        var done=awaitProgram(start(navigationProgram(app,5000,"APO")));
        assertThat(done.path("state").asText()).isEqualTo("failed");
        assertThat(done.path("error_code").asText()).isEqualTo("52701");
        assertThat(done.path("error_source").asText()).isEqualTo("application");
        assertThat(done.path("parameters").has("next")).isFalse();
        assertThat(done.path("leases")).isEmpty();
        var command=ok("/agv/navigation/state",Map.of("appId",app)).path("lastCommand");
        assertThat(command.path("status").asText()).isEqualTo("accepted");
        assertThat(command.path("needsAcknowledgement").asBoolean()).isFalse();
        assertThat(done.path("events").toString()).contains("protocolFailure","52701","can not find target id","APO","dateTime","timestamp");
        assertThat(SIM.currentStation).isEqualTo("CP18");
        assertThat(SIM.commands).extracting(packet3051->packet3051.get("id")).containsExactly("APO");
        assertThat(ok("/connection/state",Map.of("id",app)).path("state").asText()).isEqualTo("RUNNING");
        SIM.errorDetails=null;SIM.taskStatus=null;SIM.mode="journey";
        var retry=awaitProgram(start(navigationProgram(app,5000,"AP0")));
        assertThat(retry.path("state").asText()).isEqualTo("completed");
        assertThat(retry.path("parameters").path("station").asText()).isEqualTo("AP0");
        assertThat(SIM.commands).extracting(packet3051->packet3051.get("id")).containsExactly("APO","AP0");
        assertThat(retry.path("leases")).isEmpty();
    }
    @Test void faultWhileStillNavigatingRetainsOwnershipUntilReconciled()throws Exception {
        long app=create();SIM.mode="hold";String run=start(navigationProgram(app,5000));waiting(run);
        SIM.errorCode=52202;SIM.taskStatus=2;SIM.moving=true;
        var done=awaitProgram(run);
        assertThat(done.path("error_code").asText()).isEqualTo("52202");
        assertThat(done.path("leases").get(0).path("uncertain").asBoolean()).isTrue();
        assertThat(ok("/agv/navigation/state",Map.of("appId",app)).path("lastCommand").path("needsAcknowledgement").asBoolean()).isTrue();
        assertThat(SIM.commands).hasSize(1);
    }
    @Test void secondNavigationWithSilentStatusReportsApiTimeoutWithoutResending()throws Exception {
        long app=create();long revision=ok("/agv/navigation/enable",Map.of("appId",app)).path("protocolId").asLong();
        // Give the navigation node exclusive access to the simulated silent status response.
        var collection=(ObjectNode)ok("/collection/configuration",Map.of("appId",app));
        collection.putArray("bindings");
        collection.putArray("displayPointIds");
        ok("/collection/save",collection);
        var nodes=new ArrayList<Map<String,Object>>();
        for(String station:List.of("AP12","AP0"))nodes.add(Map.of("id",station,"type","PROTOCOL","appId",app,"protocolId",revision,
                "operation","execute","timeoutMs",5000,"inputs",Map.of("nav_station",station)));
        var program=ok("/program/save",Map.of("name","连续导航回包中断","definition",Map.of("nodes",nodes)));
        SIM.mode="journey";SIM.silentAfterCommand=2;
        try {
            var done=awaitProgram(start(program));
            assertThat(done.path("error_code").asText()).as(done.toString()).isEqualTo("4222");
            assertThat(done.path("error_source").asText()).isEqualTo("protocol");
            assertThat(done.path("message").asText()).contains("API 1020","状态响应超时");
            assertThat(done.path("current_node").asText()).isEqualTo("AP0");
            assertThat(done.path("leases").get(0).path("uncertain").asBoolean()).isTrue();
            JsonNode failure=null,completed=null;
            for(var event:done.path("events")) {
                if(event.path("event_type").asText().equals("protocolFailure"))failure=event.path("detail").path("evidence");
                if(event.path("event_type").asText().equals("protocolResult"))completed=event.path("detail").path("result");
            }
            assertThat(completed).isNotNull();assertThat(completed.path("current_station").asText()).isEqualTo("AP12");
            assertThat(failure).isNotNull();assertThat(failure.path("api").asInt()).isEqualTo(1020);
            assertThat(failure.path("reason").asText()).isEqualTo("TIMEOUT");
            assertThat(SIM.commands).extracting(packet3051->packet3051.get("id")).containsExactly("AP12","AP0");
        } finally {SIM.silentAfterCommand=0;}
    }
    @Test void existingMetadataFaultBlocksBeforeNavigationWithoutRetainingLease()throws Exception {
        long app=create();var program=navigationProgram(app,5000);
        SIM.errorDetails=Map.of("52701",1497698402,"code",52701,"desc","can not find target id APO","times",1);
        var done=awaitProgram(start(program));
        assertThat(done.path("error_code").asText()).isEqualTo("52701");
        assertThat(done.path("error_source").asText()).isEqualTo("application");
        assertThat(done.path("leases")).isEmpty();assertThat(SIM.commands).isEmpty();
        assertThat(ok("/agv/navigation/state",Map.of("appId",app)).path("lastCommand").isNull()).isTrue();
    }
    @Test void metadataWithoutNumericFaultOrWithConflictingCodeCannotAuthorizeNavigation()throws Exception {
        for(var alarm:List.of(Map.<String,Object>of("desc","unidentified fault","times",1),
                Map.<String,Object>of("52701",1497698402,"code",52202),
                Map.<String,Object>of("52701",1497698402,"code","52701"))) {
            SIM.errorDetails=null;long app=create();var program=navigationProgram(app,5000);SIM.errorDetails=alarm;
            var done=awaitProgram(start(program));
            assertThat(done.path("error_code").asText()).isEqualTo("4222");
            assertThat(done.path("error_source").asText()).isEqualTo("protocol");
            assertThat(done.path("leases")).isEmpty();assertThat(SIM.commands).isEmpty();
        }
    }
    @Test void cancellationAndQueryErrorsDoNotMasqueradeAsArrival()throws Exception {
        long app=create();var program=navigationProgram(app,5000);SIM.mode="hold";String run=start(program);waiting(run);
        SIM.taskStatus=6;SIM.moving=false;var done=awaitProgram(run);assertThat(done.path("error_code").asText()).isEqualTo("AGV_NAV_CANCELLED");
        assertThat(done.path("leases")).isEmpty();
        assertThat(ok("/agv/navigation/state",Map.of("appId",app)).path("lastCommand").path("needsAcknowledgement").asBoolean()).isFalse();
        SIM.taskStatus=null;SIM.mode="hold";long other=create();program=navigationProgram(other,5000);run=start(program);waiting(run);SIM.queryError=60002;
        done=awaitProgram(run);assertThat(done.path("error_code").asText()).isEqualTo("60002");assertThat(done.path("error_source").asText()).isEqualTo("application");
    }
    JsonNode awaitProgram(String id)throws Exception {
        for(int i=0;i<150;i++){var run=ok("/program/detail",Map.of("runId",id));if(!run.path("finished_at").isNull())return run;Thread.sleep(100);}
        throw new AssertionError("程序未结束");
    }
}
