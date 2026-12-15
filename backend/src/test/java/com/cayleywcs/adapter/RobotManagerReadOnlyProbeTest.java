package com.cayleywcs.adapter;

import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** Offline only: synthetic route records and raw addresses, no name lookup, socket or subprocess. */
class RobotManagerReadOnlyProbeTest {
    private final String client = UUID.randomUUID().toString().replace("-", "");
    private final String project = "cgw-verify-" + client.substring(0, 16);
    private final String secret = client + UUID.randomUUID().toString().replace("-", "");
    private final String input = """
            {"project":"%s","client_id":"%s","client_secret":"%s"}
            """.formatted(project, client, secret).trim();

    @Test void onlyExactProjectAndStdinFieldsAreAccepted() throws Exception {
        assertEquals(2, RobotManagerReadOnlyProbe.input(input.getBytes(StandardCharsets.UTF_8), project).size());
        for (String invalid : List.of(input.replace(project, "other"),
                input.replace(client, "x"), input.replace(secret, "x"),
                input.replace("}", ",\"host\":\"rm\"}"),
                input.replace("}", ",\"project\":\"" + project + "\"}"),
                input + "{}", input + " ".repeat(1025))) {
            assertThrows(Exception.class, () -> RobotManagerReadOnlyProbe.input(
                    invalid.getBytes(StandardCharsets.UTF_8), project));
        }
    }

    @Test void onlyNoArgumentOrOneExactIdleReconnectFlagIsAccepted() {
        assertFalse(RobotManagerReadOnlyProbe.idleReconnect(new String[0]));
        assertTrue(RobotManagerReadOnlyProbe.idleReconnect(new String[]{"--idle-reconnect"}));
        for (String[] args : List.of(new String[]{""}, new String[]{"--idle-reconnect=1"},
                new String[]{"--idle-reconnect", "--idle-reconnect"}, new String[]{"--idle-reconnect", "extra"},
                new String[]{"--idle-reconnect "}, new String[]{"--IDLE-RECONNECT"})) {
            assertThrows(IllegalStateException.class, () -> RobotManagerReadOnlyProbe.idleReconnect(args));
        }
    }

    @Test void heartbeatMustObserveTheExactDeviceAuthorizationDenial() {
        RobotManagerReadOnlyProbe.requireDenied(Map.of("state", "UNAVAILABLE", "code", "RM_FORBIDDEN"));
        for (String code : List.of("", "RM_UNAUTHORIZED", "RM_DEVICE_OFFLINE", "RM_FORBIDDEN_EXTRA")) {
            assertThrows(IllegalStateException.class, () -> RobotManagerReadOnlyProbe.requireDenied(
                    Map.of("state", "UNAVAILABLE", "code", code)));
        }
        assertThrows(IllegalStateException.class, () -> RobotManagerReadOnlyProbe.requireDenied(
                Map.of("state", "CONNECTED", "code", "RM_FORBIDDEN")));
        assertThrows(IllegalStateException.class, () -> RobotManagerReadOnlyProbe.requireDenied(Map.of()));
    }

    @Test void defaultIndirectMissingAndMalformedRoutesFailClosed() {
        String header = "Iface Destination Gateway Flags RefCnt Use Metric Mask";
        for (var bad : List.of(List.of(header), List.of(header, "malformed"),
                List.of(header, "eth0 00000000 00000000 0001 0 0 0 00000000"),
                List.of(header, "eth0 000011AC 010011AC 0003 0 0 0 0000FFFF"),
                List.of(header, "eth0 000011AC 00000000 0001 0 0 0 00000000"))) {
            assertFalse(RobotManagerReadOnlyProbe.isolated(bad));
        }
    }

    @Test void onlyOnLinkPrivateIpv4IsEligible() throws Exception {
        var routes = List.of("Iface Destination Gateway Flags RefCnt Use Metric Mask",
                "eth0 000011AC 00000000 0001 0 0 0 0000FFFF");
        assertTrue(RobotManagerReadOnlyProbe.direct(routes, InetAddress.getByAddress(new byte[]{-84, 17, 0, 2})));
        assertFalse(RobotManagerReadOnlyProbe.direct(routes, InetAddress.getByAddress(new byte[]{-84, 18, 0, 2})));
        assertFalse(RobotManagerReadOnlyProbe.direct(routes, InetAddress.getByAddress(new byte[]{127, 0, 0, 1})));
        assertFalse(RobotManagerReadOnlyProbe.direct(routes, InetAddress.getByAddress(new byte[16])));
    }
}
