package com.cayleywcs.agv;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import com.cayleywcs.telemetry.polling.SensorPollingService;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Real TCP to a Modbus simulator using the site wiring sheet: three blocks on Unit 1/2/3.
 * Also locks the fault-tolerance change: one silent slave must not starve the other two.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "cayleywcs.telemetry.reconcile-ms=3600000", "cayleywcs.telemetry.tick-ms=3600000",
        "cayleywcs.telemetry.storage-tick-ms=3600000"})
@ActiveProfiles("test-flyway")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SensorBusIntegrationTest {
    static final ReadOnlyProtocolSimulator SIM = new ReadOnlyProtocolSimulator();

    @DynamicPropertySource
    static void endpoints(DynamicPropertyRegistry registry) {
        registry.add("cayleywcs.endpoints.sensor-bus.host", () -> "127.0.0.1");
        registry.add("cayleywcs.endpoints.sensor-bus.port", () -> SIM.modbus.getLocalPort());
        // A legacy deployment timeout is deliberately different and must have no effect.
        registry.add("cayleywcs.endpoints.sensor-bus.timeout-ms", () -> 9000);
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired SensorPollingService polling;
    long appId, gatewayId, sharedId;

    @BeforeAll
    void fixture() {
        jdbc.update("delete from wcs_sensor_gateway where endpoint_ref=?", "sensor-bus");
        jdbc.update("delete from wcs_application where app_code=?", "SENSOR_BUS_AGV");
        jdbc.update("insert into wcs_application(app_code,app_name,app_key,app_secret,tenant_id,creator,"
                        + "device_type,direction,adapter_type,enabled,desired_state,configuration_state)"
                        + " values(?,?,?,?,1,'sensor-bus-test','agv','downstream','seer_agv',true,'open','active')",
                "SENSOR_BUS_AGV", "传感器总线测试车", "ak_sensor_bus_agv", "secret-sensor-bus-agv");
        appId = jdbc.queryForObject("select id from wcs_application where app_code=?", Long.class, "SENSOR_BUS_AGV");
        jdbc.update("insert into wcs_sensor_gateway(agv_app_id,endpoint_ref,enabled,infrared_offset,"
                        + "infrared_min,infrared_max,config_version,tenant_id,creator) values(?,?,true,1,-20,100,1,1,'sensor-bus-test')",
                appId, "sensor-bus");
        gatewayId = jdbc.queryForObject("select id from wcs_sensor_gateway where endpoint_ref=?", Long.class, "sensor-bus");
        sharedId=jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<Long>)db->{
            try{return com.cayleywcs.telemetry.SharedGatewayProvisioner.provision(db,gatewayId,1);}
            catch(Exception ex){throw new java.sql.SQLException(ex);}
        });
        jdbc.update("update wcs_protocol set timeout_ms=450 where app_id=?",sharedId);
    }

    @AfterAll
    void cleanup() {
        SIM.silentUnit.set(0);
        SIM.noFullVibration.set(false);
        SIM.silence.set(false);
        polling.stop(gatewayId);
        jdbc.update("delete from wcs_sensor_application where gateway_id=?",gatewayId);
        jdbc.update("delete from wcs_sensor_gateway where id=?", gatewayId);
        jdbc.update("delete from wcs_application where id=?", appId);
        SIM.close();
    }

    @Test
    void isolatesMissingBlocksNativeExceptionsSilentBusAndTcpLoss() throws Exception {
        SIM.noFullVibration.set(true);
        polling.reconcile();
        Map<String, Object> view = polling.collectShared(gatewayId);
        assertThat(view.get("connectionState")).as(String.valueOf(view)).isEqualTo("ONLINE");
        assertThat(polling.staleAfterMs(gatewayId)).isEqualTo(8100);
        Map<?, ?> measurements = (Map<?, ?>) view.get("measurements");
        assertThat(measurements).hasSize(12);
        assertThat(value(measurements, "vibration_speed_x")).isEqualTo(600.0);
        assertThat(value(measurements, "vibration_chip_temperature")).isEqualTo(25.0);
        assertThat(value(measurements, "vibration_frequency_z")).isEqualTo(70.0);
        assertThat(value(measurements, "noise")).isEqualTo(71.3);
        assertThat(value(measurements, "infrared_temperature")).isEqualTo(20.0);
        assertThat(((Map<?, ?>) measurements.get("infrared_temperature")).get("quality")).isEqualTo("WARMUP_UNKNOWN");
        assertThat(view.get("diagnostics")).asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.MAP)
                .containsEntry("infrared_ambient", 20.0);
        List<ReadOnlyProtocolSimulator.Request> reads = SIM.reads;
        assertThat(reads).extracting(ReadOnlyProtocolSimulator.Request::unit, ReadOnlyProtocolSimulator.Request::offset,
                        ReadOnlyProtocolSimulator.Request::count)
                .containsExactly(tuple(2, 0x0000, 1), tuple(2, 0x0000, 1), tuple(2, 0x0000, 1),
                        tuple(3, 0x0000, 2), tuple(1, 0x003A, 3), tuple(1, 0x0040, 1),
                        tuple(1, 0x0041, 3), tuple(1, 0x0044, 3));
        for(int i=1;i<reads.size();i++)assertThat(reads.get(i).time()-reads.get(i-1).time()).isGreaterThanOrEqualTo(245_000_000L);
        assertThat(reads.stream().filter(read -> read.unit() == 2).count()).as("噪声连读 3 次取中位数").isEqualTo(3);

        // The two healthy channels become visible while the vibration retry is still in flight.
        SIM.silentVibrationOffset.set(0x3A);
        waitForNextPoll(view);
        int framesBefore=reads.size();
        var poll=CompletableFuture.supplyAsync(()->polling.collectShared(gatewayId));
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(4);
        while (reads.size()<framesBefore+5 && System.nanoTime()<deadline)Thread.sleep(10);
        assertThat(reads.size()).isGreaterThanOrEqualTo(framesBefore+5);
        assertThat(poll.isDone()).isFalse();
        assertThat(polling.live(gatewayId).get("cycleId")).isEqualTo(view.get("cycleId"));
        assertThat(receivedAt(polling.observations(gatewayId).samples(),"infrared_temperature"))
                .isGreaterThan(receivedAt(measurements,"infrared_temperature"));
        Map<?, ?> result=poll.get(11,TimeUnit.SECONDS);
        Map<?, ?> degraded = (Map<?, ?>) result.get("measurements");
        assertThat(((Map<?, ?>) degraded.get("vibration_speed_x")).get("quality")).isEqualTo("TIMEOUT");
        assertThat(value(degraded,"vibration_speed_x")).isNull();
        assertThat(((Map<?, ?>) degraded.get("noise")).get("quality")).isEqualTo("GOOD");
        assertThat(((Map<?, ?>) degraded.get("infrared_temperature")).get("quality")).isEqualTo("WARMUP_UNKNOWN");
        assertThat(result.get("connectionState")).isEqualTo("ONLINE");
        assertThat(diagnostics(result).get("acquisitionState")).isEqualTo("PARTIAL");
        assertThat(diagnostics(result).get("faultCodes")).isEqualTo(List.of());
        assertThat(value(degraded,"vibration_frequency_z")).isEqualTo(70.0);
        assertThat(reads.subList(framesBefore,reads.size()).stream().filter(r->r.unit()==1 && r.offset()==0x3a)).hasSize(3);
        result=nextCycle(nextCycle(result));
        assertThat(diagnostics(result).get("faultCodes")).isEqualTo(List.of(16411));

        SIM.silentVibrationOffset.set(-1);
        waitForNextPoll(result);
        Map<?, ?> recovered = (Map<?, ?>) polling.collectShared(gatewayId).get("measurements");
        assertThat(((Map<?, ?>) recovered.get("vibration_speed_x")).get("quality")).isEqualTo("GOOD");
        assertThat(reads).extracting(ReadOnlyProtocolSimulator.Request::connection).containsOnly(1);
        assertThat(reads).extracting(ReadOnlyProtocolSimulator.Request::unit, ReadOnlyProtocolSimulator.Request::offset,
                        ReadOnlyProtocolSimulator.Request::count)
                .contains(tuple(1, 0x003A, 3), tuple(1, 0x0040, 1), tuple(1, 0x0041, 3), tuple(1, 0x0044, 3));
        assertThat(polling.live(gatewayId).get("connectionState")).isEqualTo("ONLINE");
        assertThat(diagnostics(polling.live(gatewayId)).get("faultCodes")).isEqualTo(List.of());

        // All three slaves return a valid exception: the gateway is demonstrably online with no readings.
        SIM.exceptionUnit.set(-1);
        var exception=nextCycle(polling.live(gatewayId));
        assertThat(exception.get("connectionState")).isEqualTo("ONLINE");
        assertThat(diagnostics(exception).get("faultCodes")).isEqualTo(List.of(2));
        assertThat(diagnostics(exception).get("acquisitionState")).isEqualTo("NO_DATA");
        assertThat(diagnostics(exception).get("generation")).isEqualTo(1L);
        assertThat(((Map<?,?>)((Map<?,?>)diagnostics(exception).get("failedBlocks")).get("noise")).get("modbusException")).isEqualTo(2);
        SIM.exceptionUnit.set(0);
        assertThat(diagnostics(nextCycle(exception)).get("faultCodes")).isEqualTo(List.of());

        SIM.silence.set(true);
        Map<?,?> cycle=polling.live(gatewayId);
        for(int failedRound=1;failedRound<=3;failedRound++) {
            waitForNextPoll(cycle);
            cycle=polling.collectShared(gatewayId);
            assertThat(cycle.get("connectionState")).isEqualTo(failedRound==3?"NO_RESPONSE":"AWAITING_REPLY");
            assertThat(diagnostics(cycle).get("faultCodes")).isEqualTo(failedRound==3?List.of(16402):List.of());
            assertThat(((Map<?,?>)cycle.get("diagnostics")).get("consecutiveFailures")).isEqualTo(failedRound);
            var missing=(Map<?,?>)cycle.get("measurements");
            for (String metric:List.of("noise","infrared_temperature","vibration_speed_x")) {
                assertThat(value(missing,metric)).isNull();
                assertThat(((Map<?,?>)missing.get(metric)).get("quality")).isIn("TIMEOUT","NOT_POLLED");
            }
        }
        SIM.silence.set(false);
        cycle=nextCycle(cycle);
        assertThat(cycle.get("connectionState")).isEqualTo("ONLINE");
        assertThat(diagnostics(cycle).get("generation")).isEqualTo(2L);
        SIM.dropNextRequest.set(true);
        cycle=nextCycle(cycle);
        assertThat(cycle.get("connectionState")).isEqualTo("OFFLINE");
        assertThat(diagnostics(cycle).get("faultCodes")).isEqualTo(List.of(16401));
        cycle=nextCycle(cycle);
        assertThat(diagnostics(cycle).get("faultCodes")).isEqualTo(List.of());
        SIM.badTid.set(true);
        cycle=nextCycle(cycle);
        assertThat(cycle.get("connectionState")).isEqualTo("PROTOCOL_ERROR");
        assertThat(diagnostics(cycle).get("faultCodes")).isEqualTo(List.of(16403));
    }

    private Map<String,Object> nextCycle(Map<?,?> last) throws InterruptedException {
        waitForNextPoll(last);
        return polling.collectShared(gatewayId);
    }
    private static Map<?,?> diagnostics(Map<?,?> cycle) { return (Map<?,?>)cycle.get("diagnostics"); }

    private static void waitForNextPoll(Map<?, ?> view) throws InterruptedException {
        long next=((Number)((Map<?, ?>)view.get("diagnostics")).get("nextPollAt")).longValue();
        Thread.sleep(Math.max(0,next-System.currentTimeMillis()+20));
    }

    private static long receivedAt(Map<?, ?> measurements, String metric) {
        return ((Number)((Map<?, ?>) measurements.get(metric)).get("receivedAt")).longValue();
    }

    private static Object value(Map<?, ?> measurements, String metric) {
        return ((Map<?, ?>) measurements.get(metric)).get("value");
    }
}
