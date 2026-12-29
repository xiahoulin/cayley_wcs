package com.cayleywcs.adapter;

import com.cayleywcs.adapter.rm.*;
import com.cayleywcs.application.ApplicationService;
import com.cayleywcs.application.entity.ApplicationEntity;
import com.cayleywcs.auth.JwtUser;
import com.cayleywcs.device.agv.SeerProtocolService;
import com.cayleywcs.program.ProgramProtocolExecutor;
import com.cayleywcs.telemetry.SharedGatewayProvisioner;
import com.cayleywcs.protocol.ProtocolService;
import com.cayleywcs.protocol.contract.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Transactional;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test-flyway")
@Transactional
class RobotManagerContractIntegrationTest {
    @DynamicPropertySource static void database(DynamicPropertyRegistry r){
        if(System.getenv("WCS_TEST_DB_URL")!=null){r.add("spring.datasource.url",()->System.getenv("WCS_TEST_DB_URL"));r.add("spring.datasource.username",()->System.getenv("WCS_TEST_DB_USER"));r.add("spring.datasource.password",()->System.getenv("WCS_TEST_DB_PASSWORD"));r.add("spring.datasource.driver-class-name",()->"org.postgresql.Driver");r.add("spring.data.redis.port",()->System.getenv("WCS_TEST_REDIS_PORT"));}
    }
    @Autowired ApplicationService apps;
    @Autowired ProtocolService protocols;
    @Autowired ProtocolContractService contracts;
    @Autowired ProgramProtocolExecutor executor;
    @Autowired SeerProtocolService seer;
    @Autowired com.cayleywcs.program.ProgramApplicationLease leases;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;
    @BeforeEach void login(){SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(new JwtUser(1L,"admin","admin","admin",1L,1L),null,List.of()));}
    @AfterEach void logout(){SecurityContextHolder.clearContext();}
    ApplicationEntity register(){var a=new ApplicationEntity();a.setApp_code("RM_TEST_"+UUID.randomUUID());a.setApp_name("RM契约测试");a.setDirection("downstream");a.setDevice_type("agv");a.setAdapter_type("robot_manager");a.setConn_params(Map.of("rm_ip","127.0.0.1","rm_http_port",20041,"client_id","test","client_secret","test-only-not-a-secret","robot_id",1));return apps.create(a);}
    @Test void createsThreeIndependentReadyContractsWithoutChangingOriginalSeerApplications(){
        var before=apps.listAll().stream().filter(a->"seer_agv".equals(a.getAdapter_type())).map(a->List.of(a.getId(),a.getProtocol_id())).toList();
        var a=apps.getById(register().getId());assertThat(a.getConfiguration_state()).isEqualTo("active");assertThat(a.getConfiguration_epoch()).isPositive();
        assertThat(RmProtocolCatalog.operation(contracts.resolve(a).points())).isEqualTo("collect");
        var types=new HashMap<String,String>();
        contracts.resolve(a).points().forEach(point->types.put(point.getField_name(),point.getLogical_type()));
        assertThat(types).containsEntry("jack_jack_mode","BOOL").containsEntry("nav_containers","ARRAY<OBJECT>")
                .containsEntry("loc_reliabilities","ARRAY<JSON>").containsEntry("loc_correction_errs","ARRAY<JSON>");
        assertThat(jdbc.queryForObject("select count(*) from wcs_fault_code where app_id=?",Integer.class,a.getId())).isEqualTo(302);
        var catalog=executor.catalog(1).stream().filter(row->Objects.equals(row.get("app_id"),a.getId())).toList();
        assertThat(catalog).hasSize(3);assertThat(catalog).allSatisfy(row->assertThat(row.get("available")).as("%s",row.get("reason")).isEqualTo(true));
        assertThat(apps.listAll().stream().filter(x->"seer_agv".equals(x.getAdapter_type())).map(x->List.of(x.getId(),x.getProtocol_id())).toList()).isEqualTo(before);
    }
    @Test void importedGatewayDoesNotBlockRmAfterStartupSeedsDefaultSeerProtocols(){
        var rm=register();
        jdbc.update("""
                insert into wcs_application(app_code,app_name,app_key,device_type,adapter_type,conn_params,enabled,desired_state)
                values ('DR164_REFERENCE','网关关联档案','gateway-reference','agv','seer_agv','{}',true,'closed')
                """);
        long ref=jdbc.queryForObject("select id from wcs_application where app_code='DR164_REFERENCE'",Long.class);
        jdbc.update("""
                insert into wcs_sensor_gateway(tenant_id,agv_app_id,endpoint_ref,enabled,infrared_offset,infrared_min,infrared_max)
                values (1,?,'gateway-reference',true,0,0,100)
                """,ref);
        long gateway=jdbc.queryForObject("select id from wcs_sensor_gateway where agv_app_id=?",Long.class,ref);
        jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<Long>) db -> {
            try{return SharedGatewayProvisioner.provision(db,gateway,1);}
            catch(Exception e){throw new java.sql.SQLException(e);}
        });
        leases.assertWritableRoute(rm.getId());
        var reference=apps.getById(ref);
        seer.initialize(reference);
        assertThat(seer.navigationEnabled(reference)).isTrue();
        leases.assertWritableRoute(rm.getId());

        jdbc.update("update wcs_application set conn_params=? where id=?","{\"endpointRef\":\"other-agv\"}",ref);
        var nav=protocols.listAll().stream().filter(p->Objects.equals(p.getApp_id(),rm.getId())
                &&p.getProtocol_code().endsWith("_NAVIGATE")).findFirst().orElseThrow();
        var node=Map.<String,Object>of("appId",rm.getId(),"protocolId",nav.getId(),"operation","execute");
        var stop=new ExecutionStop.Scope();
        var control=new ProgramProtocolExecutor.Control(){
            public void checkpoint(){}
            public void progress(String step){}
            public void beforeMovement(){fail("设备身份不明时不应启动动作");}
        };
        assertThatThrownBy(()->executor.execute(run(),1,node,Map.of("station","AP2"),control,stop))
                .isInstanceOfSatisfying(ProgramProtocolExecutor.Failure.class,e->{
                    assertThat(e.code).isEqualTo("AGV_WRITE_IDENTITY_REQUIRED");
                    assertThat(e.getMessage()).contains("DR164_REFERENCE",rm.getApp_code());
                    assertThat(e.details).containsEntry("sent",false);
                });
        assertThat(stop.attempted()).isFalse();
    }
    @Test void navigationMetadataEditKeepsCollectionAnchorAndSavedNodeIdentity(){
        var a=register();var primary=a.getProtocol_id();var nav=protocols.listAll().stream().filter(p->Objects.equals(p.getApp_id(),a.getId())&&p.getProtocol_code().endsWith("_NAVIGATE")).findFirst().orElseThrow();
        var old=nav.getId();var point=protocols.listPoints(nav.getId()).stream().filter(p->"station".equals(p.getField_name())).findFirst().orElseThrow();point.setSymbol_name("新的站点名称标签");protocols.updatePoint(point);
        assertThat(apps.getById(a.getId()).getProtocol_id()).isEqualTo(primary);
        executor.validateNode(Map.of("appId",a.getId(),"protocolId",old,"operation","execute","inputs",Map.of("station","AP0"),"outputs",Map.of("arrived","task.arrived")),1);
    }
    @Test void heightValidationUsesUserConfirmedNativeMaximumAndDoesNotMixActionsIntoCollection(){
        var a=register();var lift=protocols.listAll().stream().filter(p->Objects.equals(p.getApp_id(),a.getId())&&p.getProtocol_code().endsWith("_LIFT")).findFirst().orElseThrow();var snap=contracts.resolveRevision(lift.getId(),"agv");
        assertThat(contracts.validatePayload(snap,Map.of("height",0.06))).containsEntry("height",0.06);
        assertThatThrownBy(()->contracts.validatePayload(snap,Map.of("height",0.061))).hasMessageContaining("最大");
        var adapter=new RobotManagerAdapter();assertThat(adapter.collectionCapability(new AdapterContext(a,lift,snap.points())).supported()).isFalse();
    }
    String run(){String program=UUID.randomUUID().toString(),run=UUID.randomUUID().toString();jdbc.update("insert into wcs_program(id,tenant_id,name,definition,updated_at) values(?,1,'RM lease test','{\"nodes\":[]}',0)",program);jdbc.update("insert into wcs_program_run(id,tenant_id,program_id,request_id,state,snapshot,started_at) values(?,1,?,?,'running','{}',0)",run,program,UUID.randomUUID().toString());return run;}
    @Test void interruptedRmCallerRequiresReconciliationAndActiveCallerCannotBeStolen(){
        var app=register();String old=run(),next=run(),third=run();assertThat(leases.acquire(app.getId(),old,"old")).isTrue();leases.uncertain(app.getId(),old);jdbc.update("update wcs_program_run set state='interrupted',finished_at=1 where id=?",old);
        assertThatThrownBy(()->leases.acquire(app.getId(),next,"next")).isInstanceOf(ProgramProtocolExecutor.Failure.class);
        assertThat(jdbc.queryForObject("select run_id from wcs_program_app_lease where app_id=?",String.class,app.getId())).isEqualTo(old);
        leases.release(app.getId(),old);
        assertThat(leases.acquire(app.getId(),next,"next")).isTrue();assertThat(jdbc.queryForObject("select run_id from wcs_program_app_lease where app_id=?",String.class,app.getId())).isEqualTo(next);
        leases.uncertain(app.getId(),next);assertThatThrownBy(()->leases.acquire(app.getId(),third,"third")).isInstanceOf(ProgramProtocolExecutor.Failure.class);assertThat(jdbc.queryForObject("select run_id from wcs_program_app_lease where app_id=?",String.class,app.getId())).isEqualTo(next);
    }
    @Test void finishedDirectSeerCallerKeepsItsExistingReconciliationPolicy(){
        var app=new ApplicationEntity();app.setApp_code("DIRECT_"+UUID.randomUUID());app.setApp_name("原仙工策略");app.setAdapter_type("seer_agv");app.setDevice_type("agv");app.setDirection("downstream");app.setConn_params(Map.of("ip","127.0.0.1"));app=apps.create(app);
        long appId=app.getId();String old=run(),next=run();assertThat(leases.acquire(appId,old,"old")).isTrue();leases.uncertain(appId,old);jdbc.update("update wcs_program_run set state='interrupted',finished_at=1 where id=?",old);
        assertThatThrownBy(()->leases.acquire(appId,next,"next")).isInstanceOf(ProgramProtocolExecutor.Failure.class);assertThat(jdbc.queryForObject("select run_id from wcs_program_app_lease where app_id=?",String.class,appId)).isEqualTo(old);
    }
}
