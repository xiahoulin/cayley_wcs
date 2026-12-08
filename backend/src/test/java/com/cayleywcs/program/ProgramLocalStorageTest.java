package com.cayleywcs.program;

import static com.cayleywcs.program.ProgramJson.*;
import static org.assertj.core.api.Assertions.*;
import com.cayleywcs.auth.JwtService;
import com.cayleywcs.auth.JwtUser;
import com.cayleywcs.common.exception.WcsException;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.*;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test-flyway")
@EnabledIfEnvironmentVariable(named="WCS_TEST_DB_URL",matches=".+")
class ProgramLocalStorageTest {
    static final Path ROOT=createRoot();
    static Path createRoot(){try{return Files.createTempDirectory("wcs-local-storage-test-");}catch(java.io.IOException e){throw new java.io.UncheckedIOException(e);}}
    @DynamicPropertySource static void properties(DynamicPropertyRegistry registry) {
        registry.add("cayleywcs.program.root",()->ROOT.toString());
        registry.add("spring.datasource.url",()->System.getenv("WCS_TEST_DB_URL"));
        registry.add("spring.datasource.username",()->System.getenv("WCS_TEST_DB_USER"));
        registry.add("spring.datasource.password",()->System.getenv("WCS_TEST_DB_PASSWORD"));
        registry.add("spring.datasource.driver-class-name",()->"org.postgresql.Driver");
        registry.add("spring.data.redis.port",()->System.getenv("WCS_TEST_REDIS_PORT"));
    }
    @Autowired ProgramService programs;
    @Autowired ProgramRepository repository;
    @Autowired TaskPublicationService publications;
    @Autowired TaskManagementService management;
    @Autowired OpenProgramRepository open;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactions;
    @Autowired TaskProtocolNames protocolNames;
    @Autowired com.cayleywcs.protocol.ProtocolService protocolService;
    @Autowired com.cayleywcs.application.ApplicationService applicationService;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;
    @Autowired JwtService jwt;
    @LocalServerPort int port;
    @BeforeEach void authenticate(){auth(1);}
    @AfterEach void logout(){SecurityContextHolder.clearContext();}
    @AfterAll static void removeFiles()throws Exception {
        assertThat(ROOT.toAbsolutePath().normalize()).startsWith(Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath().normalize());
        try(var paths=Files.walk(ROOT)){for(Path path:paths.sorted(Comparator.reverseOrder()).toList())Files.delete(path);}
    }
    void auth(long tenant){SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(new JwtUser(1L,"admin","admin","admin",tenant,1L),null,List.of()));}
    Map<String,Object> definition(int value){return Map.of("nodes",List.of(Map.of("id","value","type","SET","target","task.saved","value",value)));}
    Map<String,Object> request(String name,boolean local){var request=new LinkedHashMap<String,Object>();request.put("name",name);request.put("definition",definition(1));if(local)request.put("storage","local");return request;}
    Map<String,Object> update(Map<String,Object> program){var request=new LinkedHashMap<>(program);request.put("storage","local");return request;}
    String name(){return "local-"+UUID.randomUUID();}
    Path folder(Map<String,Object> program){return ROOT.resolve(text(program,"project_path"));}
    Map<String,Object> httpSave(Map<String,Object> request)throws Exception {
        String token=jwt.generateToken(new JwtUser(1L,"admin","admin","admin",1L,1L),5);
        var response=HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/program/save"))
            .header("Content-Type","application/json").header("Authorization","Bearer "+token)
            .POST(HttpRequest.BodyPublishers.ofString(encode(request))).build(),HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);var result=object(parse(response.body()));
        assertThat(result).as(response.body()).containsEntry("isSuccess",true);return object(result.get("data"));
    }
    @Test void localHttpSavesAllowDefaultNamesEvenWithAnExistingLegacyProject()throws Exception {
        var legacy=programs.save(request("新程序",false));String before=Files.readString(folder(legacy).resolve("steps.xml"));
        var first=httpSave(request("新程序",true));var second=httpSave(request("新程序",true));
        assertThat(first.get("id")).isNotEqualTo(second.get("id")).isNotEqualTo(legacy.get("id"));
        for(var program:List.of(first,second)) {
            assertThat(text(program,"project_path")).isEqualTo(".runtime/"+program.get("id"));
            var files=object(programs.project(text(program,"id")).get("files"));
            assertThat(Files.readString(folder(program).resolve("program.js"))).isEqualTo(files.get("program.js"));
            assertThat(ProgramProjectCodec.parseXml(text(files,"steps.xml")).main()).isEqualTo(program.get("id"));
        }
        assertThat(Files.readString(folder(legacy).resolve("steps.xml"))).isEqualTo(before);
    }
    @Test void repeatSaveAndRenameKeepOneIdentityAndExecuteTheUpdatedJavascript()throws Exception {
        var original=programs.save(request(name(),true));int count=programs.list().size();
        var request=update(original);request.put("name",name());request.put("definition",definition(7));request.put("directory","C:\\Users\\LocalPrograms");
        var saved=programs.save(request);saved=programs.save(update(saved));
        assertThat(saved.get("id")).isEqualTo(original.get("id"));assertThat(saved.get("project_path")).isEqualTo(original.get("project_path"));
        assertThat(programs.list()).hasSize(count);
        String run=text(programs.start(Map.of("programId",saved.get("id"),"requestId",UUID.randomUUID().toString())),"id");
        long deadline=System.nanoTime()+10_000_000_000L;
        try {
            while(programs.detail(run).get("finished_at")==null&&System.nanoTime()<deadline)Thread.sleep(30);
            var result=programs.detail(run);assertThat(result.get("state")).as(result.toString()).isEqualTo("completed");
            assertThat(object(result.get("parameters"))).containsEntry("saved",7);
        } finally {if(programs.detail(run).get("finished_at")==null)programs.control(run,"stop");}
    }

    @Test @org.springframework.transaction.annotation.Transactional
    void protocolNamesFollowTheLiveCatalogAndCopiesRemainIndependent() {
        var app=new com.cayleywcs.application.entity.ApplicationEntity();
        app.setApp_code("TASK_NAME_"+UUID.randomUUID());app.setApp_name("协议来源");app.setDirection("upstream");
        app.setDevice_type("none");app.setEnabled(true);app.setConn_params(Map.of());app.setMax_retry(1L);
        app.setHeartbeat_interval_ms(1000L);long owner=applicationService.create(app).getId();
        long template=jdbc.queryForObject("select id from wcs_protocol where protocol_code='HTTP_DEVICE_CONTRACT' and tenant_id=1",Long.class);
        var p=protocolService.cloneDraft(template,owner);p.setProtocol_name("HTTP设备点位协议");
        p=protocolService.update(p);long first=p.getId();
        var root=Map.<String,Object>of("ownerAppId",owner,"protocolMode","stacker","protocolId",first);
        assertThat(protocolNames.forTenant(1).resolve(root).label()).isEqualTo("HTTP设备点位协议");
        assertThat(publications.deviceChoices(1,owner,null)).containsExactly(new TaskProtocolNames.DeviceChoice(first,"HTTP设备点位协议"));
        var fields=publications.stackerPoints(1,owner,first);
        assertThat(fields).filteredOn(f->"request".equals(f.get("direction"))).hasSize(8);
        p.setProtocol_name("上位 HTTP 点位");p=protocolService.update(p);
        assertThat(protocolNames.forTenant(1).resolve(root).label()).isEqualTo("上位 HTTP 点位");
        var next=protocolService.cloneDraft(first,owner);
        next.setProtocol_name("替代 HTTP 点位");next=protocolService.update(next);
        var settings=applicationService.getById(owner);settings.setProtocol_id(next.getId());applicationService.update(settings);
        assertThat(protocolService.getById(first).getProtocol_name()).isEqualTo("上位 HTTP 点位");
        assertThat(protocolNames.forTenant(1).resolve(root).label()).isEqualTo("所选协议不可用");
        assertThat(publications.deviceChoices(1,owner,null)).containsExactly(new TaskProtocolNames.DeviceChoice(next.getId(),"替代 HTTP 点位"));
        assertThatThrownBy(()->publications.stackerPoints(1,owner,first)).isInstanceOf(WcsException.class);
        assertThat(protocolNames.forTenant(2).resolve(root).label()).isEqualTo("所选协议不可用");
        publications.saveContract(1,Map.of("appId",owner,"code","stacker","name","自定义点位","points",List.of()));
        publications.saveContract(1,Map.of("appId",owner,"code","stacker","name","改名后的入参","points",List.of()));
        assertThat(publications.taskContracts(1,owner)).hasSize(1).first().satisfies(c->assertThat(c).doesNotContainKey("revision"));
        assertThat(protocolNames.forTenant(1).resolve(Map.of("protocolAppId",owner,"protocolCode","stacker")).label())
                .isEqualTo("改名后的入参");
    }

    @Test void publishesImmutableApplicationTaskWithTypedContractAndWithdrawsIt() {
        Long appId=jdbc.queryForObject("select id from wcs_application where app_code='WMS-MAIN' and tenant_id=1",Long.class);
        String protocolCode="CONTRACT_"+UUID.randomUUID(), taskCode="TASK_"+UUID.randomUUID();
        var input=Map.<String,Object>of("field_name","amount","symbol_name","数量","direction","request","logical_type","INT16",
                "required",true,"nullable",false,"constraints",Map.of("min",1,"max",9));
        var output=Map.<String,Object>of("field_name","result","direction","response","logical_type","INT16",
                "required",true,"nullable",false);
        publications.saveContract(1,Map.of("appId",appId,"code",protocolCode,"name","确认","points",List.of(input,output)));
        var child=Map.<String,Object>of("id","calculate","type","SET","target","task.total","value",Map.of("expr","task.quantity"));
        var root=Map.<String,Object>of("id","root","type","TASK","ownerAppId",appId,"taskCode",taskCode,
                "protocolCode",protocolCode,"inputMappings",Map.of("amount","task.quantity"),
                "outputMappings",Map.of("result","task.total"),"children",List.of(child));
        var saved=programs.save(Map.of("name",name(),"definition",Map.of("nodes",List.of(root))));
        String programId=text(saved,"id");
        var first=publications.publish(1,programId);
        assertThat(first.taskVersion()).isEqualTo(1);
        assertThat(publications.list(1,appId)).contains(first);
        assertThat(publications.list(2,appId)).isEmpty();
        var values=publications.normalizeInputs(first,Map.of("amount",4));
        assertThat(number(values.get("amount"))).isEqualTo(4);
        assertThat(number(publications.mapInputs(first,values).get("quantity"))).isEqualTo(4);
        assertThat(number(publications.normalizeOutputs(first,Map.of("total",4)).get("result"))).isEqualTo(4);
        assertThatThrownBy(()->publications.normalizeInputs(first,Map.of("amount",12))).isInstanceOf(WcsException.class);

        publications.saveContract(1,Map.of("appId",appId,"code",protocolCode,"name","确认 V2","points",List.of(input)));
        assertThatThrownBy(()->publications.find(1,appId,taskCode,1)).isInstanceOf(WcsException.class).hasMessageContaining("映射");
        // Point changes apply to future calls of the current publication immediately.
        var added=Map.<String,Object>of("field_name","batch","direction","request","logical_type","INT16","required",false,"nullable",true);
        publications.saveContract(1,Map.of("appId",appId,"code",protocolCode,"name","当前确认","points",List.of(input,output,added)));
        var edited=publications.find(1,appId,taskCode,first.taskVersion());
        assertThat(edited.protocolFingerprint()).isNotEqualTo(first.protocolFingerprint());
        assertThat(edited.inputs()).extracting(f->f.get("field_name")).contains("batch");
        assertThat(publications.mapInputs(edited,Map.of("amount",4,"batch",2))).containsEntry("batch",2);
        publications.saveContract(1,Map.of("appId",appId,"code",protocolCode,"name","确认","points",List.of(input,output)));
        var next=publications.publish(1,programId);
        assertThat(next.taskVersion()).isEqualTo(2);
        assertThat(next.snapshot()).isEqualTo(first.snapshot());
        assertThatThrownBy(()->publications.find(1,appId,taskCode,1)).isInstanceOf(WcsException.class);
        publications.withdraw(1,programId);
        assertThat(publications.published(1,programId)).isEmpty();
        assertThat(publications.list(1,appId)).noneMatch(p->p.programId().equals(programId));
    }
    @Test void existingProjectRetainsPathParametersAndSubprogramMappingsWhenSavedLocally() {
        var child=programs.save(request(name(),false));var existing=request(name(),false);existing.put("directory","legacy");
        var definition=Map.of("nodes",List.of(Map.of("id","call","type","CALL","programId",child.get("id"),"inputs",Map.of("station","AP0"),"outputs",Map.of("result","task.result"))));
        existing.put("definition",definition);var original=programs.save(existing);
        programs.parameter(Map.of("scopeId",original.get("id"),"name","station","type","string","value","AP0","version",0));
        var occupied=programs.save(request(name(),false));var request=update(original);request.put("name",occupied.get("name"));request.put("directory","");
        var saved=programs.save(request);
        assertThat(saved.get("id")).isEqualTo(original.get("id"));assertThat(saved.get("project_path")).isEqualTo(original.get("project_path"));
        assertThat(saved.get("definition")).isEqualTo(withTaskRoot(new LinkedHashMap<String,Object>(definition)));assertThat(repository.values(1,text(saved,"id"))).containsEntry("station","AP0");
        assertThat(repository.program(text(occupied,"id"),1).get("definition")).isEqualTo(occupied.get("definition"));
        assertThat(programs.project(text(saved,"id"))).containsKey("files");
    }

    TaskManagementService.Row entry(String id) {
        return management.list(1).rows().stream().filter(r->r.programId().equals(id)).findFirst().orElseThrow();
    }
    @Test void manageAllVersionsAndDeleteOnlyOwnedDataAndFiles()throws Exception {
        long owner=jdbc.queryForObject("select id from wcs_application where app_code='WMS-MAIN' and tenant_id=1",Long.class);
        String token=UUID.randomUUID().toString(),contract="CON_"+token,code="TASK_"+token,business="job-"+token;
        publications.saveContract(1,Map.of("appId",owner,"code",contract,"name","业务入参","points",List.of()));
        var root=Map.of("id","root","type","TASK","ownerAppId",owner,"taskName","测试管理","taskCode",code,
                "protocolCode",contract,"children",List.of(Map.of("id","wait","type","WAIT","durationMs",5)));
        var input=Map.<String,Object>of("name",name(),"definition",Map.of("nodes",List.of(root)),"storage","local");
        var kept=programs.save(request(name(),true));var project=programs.save(input);String id=text(project,"id");
        programs.parameter(Map.of("scopeId",id,"name","n","type","number","value",7,"version",0));
        var draft=entry(id);assertThat(draft.everPublished()).isFalse();
        assertThat(draft.callerCode()).isEqualTo("WMS-MAIN");assertThat(draft.taskName()).isEqualTo("测试管理");
        assertThat(draft.protocolLabel()).isEqualTo("业务入参");
        assertThat(management.list(2).rows()).noneMatch(r->r.programId().equals(id));
        assertThatThrownBy(()->management.delete(2,id,draft.managementToken())).isInstanceOf(WcsException.class);
        management.publish(1,id,draft.managementToken());
        assertThatThrownBy(()->management.delete(1,id,draft.managementToken())).hasMessageContaining("刷新");
        assertThat(entry(id).taskVersion()).isEqualTo(1);
        management.withdraw(1,id,entry(id).managementToken());
        assertThat(entry(id).everPublished()).isTrue();assertThat(entry(id).published()).isFalse();
        long version=management.publish(1,id,entry(id).managementToken()).taskVersion();assertThat(version).isEqualTo(2);
        String run=UUID.randomUUID().toString();
        var work=new OpenProgramRepository.Work(1,owner,business,"PROGRAM",run,code,version,null,"{}",null);
        open.admit(work,id,publications.find(1,owner,code,version).snapshot(),null);
        open.acceptCommand(work,token,"pause",number(repository.run(run,1).get("control_version")),"PENDING_BOUNDARY","one");
        open.claimMovement(work,owner,"step");
        repository.progress(run,Map.of("nodeId","wait","type","step"),1);
        String activeToken=entry(id).managementToken();
        assertThatThrownBy(()->management.delete(1,id,activeToken)).hasMessageContaining("运行");
        repository.finish(run,"completed","0","","ok",Map.of());
        jdbc.update("insert into wcs_program_app_lease(app_id,run_id,node_id,uncertain) values(?,?,?,true)",owner,run,"wait");
        assertThatThrownBy(()->management.delete(1,id,activeToken)).hasMessageContaining("占用");
        jdbc.update("delete from wcs_program_app_lease where run_id=?",run);
        jdbc.update("insert into wcs_task(task_no,app_id,tenant_id,status,idempotency_scope) values(?,?,1,'completed',?)",name(),owner,"program:run:"+run);
        Path dir=folder(project),unrelated=dir.resolve("operator-note.txt");Files.writeString(unrelated,"keep");
        management.delete(1,id,activeToken);
        assertThat(dir.resolve("program.js")).doesNotExist();assertThat(dir.resolve("steps.xml")).doesNotExist();
        assertThat(Files.readString(unrelated)).isEqualTo("keep");assertThat(folder(kept).resolve("steps.xml")).exists();
        assertThat(management.list(1).rows()).noneMatch(r->r.programId().equals(id));assertThat(repository.values(1,id)).isEmpty();
        for(String table:List.of("wcs_program_event","wcs_open_work","wcs_open_control","wcs_open_movement"))
            assertThat(jdbc.queryForObject("select count(*) from "+table+" where run_id=?",Long.class,run)).isZero();
        assertThat(jdbc.queryForList("select id from wcs_task where idempotency_scope=?","program:run:"+run)).isEmpty();
        assertThatThrownBy(()->repository.run(run,1)).isInstanceOf(WcsException.class);
        assertThatThrownBy(()->publications.find(1,owner,code,version)).isInstanceOf(WcsException.class);
        var next=programs.save(input);String nextId=text(next,"id");
        assertThat(management.publish(1,nextId,entry(nextId).managementToken()).taskVersion()).isEqualTo(3);
        assertThatThrownBy(()->open.admit(work,nextId,Map.of(),null)).hasMessageContaining("业务号");
        var direct=new OpenProgramRepository.Work(1,owner,business,"DIRECT",UUID.randomUUID().toString(),null,null,null,"{}",null);
        assertThatThrownBy(()->open.admit(direct,null,Map.of(),null)).hasMessageContaining("业务号");
        var stale=new OpenProgramRepository.Work(1,owner,"new-"+token,"PROGRAM",UUID.randomUUID().toString(),code,version,null,"{}",null);
        assertThatThrownBy(()->open.admit(stale,nextId,Map.of(),null)).hasMessageContaining("下架");
    }

    @Test void referencedSubprogramAndChangedProjectFilesArePreservedAndDeleteRollsBack()throws Exception {
        var child=programs.save(request(name(),true));String id=text(child,"id");
        var parent=request(name(),true);
        parent.put("definition",Map.of("nodes",List.of(Map.of("id","call","type","CALL","programId",id))));
        String parentId=text(programs.save(parent),"id");
        assertThatThrownBy(()->management.delete(1,id,entry(id).managementToken())).hasMessageContaining("子程序");
        management.delete(1,parentId,entry(parentId).managementToken());
        Path dir=folder(child),xml=dir.resolve("steps.xml"),js=dir.resolve("program.js");
        var original=Files.readString(xml);Files.writeString(xml,"externally changed");
        assertThatThrownBy(()->management.delete(1,id,entry(id).managementToken())).hasMessageContaining("文件");
        assertThat(js).exists();assertThat(Files.readString(xml)).isEqualTo("externally changed");
        Files.writeString(xml,original);
        var tx=new org.springframework.transaction.support.TransactionTemplate(transactions);
        tx.executeWithoutResult(status->{management.delete(1,id,entry(id).managementToken());assertThat(dir).doesNotExist();status.setRollbackOnly();});
        assertThat(entry(id).programId()).isEqualTo(id);assertThat(js).exists();assertThat(Files.readString(xml)).isEqualTo(original);
        management.delete(1,id,entry(id).managementToken());assertThat(dir).doesNotExist();
    }
    @Test void legacyClientsStillRejectDuplicatePathsWithoutChangingExistingFiles()throws Exception {
        String name=name();var existing=programs.save(request(name,false));String before=Files.readString(folder(existing).resolve("program.js"));int count=programs.list().size();
        assertThatThrownBy(()->programs.save(request(name,false))).isInstanceOfSatisfying(WcsException.class,e->assertThat(e.getCode()).isEqualTo(409));
        assertThat(programs.list()).hasSize(count);assertThat(Files.readString(folder(existing).resolve("program.js"))).isEqualTo(before);
    }
    @Test void localWriteFailureRollsBackNewDatabaseRow()throws Exception {
        auth(9);Path tenant=ROOT.resolve("tenant-9");Files.createDirectories(tenant.resolve(".runtime"));
        Path sentinel=tenant.resolve(".runtime/steps.xml");Files.writeString(sentinel,"another project");int count=programs.list().size();
        assertThatThrownBy(()->programs.save(request(name(),true))).isInstanceOfSatisfying(WcsException.class,e->assertThat(e.getCode()).isEqualTo(4223));
        assertThat(programs.list()).hasSize(count);assertThat(Files.readString(sentinel)).isEqualTo("another project");
    }
    @Test void localModeKeepsTenantOwnershipAndRejectsUnsafeProgramNames()throws Exception {
        var original=programs.save(request(name(),true));String before=Files.readString(folder(original).resolve("steps.xml"));
        auth(2);
        assertThatThrownBy(()->programs.save(update(original))).isInstanceOfSatisfying(WcsException.class,e->assertThat(e.getCode()).isEqualTo(404));
        assertThatThrownBy(()->programs.save(request("../unsafe",true))).isInstanceOf(WcsException.class);
        assertThat(programs.list()).isEmpty();assertThat(Files.readString(folder(original).resolve("steps.xml"))).isEqualTo(before);
    }
}
