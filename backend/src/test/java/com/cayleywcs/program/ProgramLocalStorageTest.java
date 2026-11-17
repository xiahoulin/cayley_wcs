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
    @Test void existingProjectRetainsPathParametersAndSubprogramMappingsWhenSavedLocally() {
        var child=programs.save(request(name(),false));var existing=request(name(),false);existing.put("directory","legacy");
        var definition=Map.of("nodes",List.of(Map.of("id","call","type","CALL","programId",child.get("id"),"inputs",Map.of("station","AP0"),"outputs",Map.of("result","task.result"))));
        existing.put("definition",definition);var original=programs.save(existing);
        programs.parameter(Map.of("scopeId",original.get("id"),"name","station","type","string","value","AP0","version",0));
        var occupied=programs.save(request(name(),false));var request=update(original);request.put("name",occupied.get("name"));request.put("directory","");
        var saved=programs.save(request);
        assertThat(saved.get("id")).isEqualTo(original.get("id"));assertThat(saved.get("project_path")).isEqualTo(original.get("project_path"));
        assertThat(saved.get("definition")).isEqualTo(definition);assertThat(repository.values(1,text(saved,"id"))).containsEntry("station","AP0");
        assertThat(repository.program(text(occupied,"id"),1).get("definition")).isEqualTo(occupied.get("definition"));
        assertThat(programs.project(text(saved,"id"))).containsKey("files");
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
