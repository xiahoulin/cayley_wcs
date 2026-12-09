package com.cayleywcs.agv;

import static org.assertj.core.api.Assertions.assertThat;

import com.cayleywcs.auth.JwtService;
import com.cayleywcs.auth.JwtUser;
import com.cayleywcs.telemetry.SharedGatewayProvisioner;
import com.cayleywcs.telemetry.polling.SensorPollingService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.SQLException;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test-flyway")
class GatewayApplicationEndpointTest {
    private static final ReadOnlyProtocolSimulator LEGACY = new ReadOnlyProtocolSimulator();
    private static final ObjectMapper JSON = new ObjectMapper();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("cayleywcs.endpoints.gateway-editor.host", () -> "localhost");
        registry.add("cayleywcs.endpoints.gateway-editor.port", () -> LEGACY.modbus.getLocalPort());
        String dbUrl = System.getenv("WCS_TEST_DB_URL");
        if (dbUrl == null) {
            registry.add("spring.datasource.url",
                    () -> "jdbc:h2:mem:wcs_gateway_editor;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE");
        } else {
            registry.add("spring.datasource.url", () -> dbUrl);
            registry.add("spring.datasource.username", () -> System.getenv("WCS_TEST_DB_USER"));
            registry.add("spring.datasource.password", () -> System.getenv("WCS_TEST_DB_PASSWORD"));
            registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
            registry.add("spring.flyway.locations", () -> "classpath:db/migration");
            registry.add("spring.data.redis.port", () -> System.getenv("WCS_TEST_REDIS_PORT"));
        }
    }

    @LocalServerPort int port;
    @Autowired JwtService jwt;
    @Autowired JdbcTemplate jdbc;
    @Autowired SensorPollingService polling;

    @AfterAll static void closeSimulator() {
        LEGACY.close();
    }

    @Test void editsExistingAppAndSwitchesTheRunningBusToTheSavedEndpoint() throws Exception {
        jdbc.update("""
                insert into wcs_application(app_code,app_name,app_key,app_secret,tenant_id,creator,
                    device_type,direction,adapter_type,enabled,desired_state,configuration_state)
                values('GATEWAY_EDITOR_AGV','Gateway test','ak_gateway_editor','test-only',1,'test',
                    'agv','downstream','seer_agv',true,'closed','active')
                """);
        long agvId = jdbc.queryForObject("select id from wcs_application where app_code='GATEWAY_EDITOR_AGV'", Long.class);
        jdbc.update("""
                insert into wcs_sensor_gateway(agv_app_id,endpoint_ref,enabled,infrared_offset,
                    infrared_min,infrared_max,power_on_at,power_evidence,config_version,tenant_id,creator)
                values(?,'gateway-editor',true,1,-20,100,1,'test-power',1,1,'test')
                """, agvId);
        long gatewayId = jdbc.queryForObject("select id from wcs_sensor_gateway where agv_app_id=?", Long.class, agvId);
        long appId = jdbc.execute((ConnectionCallback<Long>) db -> {
            try { return SharedGatewayProvisioner.provision(db, gatewayId, 1L); }
            catch (Exception ex) { throw new SQLException(ex); }
        });
        jdbc.update("update wcs_protocol set timeout_ms=1000 where app_id=?", appId);

        var detail = Map.of("id", appId);
        var app = (ObjectNode) ok(1L, "/application/detail", detail);
        assertThat(app.at("/gateway_endpoint/host").asText()).isEqualTo("localhost");
        assertThat(app.at("/gateway_endpoint/port").asInt()).isEqualTo(LEGACY.modbus.getLocalPort());
        assertThat(call(2L, "/application/detail", detail).path("code").asInt()).isEqualTo(404);
        assertThat(polling.collectShared(gatewayId)).containsEntry("connectionState", "ONLINE");
        int legacyReads = LEGACY.reads.size();
        assertThat(legacyReads).isPositive();

        try (var replacement = new ReadOnlyProtocolSimulator()) {
            var endpoint = (ObjectNode) app.path("gateway_endpoint");
            endpoint.put("host", "127.0.0.1").put("port", replacement.modbus.getLocalPort()).put("version", 0);
            assertThat(call(1L, "/application/update", app).path("code").asInt()).isEqualTo(409);
            endpoint.put("version", 1).put("port", 65536);
            assertThat(call(1L, "/application/update", app).path("isSuccess").asBoolean()).isFalse();
            endpoint.put("port", replacement.modbus.getLocalPort());
            ok(1L, "/application/update", app);

            var saved = ok(1L, "/application/detail", detail);
            assertThat(saved.at("/gateway_endpoint/host").asText()).isEqualTo("127.0.0.1");
            assertThat(saved.at("/gateway_endpoint/port").asInt()).isEqualTo(replacement.modbus.getLocalPort());
            assertThat(saved.at("/gateway_endpoint/version").asLong()).isEqualTo(2L);
            assertThat(saved.path("protocol_id")).isEqualTo(app.path("protocol_id"));
            assertThat(saved.path("conn_params")).isEqualTo(app.path("conn_params"));
            assertThat(saved.path("desired_state").asText()).isEqualTo("open");
            assertThat(jdbc.queryForObject("select endpoint_ref from wcs_sensor_gateway where id=?", String.class,
                    gatewayId)).isEqualTo("gateway-editor");
            assertThat(jdbc.queryForObject("select power_on_at from wcs_sensor_gateway where id=?", Long.class,
                    gatewayId)).isNull();
            ok(1L, "/application/update", saved);
            assertThat(ok(1L, "/application/detail", detail).at("/gateway_endpoint/version").asLong()).isEqualTo(2L);

            assertThat(polling.collectShared(gatewayId)).containsEntry("connectionState", "ONLINE");
            assertThat(replacement.reads).isNotEmpty();
            assertThat(LEGACY.reads).hasSize(legacyReads);

            long endpointId = jdbc.queryForObject("select id from wcs_device_endpoint where ref='gateway-editor'", Long.class);
            ((ObjectNode) saved.path("gateway_endpoint")).put("host", "localhost").put("port", LEGACY.modbus.getLocalPort());
            ok(1L, "/application/update", saved);
            assertThat(jdbc.queryForObject("select id from wcs_device_endpoint where ref='gateway-editor'", Long.class))
                    .isEqualTo(endpointId);
            assertThat(polling.collectShared(gatewayId)).containsEntry("connectionState", "ONLINE");
            assertThat(LEGACY.reads.size()).isGreaterThan(legacyReads);
            assertThat(ok(1L,"/fault-code/application/list",detail)).hasSize(13);
            var resolved=ok(1L,"/fault-code/resolve",Map.of("appId",appId,"code",11));
            assertThat(resolved.path("known").asBoolean()).isTrue();
            assertThat(resolved.path("name").asText()).contains("目标无应答");
            LEGACY.exceptionUnit.set(2);
            ok(1L,"/connection/open",detail);
            try {
                waitForGatewayAlarm(appId,true);
                var current=ok(1L,"/connection/state",detail);
                assertThat(current.path("state").asText()).isEqualTo("ONLINE");
                assertThat(current.at("/faults/active/0/code").asInt()).isEqualTo(2);
                LEGACY.exceptionUnit.set(0);
                waitForGatewayAlarm(appId,false);
                assertThat(ok(1L,"/connection/state",detail).at("/faults/active")).isEmpty();
            } finally {
                LEGACY.exceptionUnit.set(0);
                ok(1L,"/connection/close",detail);
            }
        } finally {
            polling.stop(gatewayId);
        }
    }

    private void waitForGatewayAlarm(long app,boolean expected) throws Exception {
        long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(20);
        do {
            var active=ok(1L,"/alarm/active",Map.of("appId",app));
            boolean present=active.findValues("fault_code").stream().anyMatch(code->code.asInt()==2);
            if(present==expected)return;
            Thread.sleep(150);
        } while(System.nanoTime()<deadline);
        throw new AssertionError("Expected gateway alarm 2 active = "+expected);
    }
    private JsonNode ok(Long tenant, String path, Object body) throws Exception {
        var response = call(tenant, path, body);
        assertThat(response.path("isSuccess").asBoolean()).as(response.toString()).isTrue();
        return response.path("data");
    }

    private JsonNode call(Long tenant, String path, Object body) throws Exception {
        String token = jwt.generateToken(new JwtUser(1L, "tester", "tester", "admin", tenant, 1L), 5);
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json").header("Authorization", "Bearer " + token)
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body))).build();
        return JSON.readTree(HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString()).body());
    }
}
