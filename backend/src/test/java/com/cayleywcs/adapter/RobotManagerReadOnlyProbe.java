package com.cayleywcs.adapter;

import com.cayleywcs.adapter.rm.RobotManagerAdapter;
import com.cayleywcs.application.entity.ApplicationEntity;
import com.cayleywcs.protocol.entity.ProtocolEntity;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ProxySelector;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** Disposable Docker verification only. No Spring startup, device configuration or action registration. */
public final class RobotManagerReadOnlyProbe {
    private RobotManagerReadOnlyProbe() { }

    public static void main(String[] args) {
        PrintStream report = System.out;
        // Adapter/library diagnostics must never reach the probe stream.
        System.setOut(new PrintStream(OutputStream.nullOutputStream()));
        System.setErr(System.out);
        String stage = "environment";
        try {
            boolean idleReconnect = idleReconnect(args);
            require(Files.isRegularFile(Path.of("/.dockerenv")));
            String project = System.getenv("CAYLEY_VERIFY_PROJECT");
            require(project != null && project.matches("cgw-verify-[0-9a-f]{16}"));
            var routes = Files.readAllLines(Path.of("/proc/net/route"));
            require(isolated(routes));
            var resolvers = Files.readAllLines(Path.of("/etc/resolv.conf")).stream()
                    .map(String::trim).filter(line -> line.startsWith("nameserver")).toList();
            require(resolvers.size() == 1 && resolvers.getFirst().matches("nameserver\\s+127\\.0\\.0\\.11"));
            require(System.getProperty("socksProxyHost") == null);
            ProxySelector.setDefault(ProxySelector.of(null));

            stage = "input";
            var credentials = input(System.in.readNBytes(1025), project);
            stage = "network";
            InetAddress[] addresses = InetAddress.getAllByName("rm");
            require(addresses.length == 1 && direct(routes, addresses[0]));
            require(NetworkInterface.getByInetAddress(addresses[0]) == null);

            var app = new ApplicationEntity();
            app.setId(1L);
            app.setApp_code("VERIFY_RM");
            app.setAdapter_type("robot_manager");
            app.setConn_params(Map.of("rm_ip", addresses[0].getHostAddress(),
                    "client_id", credentials.get("client_id"), "client_secret", credentials.get("client_secret"),
                    "rm_http_port", 20041, "rm_tcp_port", 20042, "robot_id", 1L));
            var protocol = new ProtocolEntity();
            protocol.setId(1L);
            protocol.setProtocol_code("VERIFY_TCP");
            protocol.setProtocol_type("tcp");
            protocol.setTimeoutMs(10000);

            stage = "connect";
            var adapter = new RobotManagerAdapter();
            var context = new AdapterContext(app, protocol, List.of());
            for (int round = 0; round < (idleReconnect ? 2 : 1); round++) {
                stage = round == 0 ? "connect" : "reconnect";
                try {
                    adapter.connect(context);
                    require(adapter.isConnected());
                    stage = "read";
                    heartbeat(adapter);
                    if (idleReconnect && round == 0) {
                        // No polling, reconnect or background scheduler during this interval.
                        stage = "idle";
                        Thread.sleep(130_000L);
                        require(adapter.isConnected());
                        heartbeat(adapter);
                    }
                    stage = "close";
                } finally {
                    adapter.disconnect();
                }
                require(!adapter.isConnected());
            }
            report.println("wcs_rm_adapter_connected");
            report.println("wcs_rm_adapter_read_denied");
            if (idleReconnect) {
                report.println("wcs_rm_adapter_idle_130");
                report.println("wcs_rm_adapter_reconnected");
            }
            report.println("wcs_rm_adapter_closed");
        } catch (Exception | LinkageError failure) {
            report.println("wcs_rm_adapter_" + stage + "_failed");
            System.exit(1);
        }
    }

    static boolean idleReconnect(String[] args) {
        if (args.length == 0) return false;
        require(args.length == 1 && "--idle-reconnect".equals(args[0]));
        return true;
    }

    private static void heartbeat(RobotManagerAdapter adapter) {
        // A successful ping alone does not prove that the application has no device grants.
        require(adapter.heartbeat() && adapter.isConnected());
        requireDenied(adapter.deviceConnection());
    }

    static void requireDenied(Map<String, ?> view) {
        require("UNAVAILABLE".equals(view.get("state")) && "RM_FORBIDDEN".equals(view.get("code")));
    }

    static Map<String, String> input(byte[] raw, String project) throws IOException {
        require(raw.length > 0 && raw.length <= 1024);
        var json = new ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(raw);
        require(json != null && json.isObject() && json.size() == 3
                && project.matches("cgw-verify-[0-9a-f]{16}") && project.equals(json.path("project").textValue()));
        String client = json.path("client_id").textValue();
        String secret = json.path("client_secret").textValue();
        require(client != null && client.matches("[0-9a-f]{32,64}")
                && secret != null && secret.matches("[0-9a-f]{48,128}") && !secret.equals(client));
        return Map.of("client_id", client, "client_secret", secret);
    }

    // Docker internal networks provide connected prefixes only. Reject defaults and all gateway routes.
    static boolean isolated(List<String> routes) {
        if (routes.size() < 2 || !routes.getFirst().startsWith("Iface")) return false;
        for (String row : routes.subList(1, routes.size())) {
            String[] fields = row.trim().split("\\s+");
            if (fields.length < 8 || !fields[1].matches("[0-9A-Fa-f]{8}") || fields[1].equals("00000000")
                    || !fields[2].equals("00000000") || !fields[7].matches("[0-9A-Fa-f]{8}")
                    || fields[7].equals("00000000")) return false;
        }
        return true;
    }

    static boolean direct(List<String> routes, InetAddress target) {
        if (!isolated(routes) || !(target instanceof Inet4Address) || !target.isSiteLocalAddress()) return false;
        // Linux /proc/net/route represents IPv4 words in host byte order.
        int address = java.nio.ByteBuffer.wrap(target.getAddress()).order(java.nio.ByteOrder.nativeOrder()).getInt();
        for (String row : routes.subList(1, routes.size())) {
            String[] fields = row.trim().split("\\s+");
            int network = Integer.parseUnsignedInt(fields[1], 16);
            int mask = Integer.parseUnsignedInt(fields[7], 16);
            if ((address & mask) == network) return true;
        }
        return false;
    }

    private static void require(boolean valid) {
        if (!valid) throw new IllegalStateException("probe rejected");
    }
}
