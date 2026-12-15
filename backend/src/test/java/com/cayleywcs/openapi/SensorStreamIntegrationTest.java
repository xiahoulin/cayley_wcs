package com.cayleywcs.openapi;

import static org.assertj.core.api.Assertions.assertThat;
import com.cayleywcs.application.ApplicationService;
import com.cayleywcs.application.entity.ApplicationEntity;
import com.cayleywcs.common.support.CryptoSupport;
import com.cayleywcs.telemetry.stream.SensorStreamBroadcaster;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/** SSE 通道：令牌校验、可见网关收敛、每轮一帧、越权应用收不到数据。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test-flyway")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SensorStreamIntegrationTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final HttpClient HTTP = HttpClient.newHttpClient();
    final ExecutorService reader = Executors.newVirtualThreadPerTaskExecutor();

    @LocalServerPort int port;
    @Autowired ApplicationService apps;
    @Autowired JdbcTemplate jdbc;
    @Autowired SensorStreamBroadcaster broadcaster;
    long sharedApp, agvApp, gatewayId;

    @BeforeAll
    void fixture() {
        sharedApp = application("STREAM_TEST_GW", "sensor_gateway");
        agvApp = application("STREAM_TEST_AGV", "agv");
        jdbc.update("delete from wcs_sensor_gateway where endpoint_ref=?", "stream-test");
        jdbc.update("insert into wcs_sensor_gateway(agv_app_id,application_id,endpoint_ref,enabled,infrared_offset,"
                + "infrared_min,infrared_max,config_version,tenant_id,creator)"
                + " values(?,?,?,false,1,-20,100,1,1,'stream-test')", agvApp, sharedApp, "stream-test");
        gatewayId = jdbc.queryForObject("select id from wcs_sensor_gateway where endpoint_ref=?", Long.class, "stream-test");
        jdbc.update("delete from wcs_app_binding where upstream_app_id=? and downstream_app_id=? and tenant_id=1",
                wms().getId(), sharedApp);
        jdbc.update("insert into wcs_app_binding(upstream_app_id,downstream_app_id,scope,enabled,tenant_id,creator)"
                + " values(?,?,'read',true,1,'stream-test')", wms().getId(), sharedApp);
    }

    @AfterAll
    void cleanup() {
        broadcaster.close();
        jdbc.update("delete from wcs_app_binding where upstream_app_id=? and downstream_app_id=?", wms().getId(), sharedApp);
        jdbc.update("delete from wcs_sensor_gateway where id=?", gatewayId);
        jdbc.update("delete from wcs_application where id in (?,?)", sharedApp, agvApp);
        reader.shutdownNow();
    }

    @Test
    void idleStreamExpiresAtTheOriginalDeadlineEvenWithAnotherValidToken() throws Exception {
        var app = wms();
        String first = token(app);
        String second = token(app);
        // Shorten just this fixture before the handshake. Never alter the row on the open stream.
        long end = Instant.now().getEpochSecond() + 3;
        assertThat(jdbc.update("update wcs_open_token set expires_at=? where token_hash=?",
                end, CryptoSupport.sha256Hex(first))).isOne();
        try (var in = ready(app, first)) {
            expectClosed(in);
            assertThat(System.currentTimeMillis()).isBetween(end * 1000, end * 1000 + 3000);
        }
        try (var other = ready(app, second)) {
            broadcaster.publish(gatewayId, cycle());
            assertThat(next(other)).contains("cycle");
        }
    }

    @Test
    void deletingOneTokenOnlyClosesItsOwnIdleSubscription() throws Exception {
        var app = wms();
        String first = token(app);
        try (var in = ready(app, first); var other = ready(app, token(app))) {
            assertThat(jdbc.update("delete from wcs_open_token where token_hash=?", CryptoSupport.sha256Hex(first))).isOne();
            expectClosed(in);
            broadcaster.publish(gatewayId, cycle());
            assertThat(next(other)).contains("cycle");
        }
    }

    @Test
    void disabledApplicationAndRotatedCredentialsCloseWithoutPublishing() throws Exception {
        var app = wms();
        for (String change : List.of("enabled=false", "app_key='stream-rotated-key'", "app_secret='stream-rotated-secret'")) {
            try (var in = ready(app, token(app))) {
                jdbc.update("update wcs_application set " + change + " where id=?", app.getId());
                expectClosed(in);
            } finally {
                jdbc.update("update wcs_application set enabled=true,app_key=?,app_secret=? where id=?",
                        app.getApp_key(), app.getApp_secret(), app.getId());
            }
        }
    }

    @Test
    void lostReadPermissionClosesBeforeAnotherCycleCanLeave() throws Exception {
        var app = wms();
        String binding = "update wcs_app_binding set enabled=? where upstream_app_id=? and downstream_app_id=? and tenant_id=1";
        try (var in = ready(app, token(app))) {
            assertThat(jdbc.update(binding, false, app.getId(), sharedApp)).isOne();
            broadcaster.publish(gatewayId, cycle());
            expectClosed(in);
        } finally {
            jdbc.update(binding, true, app.getId(), sharedApp);
        }
    }

    private BufferedReader ready(ApplicationEntity app, String token) throws Exception {
        var in = open(app, token);
        assertThat(next(in)).contains("ready");
        String data = next(in);
        assertThat(JSON.readTree(data.substring(5)).path("gateways").findValuesAsText("gatewayId"))
                .contains(Long.toString(gatewayId));
        assertThat(next(in)).isEmpty();
        return in;
    }

    private String next(BufferedReader in) throws Exception {
        return reader.submit(() -> in.readLine()).get(6, TimeUnit.SECONDS);
    }

    private void expectClosed(BufferedReader in) throws Exception {
        assertThat(next(in)).as("closed without sending cycle, heartbeat or credentials").isNull();
    }

    @Test
    void streamDeliversOneCycleFramePerPollAndRejectsUnrelatedApplications() throws Exception {
        ApplicationEntity wms = wms();
        String token = token(wms);
        var lines = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var failure = new AtomicReference<Exception>();
        reader.execute(() -> {
            try (var in = open(wms, token)) {
                String line;
                while ((line = in.readLine()) != null) {
                    lines.add(line);
                    if (lines.stream().anyMatch(text -> text.startsWith("data:") && text.contains("\"noise\""))) return;
                }
            } catch (Exception ex) {
                failure.set(ex);
            }
        });
        await(() -> lines.stream().anyMatch(text -> text.contains("event:ready") || text.startsWith("event: ready")));
        broadcaster.publish(gatewayId, cycle());
        await(() -> lines.stream().anyMatch(text -> text.startsWith("data:") && text.contains("\"noise\"")));
        assertThat(failure.get()).isNull();
        String frame = lines.stream().filter(text -> text.startsWith("data:") && text.contains("\"noise\""))
                .findFirst().orElseThrow();
        JsonNode payload = JSON.readTree(frame.substring(5).trim());
        assertThat(payload.path("gatewayId").asLong()).isEqualTo(gatewayId);
        assertThat(payload.path("quality").asText()).isEqualTo("GOOD");
        assertThat(payload.path("acquisitionState").asText()).isEqualTo("COMPLETE");
        assertThat(payload.at("/measurements/noise/value").asDouble()).isEqualTo(71.3);

        ApplicationEntity stacker = apps.listAll().stream()
                .filter(app -> "STACKER01".equals(app.getApp_code())).findFirst().orElseThrow();
        BufferedReader unrelated = open(stacker, token(stacker));
        assertThat(unrelated.readLine()).contains("ready");
        String readyData = unrelated.readLine();
        assertThat(readyData).as("无授权应用只收到空的 ready，不含任何网关").doesNotContain("noise").contains("gateways");
        broadcaster.publish(gatewayId, cycle());
        assertThat(readyData).doesNotContain("\"gatewayId\": " + gatewayId);
        unrelated.close();
    }

    private Map<String,Object> cycle() {
        Map<String,Object> sample = new LinkedHashMap<>();
        sample.put("value", 71.3);
        sample.put("unit", "dB");
        sample.put("quality", "GOOD");
        sample.put("raw", 713);
        sample.put("receivedAt", System.currentTimeMillis());
        Map<String,Object> view = new LinkedHashMap<>();
        view.put("cycleId", "stream-cycle");
        view.put("startedAt", 1L);
        view.put("finishedAt", 2L);
        view.put("connectionState", "ONLINE");
        view.put("measurements", Map.of("noise", sample));
        view.put("diagnostics", Map.of("infrared_ambient", 13.8, "acquisitionState", "COMPLETE"));
        return view;
    }

    private BufferedReader open(ApplicationEntity app, String token) throws Exception {
        String body = JSON.writeValueAsString(Map.of("app_id", app.getId().toString(), "app_key", app.getApp_key(),
                "access_token", token, "request_id", "stream-test", "data", Map.of()));
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/open/sensor/stream"))
                .header("Content-Type", "application/json").header("Accept", "text/event-stream")
                .timeout(Duration.ofSeconds(20))
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        HttpResponse<java.io.InputStream> response = HTTP.send(request, HttpResponse.BodyHandlers.ofInputStream());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("X-Accel-Buffering")).contains("no");
        return new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8));
    }

    private void await(java.util.function.BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + 10_000_000_000L;
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(50);
        assertThat(condition.getAsBoolean()).isTrue();
    }

    private long application(String code, String deviceType) {
        jdbc.update("delete from wcs_application where app_code=?", code);
        jdbc.update("insert into wcs_application(app_code,app_name,app_key,app_secret,tenant_id,creator,"
                        + "device_type,direction,adapter_type,enabled,desired_state,configuration_state)"
                        + " values(?,?,?,?,1,'stream-test',?,'downstream','standard',true,'open','active')",
                code, code, "ak_" + code.toLowerCase(), "secret-" + code.toLowerCase(), deviceType);
        return jdbc.queryForObject("select id from wcs_application where app_code=?", Long.class, code);
    }

    private ApplicationEntity wms() {
        return apps.listAll().stream().filter(app -> "WMS-MAIN".equals(app.getApp_code())).findFirst().orElseThrow();
    }

    private String token(ApplicationEntity app) throws Exception {
        String body = JSON.writeValueAsString(Map.of("app_id", app.getId().toString(), "app_key", app.getApp_key(),
                "app_secret", app.getApp_secret(), "grant_type", "client_credentials"));
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/system/token"))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build();
        JsonNode issued = JSON.readTree(HTTP.send(request, HttpResponse.BodyHandlers.ofString()).body());
        assertThat(issued.path("errcode").asInt()).as(issued.toPrettyString()).isZero();
        return issued.path("data").path("access_token").asText();
    }
}
