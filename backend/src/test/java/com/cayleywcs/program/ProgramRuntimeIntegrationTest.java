package com.cayleywcs.program;

import static com.cayleywcs.program.ProgramJson.*;
import static org.assertj.core.api.Assertions.*;
import com.cayleywcs.application.entity.ApplicationEntity;
import com.cayleywcs.application.mapper.ApplicationMapper;
import com.cayleywcs.auth.JwtUser;
import com.cayleywcs.auth.JwtService;
import com.cayleywcs.common.exception.WcsException;
import com.cayleywcs.connection.ConnectionManager;
import com.cayleywcs.protocol.ProtocolService;
import com.cayleywcs.simulator.DeviceSimRegistry;
import com.cayleywcs.support.PublishedDeviceFixtures;
import java.net.URI;
import java.net.http.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={
    "spring.datasource.url=jdbc:h2:mem:js_programs;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH",
    "cayleywcs.connection.max-connections=32","cayleywcs.connection.heartbeat-stale-ms=1000000000"})
@ActiveProfiles("test-flyway")
class ProgramRuntimeIntegrationTest {
    static final java.nio.file.Path PROJECT_ROOT=createProjectRoot();
    static java.nio.file.Path createProjectRoot(){try{return java.nio.file.Files.createTempDirectory("wcs-project-test-");}catch(java.io.IOException e){throw new java.io.UncheckedIOException(e);}}
    @org.springframework.test.context.DynamicPropertySource static void projectRoot(org.springframework.test.context.DynamicPropertyRegistry registry){registry.add("cayleywcs.program.root",()->PROJECT_ROOT.toString());}
    @org.springframework.test.context.DynamicPropertySource static void isolatedDatabase(org.springframework.test.context.DynamicPropertyRegistry r){
        if(System.getenv("WCS_TEST_DB_URL")!=null){r.add("spring.datasource.url",()->System.getenv("WCS_TEST_DB_URL"));r.add("spring.datasource.username",()->System.getenv("WCS_TEST_DB_USER"));r.add("spring.datasource.password",()->System.getenv("WCS_TEST_DB_PASSWORD"));r.add("spring.datasource.driver-class-name",()->"org.postgresql.Driver");r.add("spring.data.redis.port",()->System.getenv("WCS_TEST_REDIS_PORT"));}
    }
    @Autowired ProgramService service;
    @Autowired ProgramProjectService projects;
    @org.springframework.beans.factory.annotation.Value("${cayleywcs.program.root}") String projectRoot;
    @Autowired ProgramRepository repository;
    @Autowired ProgramApplicationLease leases;
    @Autowired ProgramReferenceGuard references;
    @Autowired ProtocolService protocols;
    @Autowired ApplicationMapper apps;
    @Autowired ConnectionManager connections;
    @Autowired DeviceSimRegistry sims;
    @Autowired JdbcTemplate jdbc;
    @Autowired JwtService jwt;
    @Autowired io.micrometer.core.instrument.MeterRegistry meters;
    @LocalServerPort int port;
    static final AtomicLong APP_IDS=new AtomicLong(390000);
    final List<String> started=new ArrayList<>();
    final List<Long> opened=new ArrayList<>();
    void auth(long tenant,String role){SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(new JwtUser(1L,"admin","admin",role,tenant,1L),null,List.of()));}
    @BeforeEach void auth(){auth(1,"admin");}
    @AfterEach void cleanup() throws Exception {
        auth();for(String id:started)try{if(repository.run(id,1).get("finished_at")==null)service.control(id,"stop");}catch(Exception ignored){}
        await(()->started.stream().allMatch(id->repository.run(id,1).get("finished_at")!=null),10000,false);
        await(()->meters.get("wcs.program.active").gauge().value()==0,10000,false);
        for(Long app:opened)if(connections.isOpen(app))connections.close(app);
        SecurityContextHolder.clearContext();
    }
    Map<String,Object> node(String id,String type,Object... fields){var n=new LinkedHashMap<String,Object>();n.put("id",id);n.put("type",type);for(int i=0;i<fields.length;i+=2)n.put((String)fields[i],fields[i+1]);return n;}
    Map<String,Object> save(List<Map<String,Object>> nodes){return service.save(Map.of("name","test-"+UUID.randomUUID(),"definition",Map.of("nodes",nodes)));}
    String start(Map<String,Object> program){var run=service.start(Map.of("programId",program.get("id"),"requestId",UUID.randomUUID().toString()));String id=text(run,"id");started.add(id);return id;}
    Map<String,Object> detail(String id){return service.detail(id);}
    Map<String,Object> end(String id)throws Exception{await(()->detail(id).get("finished_at")!=null,15000,true);return detail(id);}
    void await(BooleanSupplier check,long timeout,boolean tick)throws Exception {
        long deadline=System.nanoTime()+timeout*1000000;
        while(!check.getAsBoolean()&&System.nanoTime()<deadline){if(tick)for(Long app:opened)sims.find(app).ifPresent(s->s.tick());Thread.sleep(40);}
        assertThat(check.getAsBoolean()).as("condition within %dms; runs=%s",timeout,repository.runs(1)).isTrue();
    }
    ApplicationEntity device(){var a=PublishedDeviceFixtures.ensure(protocols,apps,APP_IDS.incrementAndGet(),"conveyor");connections.open(a.getId());opened.add(a.getId());return a;}
    Map<String,Object> protocol(ApplicationEntity a,String id){return node(id,"PROTOCOL","appId",a.getId(),"revisionId",a.getProtocol_revision_id(),"operation","execute","timeoutMs",10000,"inputs",Map.of("cmd_DestStation",7),"outputs",Map.of("status_Position","task.arrived"));}
    long leaseCount(Long app){return jdbc.queryForObject("select count(*) from wcs_program_app_lease where app_id=?",Long.class,app);}
    Map<String,Object> historicalReservation(ApplicationEntity app) {
        var program=save(List.of(protocol(app,"old")));String old=UUID.randomUUID().toString();
        repository.createRun(old,1,text(program,"id"),UUID.randomUUID().toString(),Map.of("nodes",List.of()));
        assertThat(leases.acquire(app.getId(),old,"old")).isTrue();leases.uncertain(app.getId(),old);
        repository.finish(old,"failed","OLD_FAILURE","protocol","原失败记录",null);return Map.of("run",old,"program",program);
    }
    @Test void genericMotionProtocolAutomaticallyRetiresFinishedReservationFromFreshIdleFeedback()throws Exception {
        var app=device();String old=text(historicalReservation(app),"run");
        var done=end(start(save(List.of(protocol(app,"next")))));
        assertThat(done).containsEntry("state","completed");assertThat(detail(old)).containsEntry("state","failed").containsEntry("error_code","OLD_FAILURE");
        assertThat(repository.leases(old)).isEmpty();assertThat(done.get("events").toString()).contains("applicationReconciled",old,"automaticResend=false");
    }
    @Test void genericMotionHistoryStaysReservedWhileDeviceIsBusyOrFaulted()throws Exception {
        for(boolean fault:List.of(false,true)) {
            var app=device();String old=text(historicalReservation(app),"run");
            var sim=sims.find(app.getId()).orElseThrow();if(fault)sim.injectFault(17);else sim.set("status_Task",1);
            var done=end(start(save(List.of(protocol(app,"blocked")))));
            assertThat(done).containsEntry("state","failed").containsEntry("error_code","APPLICATION_RECONCILIATION_REQUIRED");
            assertThat(repository.leases(old)).hasSize(1);assertThat(jdbc.queryForObject("select count(*) from wcs_task where app_id=?",Long.class,app.getId())).isZero();
            sim.reset();service.release(app.getId(),old);assertThat(repository.leases(old)).isEmpty();
        }
    }
    @Test void projectSavesExecutableJavascriptAndXmlInPlaceWithoutSourceVersions()throws Exception {
        String folder="folder-"+UUID.randomUUID();service.directories(Map.of("create",folder));
        var p=service.save(Map.of("name","文件测试-"+UUID.randomUUID(),"directory",folder,"definition",Map.of("nodes",List.of(node("script","SCRIPT","script","task.text = '<发货>&';")))));
        assertThat(p).doesNotContainKey("version");var path=java.nio.file.Path.of(projectRoot,text(p,"project_path"));
        assertThat(java.nio.file.Files.readString(path.resolve("program.js"))).contains("module.exports = async function","await wcs.step(","script");
        var xml=java.nio.file.Files.readString(path.resolve("steps.xml"));assertThat(xml).contains("<WcsProject","&lt;发货&gt;&amp;");
        assertThat(ProgramProjectCodec.parseXml(xml).programs().getFirst().get("definition")).isEqualTo(p.get("definition"));
        long version=number(repository.program(text(p,"id"),1).get("version"));
        var next=new LinkedHashMap<>(p);next.remove("version");next.put("definition",Map.of("nodes",List.of(node("value","SET","target","task.saved","value",7))));
        var saved=service.save(next);assertThat(saved.get("id")).isEqualTo(p.get("id"));assertThat(number(repository.program(text(p,"id"),1).get("version"))).isEqualTo(version);
        assertThat(java.nio.file.Files.readString(path.resolve("program.js"))).contains("value").doesNotContain("task.text");
        var run=end(start(saved));assertThat(object(run.get("parameters"))).containsEntry("saved",7);assertThat(object(run.get("snapshot"))).containsKey("sourceJs");
    }
    @Test void projectImportCopiesDependenciesParametersAndRemapsCallIds()throws Exception {
        var child=save(List.of(node("answer","SET","target","task.answer","value",Map.of("expr","task.input + task.offset"))));
        service.parameter(Map.of("scopeId",child.get("id"),"name","offset","type","number","value",2,"version",0));
        var main=save(List.of(node("call","CALL","programId",child.get("id"),"inputs",Map.of("input",5),"outputs",Map.of("answer","task.answer"))));
        var exported=service.exportProject(text(main,"id"));var imported=service.importProject(Map.of("archive",exported.get("content")));
        assertThat(imported.get("id")).isNotEqualTo(main.get("id"));assertThat(text(imported,"name")).startsWith(text(main,"name")+" (");
        var copied=flatten(object(imported.get("definition"))).getFirst();assertThat(copied.get("id")).isEqualTo("call");assertThat(copied.get("programId")).isNotEqualTo(child.get("id"));
        assertThat(repository.values(1,text(copied,"programId"))).containsEntry("offset",2);
        assertThat(object(end(start(imported)).get("parameters"))).containsEntry("answer",7);
        var files=object(service.project(text(imported,"id")).get("files"));assertThat(text(files,"steps.xml")).contains(text(copied,"programId"));
    }
    @Test void projectRejectsMismatchedSourcesUnsafePathsAndExternalXmlWithoutPartialImports()throws Exception {
        var p=save(List.of(node("s","SET","target","task.ok","value",true)));var files=object(service.project(text(p,"id")).get("files"));
        int before=service.list().size();
        assertThatThrownBy(()->service.importProject(Map.of("files",List.of(Map.of("path","program.js","content",text(files,"program.js")+"// changed"),Map.of("path","steps.xml","content",files.get("steps.xml")))))).isInstanceOf(WcsException.class).hasMessageContaining("不匹配");
        assertThatThrownBy(()->service.directories(Map.of("path","../outside"))).isInstanceOf(WcsException.class);
        assertThatThrownBy(()->service.importProject(Map.of("files",List.of(Map.of("path","../program.js","content","x"))))).isInstanceOf(WcsException.class);
        assertThatThrownBy(()->ProgramProjectCodec.parseXml("<!DOCTYPE x [<!ENTITY file SYSTEM 'file:///etc/hosts'>]><WcsProject schema='1' main='x'>&file;</WcsProject>")).isInstanceOf(WcsException.class);
        assertThat(service.list()).hasSize(before);assertThat(service.project(text(p,"id")).get("files")).isEqualTo(files);
    }
    @Test void projectFileWriteFailureRollsBackDatabaseAndEarlierFileUpdates()throws Exception {
        var p=save(List.of(node("s","SET","target","task.ok","value",true)));var before=repository.program(text(p,"id"),1);var oldFiles=service.project(text(p,"id")).get("files");
        String blocked="blocked-"+UUID.randomUUID();java.nio.file.Files.writeString(java.nio.file.Path.of(projectRoot,blocked),"not a directory");
        var request=new LinkedHashMap<>(p);request.put("directory",blocked);request.put("definition",Map.of("nodes",List.of(node("bad","SET","target","task.bad","value",true))));
        assertThatThrownBy(()->service.save(request)).isInstanceOf(WcsException.class);
        assertThat(repository.program(text(p,"id"),1)).isEqualTo(before);assertThat(service.project(text(p,"id")).get("files")).isEqualTo(oldFiles);
    }
    @Test void existingDatabaseProgramGetsProjectWithoutChangingDefinitionOrIdentity()throws Exception {
        String id=UUID.randomUUID().toString();var definition=Map.<String,Object>of("nodes",List.of(node("old","REPEAT","condition","true","children",List.of(node("set","SET","target","task.ok","value",true)))));
        repository.createProgram(id,1,"旧工程-"+id,definition);var before=repository.program(id,1);projects.migrateExisting();var after=repository.program(id,1);
        assertThat(after.get("definition")).isEqualTo(before.get("definition"));assertThat(after.get("version")).isEqualTo(before.get("version"));assertThat(after.get("updated_at")).isEqualTo(before.get("updated_at"));
        assertThat(after.get("project_path")).isNotNull();assertThat(service.project(id)).containsKeys("files","program");assertThat(end(start(after))).containsEntry("state","completed");
    }
    @Test void migratedDuplicateNamesKeepTheirOwnProjectOnSubsequentSave() {
        String name="同名旧程序-"+UUID.randomUUID(),a=UUID.randomUUID().toString(),b=UUID.randomUUID().toString();var def=Map.<String,Object>of("nodes",List.of());
        repository.createProgram(a,1,name,def);repository.createProgram(b,1,name,def);projects.migrateExisting();
        var one=repository.program(a,1);var two=repository.program(b,1);assertThat(one.get("project_path")).isNotEqualTo(two.get("project_path"));
        for(var row:List.of(one,two)){var saved=service.save(row);assertThat(saved).containsEntry("name",name).containsEntry("project_path",row.get("project_path"));assertThat(service.project(text(saved,"id"))).containsKey("files");}
    }
    @Test void protocolExecutesRealSimulatorAndPersistsNativeOutputs()throws Exception {
        var a=device();String id=start(save(List.of(protocol(a,"move"))));var done=end(id);
        assertThat(done).containsEntry("state","completed").containsEntry("error_code","0");
        assertThat(number(object(done.get("parameters")).get("arrived"))).isEqualTo(7);
        assertThat(((Number)sims.find(a.getId()).orElseThrow().get("status_Position")).longValue()).isEqualTo(7);
        assertThat(jdbc.queryForObject("select count(*) from wcs_task where app_id=? and status='completed'",Long.class,a.getId())).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from wcs_program_event where run_id=? and event_type='protocolResult'",Long.class,id)).isEqualTo(1);
        assertThat(leaseCount(a.getId())).isZero();
    }
    @Test void sameApplicationSerializesWhileDifferentApplicationsAdvance()throws Exception {
        var a=device();var b=device();var p=save(List.of(protocol(a,"same")));String one=start(p);
        await(()->leaseCount(a.getId())==1,5000,false);String two=start(p),other=start(save(List.of(protocol(b,"other"))));
        await(()->"waiting_application".equals(detail(two).get("state"))&&leaseCount(b.getId())==1,5000,false);
        assertThat(jdbc.queryForObject("select count(*) from wcs_task where app_id=?",Long.class,a.getId())).isEqualTo(1);
        for(String id:List.of(one,two,other))assertThat(end(id)).containsEntry("state","completed");
        assertThat(jdbc.queryForObject("select count(*) from wcs_task where app_id=? and status='completed'",Long.class,a.getId())).isEqualTo(2);
    }
    @Test void tenIndependentWorkersRunAndEleventhHasNoQueue()throws Exception {
        var p=save(List.of(node("wait","WAIT","durationMs",60000)));
        for(int i=0;i<10;i++)start(p);
        await(()->started.stream().allMatch(id->"wait".equals(detail(id).get("current_node"))),10000,false);
        assertThatThrownBy(()->start(p)).isInstanceOf(WcsException.class).satisfies(e->assertThat(((WcsException)e).getCode()).isEqualTo(429));
        assertThat(started).hasSize(10);
        for(String id:started)service.control(id,"stop");
        for(String id:started)assertThat(end(id)).containsEntry("state","cancelled");
    }
    @Test void waitingForActiveApplicationHasSeparateTimeoutAndDoesNotSend()throws Exception {
        var a=device();var ownerProgram=save(List.of(protocol(a,"owner")));String owner=start(ownerProgram);
        await(()->leaseCount(a.getId())==1,5000,false);
        var waitNode=protocol(a,"wait");waitNode.put("timeoutMs",300);String waiter=start(save(List.of(waitNode)));
        await(()->detail(waiter).get("finished_at")!=null,5000,false);
        assertThat(detail(waiter)).containsEntry("error_code","APPLICATION_WAIT_TIMEOUT");
        assertThat(repository.leases(waiter)).isEmpty();assertThat(leaseCount(a.getId())).isOne();
        assertThat(jdbc.queryForObject("select count(*) from wcs_task where app_id=?",Long.class,a.getId())).isOne();
        assertThat(end(owner)).containsEntry("state","completed");
    }
    @Test void pausePreservesStackAndParametersResumeFinishes()throws Exception {
        String id=start(save(List.of(node("set","SET","target","task.count","value",3),node("wait","WAIT","durationMs",1000),node("end","SET","target","task.count","value",Map.of("expr","task.count+1")))));
        await(()->"wait".equals(detail(id).get("current_node")),5000,false);service.control(id,"pause");
        await(()->"paused".equals(detail(id).get("state")),5000,false);Thread.sleep(300);
        assertThat(detail(id)).containsEntry("current_node","wait");assertThat(number(object(detail(id).get("parameters")).get("count"))).isEqualTo(3);
        service.control(id,"resume");assertThat(end(id)).containsEntry("state","completed");
        assertThat(number(object(detail(id).get("parameters")).get("count"))).isEqualTo(4);
    }
    @Test void repeatCountRunsExactlyThreeRealProtocolsAndThenContinues()throws Exception {
        var app=device();String id=start(save(List.of(node("repeat","REPEAT","repeatMode","count","repeatCount",3,
                "children",List.of(protocol(app,"move"))),node("next","SET","target","task.finished","value",true))));
        var done=end(id);assertThat(done).containsEntry("state","completed");
        assertThat(object(done.get("parameters"))).containsEntry("finished",true);
        assertThat(jdbc.queryForObject("select count(*) from wcs_task where app_id=? and status='completed'",Long.class,app.getId())).isEqualTo(3);
        assertThat(jdbc.queryForObject("select count(*) from wcs_program_event where run_id=? and event_type='iteration'",Long.class,id)).isEqualTo(3);
        assertThat(leaseCount(app.getId())).isZero();
    }
    @Test void foreverRepeatPausesResumesAndStopsWithoutExecutingNextNode()throws Exception {
        String id=start(save(List.of(node("repeat","REPEAT","repeatMode","forever","children",List.of(
                node("inc","SET","target","task.count","value",Map.of("expr","(task.count||0)+1")))),node("next","SET","target","task.after","value",true))));
        await(()->number(object(detail(id).get("parameters")).getOrDefault("count",0))>=3,5000,false);
        service.control(id,"pause");await(()->"paused".equals(detail(id).get("state")),5000,false);
        long count=number(object(detail(id).get("parameters")).get("count"));Thread.sleep(250);
        assertThat(number(object(detail(id).get("parameters")).get("count"))).isEqualTo(count);
        service.control(id,"resume");await(()->number(object(detail(id).get("parameters")).get("count"))>count,5000,false);
        service.control(id,"stop");var done=end(id);assertThat(done).containsEntry("state","cancelled");
        assertThat(object(done.get("parameters"))).doesNotContainKey("after");
    }
    @Test void repeatModeAndCountAreValidatedAndLegacyConditionsRemainSupported() {
        for(Object count:List.of(0,-1,1.5,1000001,"2"))
            assertThatThrownBy(()->save(List.of(node("r","REPEAT","repeatMode","count","repeatCount",count)))).isInstanceOf(WcsException.class);
        assertThatThrownBy(()->save(List.of(node("r","REPEAT","repeatMode","invalid")))).isInstanceOf(WcsException.class);
        assertThatThrownBy(()->save(List.of(node("r","REPEAT","repeatMode","count","repeatCount",2,"condition","true")))).isInstanceOf(WcsException.class);
        assertThatThrownBy(()->save(List.of(node("r","REPEAT","repeatMode","count")))).isInstanceOf(WcsException.class);
        assertThat(save(List.of(node("r","REPEAT","condition","task.count >= 3")))).containsKey("id");
        assertThat(save(List.of(node("r","REPEAT","repeatMode","forever")))).containsKey("id");
    }
    @Test void pauseDuringProtocolWaitsForHandshakeAndDoesNotStartNextNode()throws Exception {
        var a=device();String id=start(save(List.of(protocol(a,"move"),node("next","SET","target","task.next","value",true))));
        await(()->jdbc.queryForObject("select count(*) from wcs_task where app_id=? and physical_started=true",Long.class,a.getId())>0,5000,false);
        service.control(id,"pause");assertThat(detail(id)).containsEntry("state","pausing");
        await(()->"paused".equals(detail(id).get("state")),10000,true);
        assertThat(object(detail(id).get("parameters"))).doesNotContainKey("next");assertThat(leaseCount(a.getId())).isZero();
        service.control(id,"resume");assertThat(end(id)).containsEntry("state","completed");
    }
    @Test void stopDuringSimulatedConveyorMotionCancelsDeviceAndCurrentStep() throws Exception {
        var app=device();
        var device=sims.find(app.getId()).orElseThrow();
        String id=start(save(List.of(protocol(app,"motion"),node("next","SET","target","task.next","value",true))));
        await(()->((Number)device.get("status_Task")).intValue()==1 && leaseCount(app.getId())==1,5000,false);
        service.control(id,"stop");
        await(()->detail(id).get("finished_at")!=null,5000,false);
        var stopped=detail(id);
        assertThat(stopped).containsEntry("state","cancelled").containsEntry("current_node","motion");
        assertThat(object(stopped.get("parameters"))).doesNotContainKey("next");
        assertThat(device.get("cmd_Stop")).isEqualTo(1);
        assertThat(device.get("status_Task")).isEqualTo(0);
        assertThat(device.get("status_Position")).isEqualTo(0);
        assertThat(leaseCount(app.getId())).isZero();
        assertThat(jdbc.queryForObject("select status from wcs_task where app_id=?",String.class,app.getId())).isEqualTo("cancelled");
    }
    @Test void nativeFaultCodeIsPreservedAndLeaseNeedsPhysicalReconciliation()throws Exception {
        var a=device();sims.find(a.getId()).orElseThrow().injectFault(18);String id=start(save(List.of(protocol(a,"fault"))));
        assertThat(end(id)).containsEntry("state","failed").containsEntry("error_code","18").containsEntry("error_source","application");
        assertThat(leaseCount(a.getId())).isEqualTo(1);
        assertThatThrownBy(()->service.release(a.getId(),id)).isInstanceOf(WcsException.class);
        sims.find(a.getId()).orElseThrow().reset();service.release(a.getId(),id);assertThat(leaseCount(a.getId())).isZero();
        assertThat(end(start(save(List.of(protocol(a,"after_reset")))))).containsEntry("state","completed");
    }
    @Test void protocolTimeoutRetainsLeaseAndCannotAccidentallyReplay()throws Exception {
        var a=device();var n=protocol(a,"timeout");n.put("timeoutMs",300);String id=start(save(List.of(n)));
        await(()->detail(id).get("finished_at")!=null,5000,false);
        assertThat(detail(id)).containsEntry("error_code","PROTOCOL_TIMEOUT");assertThat(leaseCount(a.getId())).isEqualTo(1);
        assertThatThrownBy(()->service.release(a.getId(),id)).isInstanceOf(WcsException.class);
        sims.find(a.getId()).orElseThrow().reset();service.release(a.getId(),id);assertThat(leaseCount(a.getId())).isZero();
        assertThat(jdbc.queryForObject("select count(*) from wcs_device_task_number_lease where app_id=?",Long.class,a.getId())).isZero();
    }
    @Test void childSnapshotAndParameterScopesRemainStableAcrossEdits()throws Exception {
        var child=save(List.of(node("child","SCRIPT","script","task.answer = task.x * 2;")));
        var root=save(List.of(node("wait","WAIT","durationMs",600),node("call","CALL","programId",child.get("id"),"inputs",Map.of("x",Map.of("expr","task.x")),"outputs",Map.of("answer","task.answer"))));
        service.parameter(Map.of("scopeId",root.get("id"),"name","x","type","number","value",5,"version",0));String id=start(root);
        child.put("definition",Map.of("nodes",List.of(node("child","SCRIPT","script","task.answer = 999;"))));service.save(child);
        assertThat(end(id)).containsEntry("state","completed");assertThat(number(object(detail(id).get("parameters")).get("answer"))).isEqualTo(10);
        assertThat(number(service.parameters(text(root,"id")).getFirst().get("value"))).isEqualTo(5);
    }
    @Test void systemParametersUseOptimisticVersionAndTypes()throws Exception {
        String key="count_"+UUID.randomUUID().toString().replace("-","");
        service.parameter(Map.of("scopeId","system","name",key,"type","number","value",1,"version",0));
        service.parameter(Map.of("scopeId","system","name",key,"type","number","value",2,"version",1));
        assertThatThrownBy(()->service.parameter(Map.of("scopeId","system","name",key,"type","number","value",3,"version",1))).isInstanceOf(WcsException.class);
        String id=start(save(List.of(node("set","SET","target","system."+key,"value",Map.of("expr","system."+key+"+5")))));assertThat(end(id)).containsEntry("state","completed");
        assertThat(number(repository.values(1,"system").get(key))).isEqualTo(7);
        assertThatThrownBy(()->repository.runtimeSet(1,key,"bad",3)).isInstanceOf(WcsException.class);
    }
    @Test void requestDeduplicationAndTenantRoleBoundaries()throws Exception {
        var p=save(List.of(node("w","WAIT","durationMs",400)));String request=UUID.randomUUID().toString();var input=Map.<String,Object>of("programId",p.get("id"),"requestId",request);var first=service.start(input);String id=text(first,"id");started.add(id);
        assertThat(service.start(input)).containsEntry("id",id);
        assertThatThrownBy(()->service.start(Map.of("programId",p.get("id"),"requestId",request,"parameters",Map.of("x",2)))).isInstanceOf(WcsException.class);
        auth(2,"admin");assertThatThrownBy(()->service.detail(id)).isInstanceOf(WcsException.class);auth(1,"operator");assertThatThrownBy(()->service.start(input)).isInstanceOf(WcsException.class);auth();end(id);
    }
    @Test void nodeValidationCyclesAndReferencesPreventInvalidExecution(){
        assertThatThrownBy(()->save(List.of(node("same","BLOCK"),node("same","WAIT")))).isInstanceOf(WcsException.class);
        var a=device();save(List.of(protocol(a,"owned")));assertThatThrownBy(()->references.assertUnreferenced(Set.of(a.getId()),Set.of())).isInstanceOf(WcsException.class);
        var p=save(List.of());p.put("definition",Map.of("nodes",List.of(node("call","CALL","programId",p.get("id")))));assertThatThrownBy(()->service.save(p)).isInstanceOf(WcsException.class);
        assertThat(nodes(object(repository.program(text(p,"id"),1).get("definition")).get("nodes"))).isEmpty();
    }
    @Test void generatedJavascriptExecutesNestedConditionsLoopsScriptsAndInlineCalls()throws Exception {
        var branch=node("choice","IF","condition","false","children",List.of(node("wrong","SET","target","task.wrong","value",true)),"branches",List.of(
            node("elseif","ELSEIF","condition","task.n === 2","children",List.of(node("ten","SCRIPT","script","task.n += 10;"))),
            node("else","ELSE","children",List.of(node("wrongElse","SET","target","task.wrongElse","value",true)))));
        var p=save(List.of(node("init","SET","target","task.n","value",0),node("while","WHILE","condition","task.n < 2","children",List.of(node("inc","SCRIPT","script","task.n++;"))),branch,
            node("repeat","REPEAT","repeatMode","count","repeatCount",2,"children",List.of(node("plus","SCRIPT","script","task.n++;","children",List.of(node("block","BLOCK","children",List.of(node("flag","SET","target","task.nested","value",true))))))),
            node("inline","CALL","children",List.of(node("last","SET","target","task.last","value",true)))));
        var result=end(start(p));assertThat(result).containsEntry("state","completed");assertThat(object(result.get("parameters"))).containsEntry("n",14).containsEntry("nested",true).containsEntry("last",true).doesNotContainKeys("wrong","wrongElse");
    }
    @Test void jsInfiniteLoopFailsWithoutCrashingJavaOrNextRun()throws Exception {
        String id=start(save(List.of(node("bad","SCRIPT","script","while(true){}"))));assertThat(end(id)).containsEntry("state","failed").containsEntry("error_code","JS_TIMEOUT");
        assertThat(end(start(save(List.of(node("ok","SET","target","task.alive","value",true)))))).containsEntry("state","completed");
    }
    @Test void restartMarksUnfinishedWithoutReplayAndRetainsLease(){
        var a=device();var p=save(List.of(protocol(a,"p")));String id=UUID.randomUUID().toString();repository.createRun(id,1,text(p,"id"),UUID.randomUUID().toString(),Map.of("nodes",List.of(),"parameters",Map.of()));
        assertThat(leases.acquire(a.getId(),id,"p")).isTrue();repository.recover();assertThat(repository.run(id,1)).containsEntry("state","interrupted");assertThat(repository.leases(id).getFirst()).containsEntry("uncertain",true);service.release(a.getId(),id);
    }
    @Test void postApiReturnsRuntimeAndRetiredQueueRoutesAreAbsent()throws Exception {
        String bearer=jwt.generateToken(new JwtUser(1L,"admin","admin","admin",1L,1L),60);
        var client=HttpClient.newHttpClient();var req=HttpRequest.newBuilder(URI.create("http://localhost:"+port+"/program/list")).header("Content-Type","application/json").header("Authorization","Bearer "+bearer).POST(HttpRequest.BodyPublishers.ofString("{}"));
        var response=client.send(req.build(),HttpResponse.BodyHandlers.ofString());assertThat(response.statusCode()).isEqualTo(200);assertThat(object(response.body())).containsEntry("isSuccess",true);
        for(String path:List.of("/task/create","/task/retry","/chain/create")){var old=req.uri(URI.create("http://localhost:"+port+path));var result=client.send(old.build(),HttpResponse.BodyHandlers.ofString());assertThat(result.statusCode()==404 || object(result.body()).get("code").equals(404)).isTrue();}
    }
}
