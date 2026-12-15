package com.cayleywcs.monitor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.cayleywcs.alarm.AlarmService;
import com.cayleywcs.auth.AuthService;
import com.cayleywcs.application.entity.ApplicationEntity;
import com.cayleywcs.application.mapper.ApplicationMapper;
import com.cayleywcs.connection.ConnectionManager;
import com.cayleywcs.connection.ConnectionSnapshot;
import org.springframework.context.annotation.Import;
import com.cayleywcs.alarm.entity.AlarmEntity;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:monitor_push;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH",
        "cayleywcs.monitor.push-interval-ms=3600000"
})
@ActiveProfiles("test-flyway")
@Import(MonitorSecurityFixture.class)
class MonitorPusherTest {
    @Autowired private com.cayleywcs.protocol.ProtocolService fixtureProtocols;
    @Autowired private com.cayleywcs.application.mapper.ApplicationMapper fixtureApps;
    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired private AuthService auth;
    @Autowired private MonitorPusher pusher;
    @Autowired private MonitorWebSocketHandler handler;
    @Autowired private AlarmService alarms;

    @Test
    void websocketSessionReceivesAlarmLifecycleWithTimeFields() throws Exception {
        List<String> frames = new CopyOnWriteArrayList<>();
        WebSocketSession session = mock(WebSocketSession.class);
        when(session.isOpen()).thenReturn(true);
        var login = auth.login(MonitorSecurityFixture.LOGIN).orElseThrow();
        when(session.getAttributes()).thenReturn(Map.of(MonitorWsHandshakeInterceptor.GRANT,
                auth.grant(login.accessToken()).orElseThrow()));
        doAnswer(invocation -> {
            frames.add(((TextMessage) invocation.getArgument(0)).getPayload());
            return null;
        }).when(session).sendMessage(any(TextMessage.class));
        handler.afterConnectionEstablished(session);
        try {
            pusher.push();
            assertThat(latest(frames).get("alarms").isArray()).isTrue();

            com.cayleywcs.support.PublishedDeviceFixtures.ensure(fixtureProtocols,fixtureApps,99997L,"stacker");
            AlarmEntity alarm = alarms.raise(99997L, 99997L, "error", "probe", "");
            pusher.push();
            JsonNode raised = alarmNode(latest(frames), alarm.getId());
            assertThat(raised.get("status").asText()).isEqualTo("raised");
            assertThat(raised.get("raised_time").isTextual()).isTrue();

            alarms.ack(alarm.getId(), "test");
            pusher.push();
            JsonNode acked = alarmNode(latest(frames), alarm.getId());
            assertThat(acked.get("status").asText()).isEqualTo("ack");
            assertThat(acked.get("ack_time").isTextual()).isTrue();

            alarms.clear(alarm.getId());
            pusher.push();
            assertThat(hasAlarm(latest(frames), alarm.getId())).isFalse();
        } finally {
            handler.afterConnectionClosed(session, CloseStatus.NORMAL);
        }
    }

    @Test
    void mixedTenantFrameOnlyContainsTheAuthorizedConnectionsAndAlarms() throws Exception {
        var manager = mock(ConnectionManager.class);
        var alarms = mock(AlarmService.class);
        var applications = mock(ApplicationMapper.class);
        var own = new ApplicationEntity();
        own.setId(31L);
        own.setTenant_id(1L);
        var other = new ApplicationEntity();
        other.setId(42L);
        other.setTenant_id(2L);
        when(applications.selectList(any())).thenReturn(List.of(own, other));
        when(manager.snapshots()).thenReturn(List.of(
                new ConnectionSnapshot(31L, "A", "own", "lift", "sim", "RUNNING", 0, 0, Map.of()),
                new ConnectionSnapshot(42L, "B", "other", "lift", "sim", "RUNNING", 0, 0, Map.of())));
        when(manager.slotUsage()).thenReturn(new ConnectionManager.SlotUsage(8, 2));
        AlarmEntity one = new AlarmEntity();
        one.setId(311L);
        one.setTenant_id(1L);
        AlarmEntity two = new AlarmEntity();
        two.setId(422L);
        two.setTenant_id(2L);
        when(alarms.listActive(null)).thenReturn(List.of(one, two));
        var local = new MonitorWebSocketHandler(auth);
        var session = mock(WebSocketSession.class);
        var grant = auth.grant(auth.login(MonitorSecurityFixture.LOGIN).orElseThrow().accessToken()).orElseThrow();
        when(session.isOpen()).thenReturn(true);
        when(session.getAttributes()).thenReturn(Map.of(MonitorWsHandshakeInterceptor.GRANT, grant));
        List<String> frames = new CopyOnWriteArrayList<>();
        doAnswer(invocation -> {
            frames.add(((TextMessage) invocation.getArgument(0)).getPayload());
            return null;
        }).when(session).sendMessage(any(TextMessage.class));
        local.afterConnectionEstablished(session);
        new MonitorPusher(manager, alarms, local, new tools.jackson.databind.ObjectMapper(), applications).push();
        JsonNode frame = latest(frames);
        assertThat(frame.path("connections").size()).isEqualTo(1);
        assertThat(frame.at("/connections/0/appId").asLong()).isEqualTo(31L);
        assertThat(frame.at("/slots/used").asInt()).isEqualTo(1);
        assertThat(frame.path("alarms").size()).isEqualTo(1);
        assertThat(frame.at("/alarms/0/id").asLong()).isEqualTo(311L);
    }

    private static JsonNode latest(List<String> frames) throws Exception {
        assertThat(frames).isNotEmpty();
        return JSON.readTree(frames.get(frames.size() - 1));
    }

    private static JsonNode alarmNode(JsonNode frame, Long id) {
        for (JsonNode alarm : frame.get("alarms")) {
            if (alarm.get("id").asLong() == id) {
                return alarm;
            }
        }
        throw new AssertionError("alarm missing from monitor frame: " + id);
    }

    private static boolean hasAlarm(JsonNode frame, Long id) {
        for (JsonNode alarm : frame.get("alarms")) {
            if (alarm.get("id").asLong() == id) {
                return true;
            }
        }
        return false;
    }
}
