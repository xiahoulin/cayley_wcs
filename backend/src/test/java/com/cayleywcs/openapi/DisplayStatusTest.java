package com.cayleywcs.openapi;

import com.cayleywcs.application.ApplicationService;
import com.cayleywcs.adapter.FaultFeedback;
import com.cayleywcs.application.entity.ApplicationEntity;
import com.cayleywcs.application.security.AppKeyAuthFilter;
import com.cayleywcs.connection.ConnectionManager;
import com.cayleywcs.connection.ConnectionSnapshot;
import com.cayleywcs.openapi.impl.DisplayStatusServiceImpl;
import com.cayleywcs.program.ProgramJson;
import com.cayleywcs.telemetry.polling.SensorPollingService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.*;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test-flyway")
class DisplayStatusTest {
    @Autowired ApplicationService applications;
    @Autowired JdbcTemplate jdbc;
    @Autowired NamedParameterJdbcTemplate namedJdbc;
    @Autowired DisplayStatusController programDisplay;
    @LocalServerPort int port;
    private final ObjectMapper json = new ObjectMapper();

    private JsonNode post(HttpClient client, String path, Map<String,Object> body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body))).build();
        return json.readTree(client.send(request, HttpResponse.BodyHandlers.ofString()).body());
    }

    @Test void tokenEnvelopeIntersectsCallerGrantAndRequestedDevices() throws Exception {
        ApplicationEntity self = applications.listAll().stream().filter(a -> "STACKER01".equals(a.getApp_code())).findFirst().orElseThrow();
        ApplicationEntity other = applications.listAll().stream().filter(a -> !a.getId().equals(self.getId())
                && "downstream".equals(a.getDirection())).findFirst().orElseThrow();
        try (var http = HttpClient.newHttpClient()) {
            var token = post(http, "/system/token", Map.of("app_id", self.getId().toString(), "app_key", self.getApp_key(),
                    "app_secret", self.getApp_secret(), "grant_type", "client_credentials"));
            assertThat(token.path("errcode").asInt(-1)).isZero();
            var response = post(http, "/open/device/display-status", Map.of("app_id", self.getId().toString(),
                    "app_key", self.getApp_key(), "access_token", token.at("/data/access_token").asText(),
                    "data", Map.of("appIds", List.of(self.getId(), other.getId()))));
            assertThat(response.path("errcode").asInt(-1)).as(response.toString()).isZero();
            assertThat(response.path("data").size()).isEqualTo(1);
            assertThat(response.at("/data/0/appId").asLong()).isEqualTo(self.getId());
            assertThat(response.at("/data/0/kind").asText()).isEqualTo("stacker");
            assertThat(response.path("data").toString()).doesNotContain("app_secret", "conn_params", "tasks");
            var active = post(http, "/open/program-task/display-active", Map.of("app_id", self.getId().toString(),
                    "app_key", self.getApp_key(), "access_token", token.at("/data/access_token").asText(),
                    "data", Map.of("appIds", List.of(self.getId()))));
            assertThat(active.path("errcode").asInt(-1)).as(active.toString()).isZero();
            assertThat(active.at("/data/rows").isArray()).isTrue();
        }
    }

    @Test @Transactional void taskDisplayUsesCallerWarehouseApplicationsAndCurrentRuntimePhase() {
        long caller = applications.listAll().stream().filter(a -> "STACKER01".equals(a.getApp_code()))
                .findFirst().orElseThrow().getId();
        long other = app("DISPLAY-OTHER-DEVICE", "agv", "seer_tcp");
        jdbc.update("insert into wcs_program(id,tenant_id,name,definition,updated_at) values('display-program',1,'工程','{}',1)");
        programRun("native-active", caller, caller, null, null, false);
        programRun("api-active", caller, caller, "api-001", null, false);
        programRun("wms-dispatch", caller, caller, "wms-001", caller, false);
        programRun("native-finished", caller, caller, null, null, true);
        programRun("different-device", caller, other, null, null, false);
        programRun("different-caller", other, caller, null, null, false);
        var http = new MockHttpServletRequest();
        http.setAttribute(AppKeyAuthFilter.ATTR_APP_ID, caller);
        http.setAttribute(AppKeyAuthFilter.ATTR_APP_TENANT_ID, 1L);
        var response = programDisplay.active(new DisplayStatusController.Query(List.of(caller, other)), http);
        var rows = json.valueToTree(response).at("/data/rows");
        assertThat(rows).extracting(row -> row.path("runId").asText()).containsExactly("api-active", "native-active");
        assertThat(rows.get(1).path("name").asText()).isEqualTo("测试往返");
        assertThat(rows.get(1).path("phase").asText()).isEqualTo("paused");
        assertThat(rows.get(1).at("/currentStep/label").asText()).isEqualTo("移动到 AP12");
        assertThat(rows.get(1).path("scopeAppIds").get(0).asLong()).isEqualTo(caller);
        assertThat(rows.toString()).doesNotContain("devicePayload");
        assertThat(json.valueToTree(programDisplay.active(new DisplayStatusController.Query(List.of(other)), http))
                .at("/data/rows").size()).isZero();
    }

    private void programRun(String runId, long owner, long device, String clientNo, Long dispatchDevice, boolean finished) {
        var snapshot = Map.of("nodes", List.of(Map.of("type", "TASK", "ownerAppId", owner, "taskName", "测试往返",
                "taskCode", "ROUND_TRIP", "children", List.of(Map.of("type", "PROTOCOL", "appId", device)))));
        jdbc.update("""
                insert into wcs_program_run(id,tenant_id,program_id,request_id,state,snapshot,started_at,updated_at,finished_at,last_step)
                values(?,1,'display-program',?,?,?,?,?,?,?)
                """, runId, runId, finished ? "completed" : "paused", ProgramJson.encode(snapshot), 100L, 101L,
                finished ? 102L : null, "{\"label\":\"移动到 AP12\",\"devicePayload\":\"private\"}");
        if (clientNo != null) jdbc.update("""
                insert into wcs_open_work(tenant_id,owner_app_id,client_task_no,mode,run_id,task_code,device_app_id,request_key)
                values(1,?,?,'PROGRAM',?,'ROUND_TRIP',?,'test')
                """, owner, clientNo, runId, dispatchDevice);
    }

    @Test @Transactional void readsPhysicalRobotAndSharedGatewayWithIndependentFreshness() {
        long agv = app("DISPLAY-TEST-AGV", "agv", "robot_manager");
        long sensor = app("DISPLAY-TEST-SENSOR", "sensor_gateway", "dr164_sensor");
        jdbc.update("""
                insert into wcs_sensor_gateway(agv_app_id,application_id,endpoint_ref,enabled,infrared_offset,
                  infrared_min,infrared_max,config_version,tenant_id,creator) values(?,?,'display-test',true,1,-20,100,1,1,'test')
                """, agv, sensor);
        long gateway = jdbc.queryForObject("select id from wcs_sensor_gateway where application_id=?", Long.class, sensor);
        var connections = mock(ConnectionManager.class);
        var polling = mock(SensorPollingService.class);
        var service = new DisplayStatusServiceImpl(namedJdbc, connections, polling);
        long now = System.currentTimeMillis();
        when(connections.cachedSnapshot(agv)).thenReturn(new ConnectionSnapshot(agv, "", "", "agv", "tcp",
                "RUNNING", now, 0, Map.of("loc_current_station", "A-01")));
        when(connections.matchesConfiguration(any())).thenReturn(true);
        when(connections.cachedDeviceConnection(agv)).thenReturn(Map.of("state", "DISCONNECTED", "observedAt", now));
        when(polling.staleAfterMs(gateway)).thenReturn(6000L);
        when(polling.live(gateway)).thenReturn(Map.of("connectionState", "ONLINE", "configVersion", 1L, "finishedAt", now));
        var first = service.devices(1L, Set.of(agv));
        assertThat(first).extracting(DisplayStatusService.Device::state).containsExactly("offline", "online");
        assertThat(first.getLast().scopeAppId()).isEqualTo(agv);
        assertThat(first.getLast().appId()).isEqualTo(sensor);
        when(connections.cachedDeviceConnection(agv)).thenReturn(Map.of("state", "CONNECTED", "observedAt", now));
        assertThat(service.devices(1L, Set.of(agv)).getFirst().detail()).contains("A-01");
        long stacker = app("DISPLAY-TEST-ST", "stacker", "standard");
        when(connections.cachedSnapshot(stacker)).thenReturn(new ConnectionSnapshot(stacker, "", "", "stacker", "opcua",
                "RUNNING", now, 0, Map.of("status_CurrentColumnNum", 2, "status_CurrentFloorNum", 3)));
        assertThat(service.devices(1L, Set.of(stacker)).getFirst().detail()).contains("2 列", "3 层");
        when(polling.live(gateway)).thenReturn(Map.of("connectionState", "ONLINE", "configVersion", 1L, "finishedAt", now - 12000));
        assertThat(service.devices(1L, Set.of(sensor))).extracting(DisplayStatusService.Device::state).containsExactly("stale");
        assertThat(service.devices(2L, Set.of(agv))).isEmpty();
        assertThat(service.devices(1L, Set.of())).isEmpty();
    }

    @Test @Transactional void warningIsDistinctFromFaultAndClearsWithFreshFeedback() {
        long agv = app("DISPLAY-TEST-SEER", "agv", "seer_agv");
        var connections = mock(ConnectionManager.class);
        var service = new DisplayStatusServiceImpl(namedJdbc, connections, mock(SensorPollingService.class));
        when(connections.matchesConfiguration(any())).thenReturn(true);
        long now = System.currentTimeMillis();
        var warning = new FaultFeedback.Signal(54030, "warn");
        var error = new FaultFeedback.Signal(52200, "error");
        var fatal = new FaultFeedback.Signal(50000, "fatal");
        var info = new FaultFeedback.Signal(57005, "info");
        var reports = List.of(List.of(warning), List.of(warning, error), List.of(warning, fatal),
                List.of(info), List.<FaultFeedback.Signal>of());
        var expectedStates = List.of("warning", "fault", "fault", "online", "online");
        var expectedDetails = List.of("设备警告码 54030", "设备故障码 52200", "设备故障码 50000", "当前站点 AP0", "当前站点 AP0");
        for (int i = 0; i < reports.size(); i++) {
            when(connections.cachedSnapshot(agv)).thenReturn(new ConnectionSnapshot(agv, "", "", "agv", "tcp",
                    "RUNNING", now, 0, Map.of("loc_current_station", "AP0", "nav_task_status", 4),
                    FaultFeedback.good(reports.get(i), "1050")));
            var device = service.devices(1, Set.of(agv)).getFirst();
            assertThat(device.state()).isEqualTo(expectedStates.get(i));
            assertThat(device.detail()).isEqualTo(expectedDetails.get(i));
        }
    }

    private long app(String code, String type, String adapter) {
        jdbc.update("""
                insert into wcs_application(app_code,app_name,app_key,app_secret,tenant_id,creator,device_type,
                  direction,adapter_type,enabled,desired_state,configuration_state)
                values(?,?,?,?,1,'display-test',?,'downstream',?,true,'open','active')
                """, code, code, code, "test", type, adapter);
        return jdbc.queryForObject("select id from wcs_application where app_code=?", Long.class, code);
    }
}
