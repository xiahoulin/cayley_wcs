package com.cayleywcs.openapi;

import com.cayleywcs.connection.DeviceStateService;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DisplayPointProjectionTest {
    @Test void displayGrantIsBoundToTenantCallerAndDevice() {
        var grants = new DisplayOnlyGrants("1:4:23");
        assertThat(grants.allows(1L, 4L, 23L)).isTrue();
        assertThat(grants.allows(2L, 4L, 23L)).isFalse();
        assertThat(grants.allows(1L, 5L, 23L)).isFalse();
        assertThat(grants.allows(1L, 4L, 42L)).isFalse();
    }

    @Test void selectedReadingsOnlyAndStaleValuesAreSuppressed() {
        var jdbc = mock(JdbcTemplate.class);
        var states = mock(DeviceStateService.class);
        var points = new DisplayPointProjection(jdbc, states, "1:1");
        when(jdbc.queryForList(contains("wcs_dashboard_point_selection"), eq(String.class), eq(1L), eq(1L), eq(23L)))
                .thenReturn(List.of("[\"point:1\",\"point:3\"]"));
        long now = System.currentTimeMillis();
        when(states.state(23L)).thenReturn(Map.of("deviceType","agv","points",List.of(
                sample("point:1", "当前站点", "A1", now),
                sample("point:2", "额外采集点", "excluded", now),
                sample("point:3", "过期反馈", "stale", now-20_000))));
        var device = new DisplayStatusService.Device(23, 23, "AGV", "agv", "online", now, "");
        assertThat(points.attach(1L, device).points()).containsExactly(
                new DisplayStatusService.Metric("point:1","当前站点","A1","","GOOD"),
                new DisplayStatusService.Metric("point:3","过期反馈",null,"","STALE"));
    }

    private static Map<String,Object> sample(String key, String label, String value, long time) {
        return Map.of("key",key,"collected",true,"readable",true,"label",label,"value",value,
                "receivedAt",time,"quality","GOOD","staleAfterMs",6000);
    }
}
