package com.cayleywcs.agv;

import com.cayleywcs.auth.*;
import com.cayleywcs.connection.ConnectionManager;
import com.cayleywcs.collection.CollectionService;
import com.cayleywcs.application.ApplicationService;
import com.cayleywcs.device.agv.SeerProtocolService;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import java.net.URI;
import java.net.http.*;
import java.util.*;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.*;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={"cayleywcs.connection.max-connections=32","cayleywcs.connection.heartbeat-stale-ms=1000000000"})
@ActiveProfiles("test-flyway")
@EnabledIfEnvironmentVariable(named="WCS_TEST_DB_URL",matches=".+")
class UnifiedCollectionIntegrationTest {
    static final SeerNavigationSimulator SIM=new SeerNavigationSimulator();
    static final ReadOnlyProtocolSimulator BUS=new ReadOnlyProtocolSimulator();
    static final ReadOnlyProtocolSimulator LEGACY_BUS=new ReadOnlyProtocolSimulator(),TIMEOUT_BUS=new ReadOnlyProtocolSimulator();
    static final ObjectMapper JSON=new ObjectMapper();
    @DynamicPropertySource static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url",()->System.getenv("WCS_TEST_DB_URL"));registry.add("spring.datasource.username",()->System.getenv("WCS_TEST_DB_USER"));
        registry.add("spring.datasource.password",()->System.getenv("WCS_TEST_DB_PASSWORD"));registry.add("spring.datasource.driver-class-name",()->"org.postgresql.Driver");
        registry.add("spring.data.redis.port",()->System.getenv("WCS_TEST_REDIS_PORT"));
        registry.add("cayleywcs.endpoints.collection-test.host",()->"127.0.0.1");registry.add("cayleywcs.endpoints.collection-test.port",()->SIM.state.getLocalPort());
        registry.add("cayleywcs.endpoints.collection-bus.host",()->"127.0.0.1");registry.add("cayleywcs.endpoints.collection-bus.port",()->BUS.modbus.getLocalPort());
        registry.add("cayleywcs.endpoints.collection-bus.timeout-ms",()->300);
        for(String name:List.of("collection-legacy","collection-timeout")) {
            var bus=name.equals("collection-legacy")?LEGACY_BUS:TIMEOUT_BUS;
            registry.add("cayleywcs.endpoints."+name+".host",()->"127.0.0.1");registry.add("cayleywcs.endpoints."+name+".port",()->bus.modbus.getLocalPort());registry.add("cayleywcs.endpoints."+name+".timeout-ms",()->300);
        }
    }
    @Autowired JwtService jwt;
    @Autowired JdbcTemplate jdbc;
    @Autowired ConnectionManager connections;
    @Autowired CollectionService collections;
    @Autowired ApplicationService applications;
    @Autowired SeerProtocolService seer;
    @Autowired com.cayleywcs.telemetry.polling.SensorPollingService polling;
    @Autowired com.cayleywcs.telemetry.storage.TelemetryBuffer buffer;
    @Autowired com.cayleywcs.protocol.ProtocolService protocolService;
    @LocalServerPort int port;
    final List<Long> opened=new ArrayList<>();
    @BeforeEach void auth(){SIM.mode="ok";SIM.moving=false;SIM.taskStatus=null;SIM.stopped=null;SIM.queryError=0;SIM.errorCode=0;SIM.errorDetails=null;SIM.currentStation="AP0";SIM.targetStation="AP0";SIM.commands.clear();SIM.stateApis.clear();SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(new JwtUser(1L,"admin","admin","admin",1L,1L),null,List.of()));}
    @AfterEach void close(){for(long app:opened)if(connections.isOpen(app))connections.close(app);polling.reconcile();SecurityContextHolder.clearContext();}
    @AfterAll static void shutdown(){SIM.close();BUS.close();LEGACY_BUS.close();TIMEOUT_BUS.close();}
    JsonNode call(long tenant,String role,String path,Object body)throws Exception {
        String token=jwt.generateToken(new JwtUser(1L,"tester","tester",role,tenant,1L),5);
        var response=HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+path)).header("Content-Type","application/json").header("Authorization","Bearer "+token).POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body))).build(),HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);return JSON.readTree(response.body());
    }
    JsonNode ok(String path,Object body)throws Exception {var response=call(1,"admin",path,body);assertThat(response.path("isSuccess").asBoolean()).as(response.toString()).isTrue();return response.path("data");}
    long app()throws Exception {
        long app=ok("/agv/create",Map.of("appCode","COLLECT_"+UUID.randomUUID(),"appName","统一采集验证","endpointRef","collection-test")).path("appId").asLong();
        var entity=(ObjectNode)ok("/application/detail",Map.of("id",app));
        ((ObjectNode)entity.path("conn_params")).put("ip","127.0.0.1").put("navigationPort",SIM.navigation.getLocalPort());
        ok("/application/update",entity);
        jdbc.update("update wcs_protocol set timeout_ms=500 where app_id=?",app);
        return app;
    }
    ObjectNode config(long app)throws Exception{return (ObjectNode)ok("/collection/configuration",Map.of("appId",app));}
    JsonNode protocol(JsonNode cfg,int api){for(var p:cfg.path("protocols"))if(p.path("code").asText().endsWith("_"+api))return p;throw new AssertionError("missing "+api);}
    ObjectNode binding(JsonNode cfg,long protocol){for(var b:cfg.path("bindings"))if(b.path("protocol_id").asLong()==protocol)return (ObjectNode)b;throw new AssertionError("missing binding");}
    long point(JsonNode protocol,String name){for(var p:protocol.path("points"))if(p.path("field_name").asText().equals(name))return p.path("id").asLong();throw new AssertionError(name);}
    void await(BooleanSupplier condition)throws Exception{long end=System.nanoTime()+8_000_000_000L;while(!condition.getAsBoolean()&&System.nanoTime()<end)Thread.sleep(30);assertThat(condition.getAsBoolean()).isTrue();}
    void open(long app)throws Exception{ok("/connection/open",Map.of("id",app));opened.add(app);}
    @Test void timeoutPublishesACompleteNewCycleWithoutFillingFromPreviousMeasurements()throws Exception {
        long agv=app();long gateway=ok("/telemetry/gateway/configure",Map.of("agvAppId",agv,"endpointRef","collection-timeout")).path("id").asLong();
        long shared=ok("/telemetry/gateway/applications",Map.of("gatewayId",gateway)).get(0).path("appId").asLong();open(shared);
        await(()->{try{return ok("/connection/state",Map.of("id",shared)).at("/points/1/quality").asText().equals("GOOD");}catch(Exception ex){return false;}});
        String previous=ok("/connection/state",Map.of("id",shared)).at("/points/1/sampleValue/cycleId").asText();
        try {
            TIMEOUT_BUS.silentUnit.set(2);
            await(()->{try{return ok("/connection/state",Map.of("id",shared)).at("/points/1/quality").asText().equals("TIMEOUT");}catch(Exception ex){return false;}});
            var state=ok("/connection/state",Map.of("id",shared));String next=state.at("/points/1/sampleValue/cycleId").asText();assertThat(next).isNotBlank().isNotEqualTo(previous);
            assertThat(state.at("/points/1/sampleValue/values/noise").isNull()).isTrue();assertThat(state.at("/points/1/value").isNull()).isTrue();
            for(var point:state.path("points"))assertThat(point.at("/sampleValue/cycleId").asText()).isEqualTo(next);
            assertThat(SIM.commands).isEmpty();
        } finally {TIMEOUT_BUS.silentUnit.set(0);}
    }
    @Test void explicitDefaultsPreserveExistingProtocolsProgramsParametersAndDisplaySelection()throws Exception {
        long app=app();var before=config(app);assertThat(before.path("bindings")).hasSize(4);assertThat(before.path("protocols")).hasSize(5);
        assertThat(protocol(before,3051).path("collectable").asBoolean()).isFalse();
        long navigation=protocol(before,3051).path("id").asLong();assertThat(before.path("bindings").findValuesAsText("protocol_id")).doesNotContain(String.valueOf(navigation));
        var program=ok("/program/save",Map.of("name","迁移保留","storage","local","definition",Map.of("nodes",List.of(Map.of("id","value","type","SET","target","task.station","value","AP0")))));
        ok("/program/parameter/save",Map.of("scopeId",program.path("id").asText(),"name","station","type","string","value","AP0","version",0));
        var saved=ok("/program/list",Map.of());var params=ok("/program/parameters",Map.of("scopeId",program.path("id").asText()));
        var ids=before.path("protocols").findValuesAsText("id");
        jdbc.update("delete from wcs_collection_binding where app_id=?",app);jdbc.update("update wcs_application set collection_configured=false where id=?",app);collections.ensureDefaults(applications.getById(app));
        var after=config(app);assertThat(after.path("protocols").findValuesAsText("id")).isEqualTo(ids);assertThat(after.path("bindings")).hasSize(4);
        assertThat(ok("/program/list",Map.of())).isEqualTo(saved);assertThat(ok("/program/parameters",Map.of("scopeId",program.path("id").asText()))).isEqualTo(params);
    }
    @Test void selectionAndDisplayUseStablePointIdsAndReloadWithoutReconnecting()throws Exception {
        long app=app();var cfg=config(app);open(app);
        long protocol=protocol(cfg,1020).path("id").asLong(),point=point(protocol(cfg,1020),"nav_task_status");
        var kept=binding(cfg,protocol);kept.set("pointIds",JSON.valueToTree(List.of(point)));kept.put("interval_ms",500);
        cfg.set("bindings",JSON.valueToTree(List.of(kept)));cfg.set("displayPointIds",JSON.valueToTree(List.of(point)));ok("/collection/save",cfg);
        SIM.stateApis.clear();await(()->SIM.stateApis.stream().filter(api->api==1020).count()>=2);
        assertThat(SIM.stateApis).allMatch(api->api==1020);assertThat(SIM.commands).isEmpty();assertThat(connections.isOpen(app)).isTrue();
        var state=ok("/connection/state",Map.of("id",app));JsonNode sample=null;for(var p:state.path("points"))if(p.path("pointId").asLong()==point)sample=p;
        assertThat(sample).isNotNull();assertThat(sample.path("value").asInt()).isEqualTo(4);assertThat(sample.path("quality").asText()).isEqualTo("GOOD");
        var dashboard=ok("/dashboard/devices",Map.of());JsonNode card=null;for(var d:dashboard)if(d.path("appId").asLong()==app)card=d;
        assertThat(card.path("selectedFields")).hasSize(1);assertThat(card.path("selectedFields").get(0).asText()).isEqualTo("point:"+point);
    }
    @Test void sameNamedFieldsKeepSeparateIdentitiesAndAQueryFailureDoesNotOverwriteAnother()throws Exception {
        long app=app();var cfg=config(app);long nav=protocol(cfg,1020).path("id").asLong(),speed=protocol(cfg,1005).path("id").asLong();
        long first=point(protocol(cfg,1020),"ret_code"),second=point(protocol(cfg,1005),"ret_code");
        var one=binding(cfg,nav);one.set("pointIds",JSON.valueToTree(List.of(first)));var two=binding(cfg,speed);two.set("pointIds",JSON.valueToTree(List.of(second)));
        cfg.set("bindings",JSON.valueToTree(List.of(one,two)));cfg.set("displayPointIds",JSON.valueToTree(List.of(first,second)));ok("/collection/save",cfg);SIM.queryError=60002;open(app);
        await(()->connections.collectionSamples(app).size()==2);var samples=connections.collectionSamples(app);
        assertThat(samples.get("point:"+first).get("quality")).isEqualTo("BAD");assertThat(samples.get("point:"+second).get("value")).isEqualTo(0);
        assertThat(samples.get("point:"+second).get("quality")).isEqualTo("GOOD");assertThat(SIM.commands).isEmpty();
    }
    @Test void commandsForeignProtocolsAndStaleEditsAreRejectedWithoutChangingBindings()throws Exception {
        long app=app(),other=app();var cfg=config(app);var original=cfg.deepCopy();
        var command=JSON.createObjectNode().put("protocol_id",protocol(cfg,3051).path("id").asLong()).put("operation_key","read").put("acquisition_mode","POLL").put("interval_ms",1000).put("enabled",true);command.set("pointIds",JSON.valueToTree(List.of(point(protocol(cfg,3051),"ret_code"))));
        cfg.set("bindings",JSON.valueToTree(List.of(command)));cfg.set("displayPointIds",JSON.createArrayNode());assertThat(call(1,"admin","/collection/save",cfg).path("code").asInt()).isEqualTo(4223);
        command.put("protocol_id",protocol(config(other),1020).path("id").asLong());cfg.set("bindings",JSON.valueToTree(List.of(command)));assertThat(call(1,"admin","/collection/save",cfg).path("code").asInt()).isEqualTo(4223);
        assertThat(config(app).path("bindings")).isEqualTo(original.path("bindings"));assertThat(call(2,"admin","/collection/configuration",Map.of("appId",app)).path("code").asInt()).isEqualTo(404);assertThat(call(1,"viewer","/collection/save",original).path("code").asInt()).isEqualTo(403);
        ok("/collection/save",original);assertThat(call(1,"admin","/collection/save",original).path("code").asInt()).isEqualTo(409);assertThat(SIM.commands).isEmpty();
    }
    @Test void zeroBindingsRemainEmptyAfterReconnectionAndPointCrudKeepsTheOriginalIdentity()throws Exception {
        long app=app();var cfg=config(app);var p=protocol(cfg,1020);long id=point(p,"nav_task_status");
        var point=(ObjectNode)p.path("points").findParents("field_name").stream().filter(n->n.path("id").asLong()==id).findFirst().orElseThrow().deepCopy();
        point.put("description","原点位编辑");var updated=ok("/protocol/point/update",point);assertThat(updated.path("id").asLong()).isEqualTo(id);
        assertThat(call(1,"admin","/protocol/point/delete",Map.of("id",id,"row_version",updated.path("row_version").asLong())).path("code").asInt()).isEqualTo(409);
        cfg=config(app);cfg.set("bindings",JSON.createArrayNode());cfg.set("displayPointIds",JSON.createArrayNode());ok("/collection/save",cfg);SIM.stateApis.clear();open(app);Thread.sleep(650);
        assertThat(config(app).path("bindings")).isEmpty();assertThat(SIM.stateApis).isEmpty();assertThat(SIM.commands).isEmpty();
    }
    @Test void existingFourFunctionApplicationGetsOnlyTheMissingFaultProtocolAndKeepsLegacyDisplay()throws Exception {
        long app=app();var before=config(app);long oldFault=protocol(before,1050).path("id").asLong();
        var existing=JSON.createArrayNode();for(var p:before.path("protocols"))if(p.path("id").asLong()!=oldFault)existing.add(p);
        jdbc.update("delete from wcs_collection_binding where app_id=?",app);
        jdbc.update("delete from wcs_seer_function_binding where app_id=? and api=1050",app);
        jdbc.update("update wcs_protocol set is_valid=false,protocol_code=protocol_code||'_OLD' where id=?",oldFault);
        jdbc.update("update wcs_application set collection_configured=false where id=?",app);
        jdbc.update("insert into wcs_dashboard_point_selection(tenant_id,user_id,app_id,fields) values(1,1,?,?)",app,"[\"loc_x\",\"nav_task_status\"]");
        var application=applications.getById(app);var connection=JSON.valueToTree(application.getConn_params());long primary=application.getProtocol_id();
        seer.initialize(application);collections.ensureDefaults(applications.getById(app));var after=config(app);
        var retained=JSON.createArrayNode();for(var p:after.path("protocols"))if(p.path("id").asLong()!=protocol(after,1050).path("id").asLong())retained.add(p);
        assertThat(retained).isEqualTo(existing);assertThat(after.path("bindings")).hasSize(4);assertThat(after.path("displayPointIds")).hasSize(2);
        assertThat(java.util.stream.StreamSupport.stream(after.path("displayPointIds").spliterator(),false).map(JsonNode::asLong).toList())
                .containsExactly(point(protocol(after,1004),"loc_x"),point(protocol(after,1020),"nav_task_status"));
        assertThat(applications.getById(app).getProtocol_id()).isEqualTo(primary);assertThat(JSON.<JsonNode>valueToTree(applications.getById(app).getConn_params())).isEqualTo(connection);
        seer.initialize(applications.getById(app));collections.ensureDefaults(applications.getById(app));assertThat(config(app)).isEqualTo(after);
        assertThat(jdbc.queryForObject("select fields from wcs_dashboard_point_selection where app_id=? and user_id=1",String.class,app)).isEqualTo("[\"loc_x\",\"nav_task_status\"]");
    }
    @Test void disablingBoundProtocolRollsBackWhileLiveFaultsClearWithoutNavigation()throws Exception {
        long app=app();var cfg=config(app);long fault=protocol(cfg,1050).path("id").asLong();var source=binding(cfg,fault);source.put("interval_ms",500);
        cfg.set("bindings",JSON.valueToTree(List.of(source)));cfg.set("displayPointIds",JSON.createArrayNode());ok("/collection/save",cfg);
        var definition=(ObjectNode)ok("/protocol/detail",Map.of("id",fault));definition.put("status","disabled");
        assertThat(call(1,"admin","/protocol/update",definition).path("code").asInt()).isEqualTo(409);
        assertThat(ok("/protocol/detail",Map.of("id",fault)).path("status").asText()).isEqualTo("enabled");
        SIM.errorCode=52200;open(app);await(()->connections.cachedSnapshot(app)!=null && connections.cachedSnapshot(app).faults().signals().stream().anyMatch(s->s.code()==52200));
        var state=ok("/connection/state",Map.of("id",app));assertThat(state.at("/faults/active/0/code").asInt()).isEqualTo(52200);
        SIM.errorCode=0;await(()->connections.cachedSnapshot(app).faults().valid() && connections.cachedSnapshot(app).faults().signals().stream().noneMatch(s->s.code()==52200));
        assertThat(ok("/connection/state",Map.of("id",app)).at("/faults/active").findValuesAsText("code")).doesNotContain("52200");assertThat(SIM.commands).isEmpty();assertThat(SIM.stateApis).allMatch(api->api==1050);
    }
    @Test void legacyProgramReferencesAndNewGroupedOutputsBothExecute()throws Exception {
        long agv=app();long gateway=ok("/telemetry/gateway/configure",Map.of("agvAppId",agv,"endpointRef","collection-legacy")).path("id").asLong();
        var legacy=new com.cayleywcs.application.entity.ApplicationEntity();legacy.setApp_code("LEGACY_"+UUID.randomUUID());legacy.setApp_name("旧振动采集");legacy.setDevice_type("vibration_sensor");legacy.setDirection("downstream");legacy.setAdapter_type("dr164_sensor");legacy.setConn_params(Map.of("gatewayId",gateway,"sensorKind","vibration_sensor"));legacy=applications.create(legacy);
        var p=new com.cayleywcs.protocol.entity.ProtocolEntity();p.setApp_id(legacy.getId());p.setProtocol_code("LEGACY_"+legacy.getId());p.setProtocol_name("旧振动协议");p.setProtocol_type("tcp");p.setStatus("enabled");p.setData_format(Map.of());p.setTransport_template(Map.of());p=protocolService.create(p);
        for(var point:com.cayleywcs.telemetry.profile.SensorPointCatalog.points(p.getId(),"vibration_sensor"))protocolService.createPoint(point);
        p=protocolService.getById(p.getId());p=protocolService.publish(p.getId(),p.getRow_version());legacy.setProtocol_id(p.getId());legacy=applications.update(legacy);
        jdbc.update("insert into wcs_sensor_application(app_id,gateway_id,sensor_kind,tenant_id) values(?,?,'vibration_sensor',1)",legacy.getId(),gateway);
        var node=Map.of("id","legacy","type","PROTOCOL","appId",legacy.getId(),"protocolId",legacy.getProtocol_id(),"operation","read","inputs",Map.of(),"outputs",Map.of("vibration_speed_x","task.speed"));
        var program=ok("/program/save",Map.of("name","旧传感器程序-"+UUID.randomUUID(),"storage","local","definition",Map.of("nodes",List.of(node))));
        ok("/program/parameter/save",Map.of("scopeId",program.path("id").asText(),"name","kept","type","number","value",123,"version",0));
        String before=jdbc.queryForObject("select definition from wcs_program where id=?",String.class,program.path("id").asText());
        var links=ok("/telemetry/gateway/applications",Map.of("gatewayId",gateway));long shared=links.get(0).path("appId").asLong();open(shared);
        await(()->{try{return ok("/connection/state",Map.of("id",shared)).at("/points/0/quality").asText().equals("GOOD");}catch(Exception ex){return false;}});
        assertThat(jdbc.queryForObject("select definition from wcs_program where id=?",String.class,program.path("id").asText())).isEqualTo(before);
        assertThat(applications.listAll()).noneMatch(a->a.getId().equals(((Number)node.get("appId")).longValue()));
        var run=ok("/program/start",Map.of("programId",program.path("id").asText(),"requestId",UUID.randomUUID().toString()));String id=run.path("id").asText();
        await(()->jdbc.queryForObject("select finished_at is not null from wcs_program_run where id=?",Boolean.class,id));
        assertThat(jdbc.queryForObject("select state from wcs_program_run where id=?",String.class,id)).isEqualTo("completed");
        var parameters=JSON.readTree(jdbc.queryForObject("select parameters from wcs_program_run where id=?",String.class,id));assertThat(parameters.path("speed").asDouble()).isEqualTo(600);assertThat(parameters.path("kept").asInt()).isEqualTo(123);
        var canonical=applications.getById(shared);var grouped=ok("/program/save",Map.of("name","新网关程序-"+UUID.randomUUID(),"storage","local","definition",Map.of("nodes",List.of(Map.of("id","read","type","PROTOCOL","appId",shared,"protocolId",canonical.getProtocol_id(),"operation","read","inputs",Map.of(),"outputs",Map.of("vibration","task.vibration","noise","task.noise","infrared_temperature","task.infrared"))))));
        var next=ok("/program/start",Map.of("programId",grouped.path("id").asText(),"requestId",UUID.randomUUID().toString()));String nextId=next.path("id").asText();await(()->jdbc.queryForObject("select finished_at is not null from wcs_program_run where id=?",Boolean.class,nextId));
        assertThat(jdbc.queryForObject("select state from wcs_program_run where id=?",String.class,nextId)).isEqualTo("completed");
        var outputs=JSON.readTree(jdbc.queryForObject("select parameters from wcs_program_run where id=?",String.class,nextId));assertThat(outputs.at("/vibration/values")).hasSize(10);assertThat(outputs.at("/noise/values/noise").asDouble()).isEqualTo(71.3);assertThat(outputs.at("/infrared/quality").asText()).isEqualTo("WARMUP_UNKNOWN");assertThat(SIM.commands).isEmpty();
    }
    @Test void sensorBindingsShareOneBusHonorThePeriodAndKeepUnselectedUnitsAndHistorySeparate()throws Exception {
        long agv=app();long gateway=ok("/telemetry/gateway/configure",Map.of("agvAppId",agv,"endpointRef","collection-bus")).path("id").asLong();
        var links=ok("/telemetry/gateway/applications",Map.of("gatewayId",gateway));assertThat(links).hasSize(1);
        long shared=links.get(0).path("appId").asLong();var cfg=config(shared);
        var dashboards=ok("/dashboard/devices",Map.of());JsonNode sharedCard=null;
        for(var card:dashboards)if(card.path("appId").asLong()==shared)sharedCard=card;
        assertThat(sharedCard).isNotNull();assertThat(sharedCard.path("points")).hasSize(3);assertThat(sharedCard.path("selectedFields")).hasSize(3);
        assertThat(cfg.path("bindings")).hasSize(1);assertThat(cfg.at("/bindings/0/acquisition_mode").asText()).isEqualTo("POLL");
        assertThat(cfg.at("/bindings/0/pointIds")).hasSize(3);assertThat(cfg.at("/protocols/0/points")).hasSize(3);
        BUS.reads.clear();open(shared);
        await(()->BUS.reads.size()>=6);
        await(()->{try{return ok("/connection/state",Map.of("id",shared)).at("/points/0/quality").asText().equals("GOOD");}catch(Exception e){return false;}});
        assertThat(BUS.reads.subList(0,6)).extracting(ReadOnlyProtocolSimulator.Request::unit).containsExactly(2,2,2,3,1,1);
        assertThat(BUS.reads.subList(0,6)).extracting(ReadOnlyProtocolSimulator.Request::connection).containsOnly(BUS.reads.getFirst().connection());
        for(int i=1;i<6;i++)assertThat(BUS.reads.get(i).time()-BUS.reads.get(i-1).time()).isGreaterThanOrEqualTo(100_000_000L);
        var state=ok("/connection/state",Map.of("id",shared));assertThat(state.at("/points/0/value/values")).hasSize(10);
        assertThat(state.at("/points/0/value/values/vibration_speed_x").asDouble()).isEqualTo(600.0);
        assertThat(state.at("/points/1/value/values/noise").asDouble()).isEqualTo(71.3);
        assertThat(state.at("/points/2/sampleValue/quality").asText()).isEqualTo("WARMUP_UNKNOWN");
        assertThat(state.at("/points/2/sampleValue/values/infrared_temperature").isNull()).isTrue();
        assertThat(state.at("/points/2/sampleValue/measurements/infrared_temperature/observedValue").asDouble()).isEqualTo(20.0);
        String cycle=state.at("/points/0/sampleValue/cycleId").asText();assertThat(state.at("/points/1/sampleValue/cycleId").asText()).isEqualTo(cycle);assertThat(state.at("/points/2/sampleValue/cycleId").asText()).isEqualTo(cycle);
        buffer.flush();await(()->jdbc.queryForObject("select count(*) from wcs_telemetry_cycle where gateway_id=? and cycle_id=?",Long.class,gateway,cycle)>0);var history=ok("/telemetry/history",Map.of("gatewayId",gateway,"limit",10));
        assertThat(history.at("/rows/0/cycle_id").asText()).isEqualTo(cycle);assertThat(history.at("/rows/0/measurements")).hasSize(12);
        cfg=config(shared);((ObjectNode)cfg.path("bindings").get(0)).put("interval_ms",15000);ok("/collection/save",cfg);polling.reconcile();assertThat(polling.staleAfterMs(gateway)).isEqualTo(45000);
        cfg=config(shared);cfg.set("bindings",JSON.createArrayNode());cfg.set("displayPointIds",JSON.createArrayNode());ok("/collection/save",cfg);polling.reconcile();
        assertThat(polling.live(gateway).get("connectionState")).isEqualTo("STOPPED");assertThat(ok("/connection/state",Map.of("id",shared)).at("/points/0/quality").asText()).isEqualTo("NOT_COLLECTED");assertThat(SIM.commands).isEmpty();
    }
}
