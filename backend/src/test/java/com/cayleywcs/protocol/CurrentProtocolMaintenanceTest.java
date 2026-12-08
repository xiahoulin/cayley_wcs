package com.cayleywcs.protocol;

import static org.assertj.core.api.Assertions.*;
import com.cayleywcs.application.ApplicationService;
import com.cayleywcs.application.entity.ApplicationEntity;
import com.cayleywcs.auth.JwtUser;
import com.cayleywcs.connection.ConnectionManager;
import com.cayleywcs.device.agv.SeerProtocolService;
import com.cayleywcs.program.*;
import com.cayleywcs.protocol.contract.ProtocolContractService;
import com.cayleywcs.protocol.entity.ProtocolEntity;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:current_protocol;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH",
        "cayleywcs.connection.heartbeat-stale-ms=1000000000"})
@ActiveProfiles("test-flyway")
class CurrentProtocolMaintenanceTest {
    @org.springframework.test.context.DynamicPropertySource
    static void database(org.springframework.test.context.DynamicPropertyRegistry registry) {
        if(System.getenv("WCS_TEST_DB_URL")!=null) {
            registry.add("spring.datasource.url",()->System.getenv("WCS_TEST_DB_URL"));
            registry.add("spring.datasource.username",()->System.getenv("WCS_TEST_DB_USER"));
            registry.add("spring.datasource.password",()->System.getenv("WCS_TEST_DB_PASSWORD"));
            registry.add("spring.datasource.driver-class-name",()->"org.postgresql.Driver");
            registry.add("spring.data.redis.port",()->System.getenv("WCS_TEST_REDIS_PORT"));
        }
    }
    @Autowired ProtocolService protocols;
    @Autowired ProtocolContractService contracts;
    @Autowired ApplicationService apps;
    @Autowired ConnectionManager connections;
    @Autowired SeerProtocolService seer;
    @Autowired ProgramService programs;
    @Autowired ProgramProtocolExecutor executor;
    @Autowired JdbcTemplate jdbc;
    final List<Long> opened=new ArrayList<>();
    final List<String> runs=new ArrayList<>();
    @BeforeEach void authenticate(){SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(new JwtUser(1L,"admin","admin","admin",1L,1L),null,List.of()));}
    @AfterEach void cleanup()throws Exception {
        for(String id:runs)if(programs.detail(id).get("finished_at")==null){programs.control(id,"stop");awaitEnd(id);}
        for(Long app:opened)if(connections.isOpen(app))connections.close(app);
        SecurityContextHolder.clearContext();
    }
    ApplicationEntity register(String type,String adapter) {
        var app=new ApplicationEntity();app.setApp_code("CURRENT_"+UUID.randomUUID());app.setApp_name("当前协议测试");
        app.setDirection("downstream");app.setDevice_type(type);app.setAdapter_type(adapter);app.setConn_params("seer_agv".equals(adapter)?Map.of("ip","127.0.0.1"):Map.of());
        return apps.create(app);
    }
    ApplicationEntity device() {
        var app=register("conveyor","standard");
        var source=protocols.listAll().stream().filter(p->"CONVEYOR_SIM".equals(p.getProtocol_code())).findFirst().orElseThrow();
        var copy=protocols.cloneDraft(source.getId(),app.getId());protocols.update(copy);
        return apps.getById(app.getId());
    }
    Map<String,Object> node(ApplicationEntity app){return Map.of("id","read","type","PROTOCOL","appId",app.getId(),"protocolId",app.getProtocol_id(),"operation","read","inputs",Map.of(),"outputs",Map.of("status_Position","task.position"));}
    Map<String,Object> save(List<Map<String,Object>> nodes){return programs.save(Map.of("name","current-"+UUID.randomUUID(),"definition",Map.of("nodes",nodes)));}
    String start(Map<String,Object> program){String id=String.valueOf(programs.start(Map.of("programId",program.get("id"),"requestId",UUID.randomUUID().toString())).get("id"));runs.add(id);return id;}
    Map<String,Object> awaitEnd(String id)throws Exception {
        long deadline=System.nanoTime()+10_000_000_000L;
        while(programs.detail(id).get("finished_at")==null && System.nanoTime()<deadline)Thread.sleep(30);
        var run=programs.detail(id);assertThat(run.get("finished_at")).as("run=%s",run).isNotNull();return run;
    }
    @Test void metadataKeepsProtocolIdentityWithoutASecondDefinition() {
        var app=device();var p=protocols.getById(app.getProtocol_id());long id=p.getId();var prior=contracts.resolve(app);
        p.setProtocol_name("同一协议直接维护");var saved=protocols.update(p);
        assertThat(saved.getId()).isEqualTo(id);
        assertThat(saved.getProtocol_name()).isEqualTo("同一协议直接维护");assertThat(saved.getLifecycle_state()).isEqualTo("published");
        assertThat(contracts.resolveRevision(prior.id(),"conveyor").fingerprint()).isEqualTo(prior.fingerprint());
        assertThat(protocols.listAll().stream().filter(row->Objects.equals(row.getApp_id(),app.getId()))).hasSize(1);
    }
    @Test void copyKeepsIndependentPointIdsAndDoesNotReplaceTheSelectedProtocol() {
        var app=device();var source=protocols.getById(app.getProtocol_id());
        var copy=protocols.cloneDraft(source.getId());
        var json=new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules();
        assertThat(json.valueToTree(copy).has("version")).isFalse();
        assertThat(json.valueToTree(copy).has("published_revision_id")).isFalse();
        assertThat(json.valueToTree(app).has("protocol_revision_id")).isFalse();
        assertThat(copy.getLifecycle_state()).isEqualTo("published");
        assertThat(apps.getById(app.getId()).getProtocol_id()).isEqualTo(source.getId());
        var before=protocols.listPoints(source.getId());var changed=protocols.listPoints(copy.getId()).getFirst();
        assertThat(before).noneMatch(p->Objects.equals(p.getId(),changed.getId()));
        changed.setDescription("独立副本");protocols.updatePoint(changed);
        assertThat(protocols.listPoints(source.getId())).noneMatch(p->"独立副本".equals(p.getDescription()));
        assertThat(apps.getById(app.getId()).getProtocol_id()).isEqualTo(source.getId());
        assertThat(jdbc.queryForObject("select count(*) from information_schema.columns where table_schema='public' and (table_name='wcs_protocol_revision' or (table_name='wcs_protocol' and column_name in ('version','published_revision_id')))",Long.class)).isZero();
    }
    @Test void pointSaveUpdatesCurrentProtocolAndExistingProgramUsesItsStableId()throws Exception {
        var app=device();var program=save(List.of(node(app)));long oldId=app.getProtocol_id();
        var point=protocols.listPoints(app.getProtocol_id()).stream().filter(p->"status_Position".equals(p.getField_name())).findFirst().orElseThrow();
        point.setDescription("保存即生效");protocols.updatePoint(point);
        var current=apps.getById(app.getId());assertThat(current.getProtocol_id()).isEqualTo(oldId);
        assertThat(contracts.resolve(current).points()).anySatisfy(p->{assertThat(p.getField_name()).isEqualTo("status_Position");assertThat(p.getDescription()).isEqualTo("保存即生效");});
        assertThat(contracts.resolveRevision(oldId,"conveyor").points()).anyMatch(p->"保存即生效".equals(p.getDescription()));
        assertThat(programs.list().stream().filter(p->p.get("id").equals(program.get("id"))).findFirst().orElseThrow().get("definition")).isEqualTo(program.get("definition"));
        connections.open(app.getId());opened.add(app.getId());var run=awaitEnd(start(program));
        assertThat(run.get("state")).isEqualTo("completed");assertThat(ProgramJson.object(run.get("parameters"))).containsEntry("position",0);
    }
    @Test void invalidPublishedPointChangeRollsBackPointsAndCurrentPointers() {
        var app=device();var point=protocols.listPoints(app.getProtocol_id()).getFirst();
        long count=protocols.listPoints(app.getProtocol_id()).size();
        assertThatThrownBy(()->protocols.deletePoint(point.getId(),point.getRow_version())).isInstanceOf(com.cayleywcs.common.exception.WcsException.class);
        assertThat(protocols.listPoints(app.getProtocol_id())).hasSize((int)count);
        assertThat(apps.getById(app.getId()).getProtocol_id()).isEqualTo(app.getProtocol_id());
    }
    @Test void staleApplicationEditorKeepsTheSameProtocolIdentity() {
        var old=device();var point=protocols.listPoints(old.getProtocol_id()).getFirst();point.setDescription("新定义");protocols.updatePoint(point);
        var revision=apps.getById(old.getId()).getProtocol_id();assertThat(revision).isEqualTo(old.getProtocol_id());
        old.setApp_name("保存旧页面");assertThat(apps.update(old).getProtocol_id()).isEqualTo(revision);
    }
    @Test void connectedApplicationReloadsCurrentPointsAndKeepsOpenIntent()throws Exception {
        var app=device();connections.open(app.getId());opened.add(app.getId());
        long deadline=System.nanoTime()+5_000_000_000L;
        while(!"RUNNING".equals(connections.snapshot(app.getId()).state()) && System.nanoTime()<deadline)Thread.sleep(30);
        var point=protocols.listPoints(app.getProtocol_id()).getFirst();point.setDescription("已连接时保存并重载");protocols.updatePoint(point);
        var current=apps.getById(app.getId());
        assertThat(current.getDesired_state()).isEqualTo("open");
        assertThat(current.getConfiguration_epoch()).isGreaterThan(app.getConfiguration_epoch());
        assertThat(connections.isOpen(app.getId())).isTrue();assertThat(connections.matchesConfiguration(current)).isTrue();
    }
    @Test void seerIndependentFunctionBindingTracksSameProtocolOnSave() {
        var app=register("agv","seer_agv");var nav=seer.binding(app,3051);var state=seer.binding(app,1020);
        var point=protocols.listPoints(nav.protocolId()).getFirst();point.setDescription("导航协议直接修改");protocols.updatePoint(point);
        var current=apps.getById(app.getId());var latest=seer.binding(current,3051);
        assertThat(latest.protocolId()).isEqualTo(nav.protocolId());assertThat(latest.id()).isEqualTo(nav.id());
        assertThat(seer.binding(current,1020).id()).isEqualTo(state.id());assertThat(current.getProtocol_id()).isEqualTo(app.getProtocol_id());
        assertThat(current.getConfiguration_epoch()).isGreaterThan(app.getConfiguration_epoch());
        assertThat(contracts.resolveRevision(nav.id(),"agv").points()).anyMatch(p->"导航协议直接修改".equals(p.getDescription()));
    }
    @Test void runningProgramPreventsMidProgramConfigurationChangesEvenBetweenProtocolNodes()throws Exception {
        var app=device();var program=save(List.of(Map.of("id","wait","type","WAIT","durationMs",60000),node(app)));String id=start(program);
        var point=protocols.listPoints(app.getProtocol_id()).getFirst();long prior=point.getRow_version();point.setDescription("不能在运行期间切换");
        assertThatThrownBy(()->protocols.updatePoint(point)).hasMessageContaining("程序仍在运行");
        assertThat(protocols.listPoints(app.getProtocol_id()).stream().filter(p->p.getId().equals(point.getId())).findFirst().orElseThrow().getRow_version()).isEqualTo(prior);
        programs.control(id,"stop");awaitEnd(id);
    }
    @Test void historicalSnapshotCannotBypassApplicationOwnership() {
        var a=device();var b=device();var n=new HashMap<>(node(a));n.put("appId",b.getId());
        assertThatThrownBy(()->executor.validateNode(n,1)).hasMessageContaining("不属于该应用");
    }
    @Test void completeNewProtocolBecomesCurrentWithoutPublicationOrVersionSelection() {
        var app=register("conveyor","standard");var source=protocols.listAll().stream().filter(p->"CONVEYOR_SIM".equals(p.getProtocol_code())).findFirst().orElseThrow();
        var p=new ProtocolEntity();p.setApp_id(app.getId());p.setProtocol_code("NEW_CURRENT");p.setProtocol_name("自动就绪");p.setProtocol_type("sim");p=protocols.create(p);
        var points=protocols.listPoints(source.getId());
        for(int i=0;i<points.size();i++){var point=points.get(i);point.setId(null);point.setProtocol_id(p.getId());protocols.createPoint(point);if(i<points.size()-1)assertThat(apps.getById(app.getId()).getProtocol_id()).isNull();}
        var current=apps.getById(app.getId());assertThat(current.getProtocol_id()).isEqualTo(p.getId());assertThat(current.getConfiguration_state()).isEqualTo("active");
        assertThat(contracts.resolve(current).points()).hasSize(points.size());
    }
}
