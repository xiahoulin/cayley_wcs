package com.cayleywcs.auth;

import jakarta.servlet.ServletException;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.List;
import javax.security.auth.x500.X500Principal;
import org.apache.catalina.connector.Connector;
import org.apache.catalina.connector.Request;
import org.apache.catalina.connector.Response;
import org.apache.catalina.valves.ValveBase;
import org.apache.coyote.http11.Http11NioProtocol;
import org.apache.tomcat.util.net.SSLHostConfig;
import org.apache.tomcat.util.net.SSLHostConfigCertificate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** The logout connector is isolated from both normal HTTP and management traffic. */
@Configuration(proxyBeanMethods = false)
public class LogoutTransport {
    static final String PATH = "/auth/sso/backchannel-logout";
    private static final X500Principal RELAY = new X500Principal("CN=cayley-apisix-logout");
    private static final String CLIENT_AUTH = "1.3.6.1.5.5.7.3.2";

    @Bean
    WebServerFactoryCustomizer<TomcatServletWebServerFactory> logoutConnector(
            @Value("${sso.logout.tls.port:0}") int port,
            @Value("${sso.logout.tls.address:127.0.0.1}") String address,
            @Value("${sso.logout.tls.directory:}") String directory) {
        return factory -> {
            Connector channel = connector(port, address, directory);
            if (channel != null) factory.addAdditionalConnectors(channel);
            factory.addEngineValves(new ValveBase(true) {
                @Override
                public void invoke(Request req, Response res) throws IOException, ServletException {
                    // Use the actual connector instance, never the Host port or forwarded headers.
                    int denial = reject(req, channel);
                    if (denial == 0) {
                        getNext().invoke(req, res);
                    } else {
                        res.setHeader("Cache-Control", "no-store");
                        res.setStatus(denial);
                        res.setContentLength(0);
                    }
                }
            });
        };
    }

    static int reject(Request req, Connector channel) {
        boolean exact = PATH.equals(req.getRequestURI());
        boolean mapped = PATH.equals(req.getDecodedRequestURI());
        if (channel == null || req.getConnector() != channel) return exact || mapped ? 404 : 0;
        if (!exact || !mapped || !"POST".equals(req.getMethod()) || req.getQueryString() != null) return 404;
        if (!req.isSecure() || !(req.getAttribute("jakarta.servlet.request.X509Certificate")
                instanceof X509Certificate[] chain) || chain.length == 0) return 403;
        // Tomcat already required a trusted chain. Restrict its leaf to this relay.
        try {
            X509Certificate leaf = chain[0];
            leaf.checkValidity();
            return RELAY.equals(leaf.getSubjectX500Principal()) && leaf.getBasicConstraints() < 0
                    && List.of(CLIENT_AUTH).equals(leaf.getExtendedKeyUsage()) ? 0 : 403;
        } catch (GeneralSecurityException invalid) {
            return 403;
        }
    }

    static Connector connector(int port, String address, String directory) {
        if (port == 0 && directory.isBlank()) return null;
        if (port < 1 || port > 65535 || address.isBlank() || !Path.of(directory).isAbsolute())
            throw new IllegalStateException("Incomplete SSO logout TLS configuration");
        try {
            InetAddress bind = InetAddress.getByName(address);
            if (!bind.isLoopbackAddress() && !bind.isSiteLocalAddress())
                throw new IllegalStateException("SSO logout listener requires a private address");
            Path root = Path.of(directory);
            char[] password = Files.readString(root.resolve("store.pass")).strip().toCharArray();
            if (password.length == 0) throw new IllegalStateException("Missing SSO logout key password");
            try {
                var protocol = new Http11NioProtocol();
                protocol.setAddress(bind);
                protocol.setSSLEnabled(true);
                protocol.setMaxThreads(12);
                protocol.setConnectionTimeout(5000);
                Connector connector = new Connector(protocol);
                connector.setPort(port);
                connector.setScheme("https");
                connector.setSecure(true);
                connector.setMaxPostSize(16384);
                var host = new SSLHostConfig();
                host.setCertificateVerification("required");
                host.setTrustStore(load(root.resolve("relay-ca.p12"), password));
                var cert = new SSLHostConfigCertificate(host, SSLHostConfigCertificate.Type.UNDEFINED);
                cert.setCertificateKeystore(load(root.resolve("server.p12"), password));
                cert.setCertificateKeyPassword(new String(password));
                host.addCertificate(cert);
                connector.addSslHostConfig(host);
                return connector;
            } finally {
                Arrays.fill(password, '\0');
            }
        } catch (IOException | GeneralSecurityException problem) {
            throw new IllegalStateException("Cannot load SSO logout TLS configuration", problem);
        }
    }

    private static KeyStore load(Path file, char[] password) throws GeneralSecurityException, IOException {
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (var stream = Files.newInputStream(file)) {
            store.load(stream, password);
        }
        if (store.size() == 0) throw new GeneralSecurityException("Empty SSO logout store");
        return store;
    }
}
