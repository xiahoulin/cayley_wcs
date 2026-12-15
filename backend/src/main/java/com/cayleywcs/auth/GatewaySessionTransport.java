package com.cayleywcs.auth;

import org.springframework.beans.factory.ObjectProvider;
import jakarta.servlet.ServletException;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.cert.X509Certificate;
import java.util.List;
import javax.security.auth.x500.X500Principal;
import org.apache.catalina.connector.Connector;
import org.apache.catalina.connector.Request;
import org.apache.catalina.connector.Response;
import org.apache.catalina.valves.ValveBase;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** The APISIX session connector is isolated from both normal HTTP and management traffic. */
@Configuration(proxyBeanMethods = false)
public class GatewaySessionTransport {
    static final String CHECK = "/_cayley/session/active";
    static final String KEYS = "/.well-known/jwks.json";
    private static final X500Principal RELAY = new X500Principal("CN=cayley-apisix-session");
    private static final String CLIENT_AUTH = "1.3.6.1.5.5.7.3.2";

    @Bean
    WebServerFactoryCustomizer<TomcatServletWebServerFactory> gatewaySessionConnector(
            @Value("${gateway.session.tls.port:0}") int port,
            @Value("${gateway.session.tls.address:127.0.0.1}") String address,
            @Value("${gateway.session.tls.directory:}") String directory,
            ObjectProvider<GatewaySessionVerifier> verifier) {
        return factory -> {
            Connector channel = LogoutTransport.connector(port, address, directory);
            if (channel == null) return;
            channel.setProperty("maxHttpRequestHeaderSize", "24576");
            factory.addAdditionalConnectors(channel);
            factory.addEngineValves(new ValveBase(true) {
                @Override
                public void invoke(Request req, Response res) throws IOException, ServletException {
                    // Use the actual connector instance, never the Host port or forwarded headers.
                    int denial = inspect(req, channel, verifier);
                    if (denial == 0) {
                        getNext().invoke(req, res);
                    } else {
                        res.setHeader("Cache-Control", "no-store");
                        res.setStatus(denial);
                        if (denial == 204) res.setHeader("X-Cayley-Session-App", "wcs");
                        else res.setContentLength(0);
                    }
                }
            });
        };
    }

    static int inspect(Request req, Connector channel, ObjectProvider<GatewaySessionVerifier> verifier) {
        String path = req.getRequestURI();
        if (channel == null || req.getConnector() != channel) {
            return CHECK.equals(path) || CHECK.equals(req.getDecodedRequestURI()) ? 404 : 0;
        }
        boolean keys = KEYS.equals(path) && "GET".equals(req.getMethod());
        if ((!keys && !(CHECK.equals(path) && "POST".equals(req.getMethod())))
                || !path.equals(req.getDecodedRequestURI()) || req.getQueryString() != null) return 404;
        if (!req.isSecure() || !(req.getAttribute("jakarta.servlet.request.X509Certificate")
                instanceof X509Certificate[] chain) || chain.length == 0) return 403;
        try {
            X509Certificate leaf = chain[0];
            leaf.checkValidity();
            if (!RELAY.equals(leaf.getSubjectX500Principal()) || leaf.getBasicConstraints() >= 0
                    || !List.of(CLIENT_AUTH).equals(leaf.getExtendedKeyUsage())) return 403;
        } catch (GeneralSecurityException invalid) {
            return 403;
        }
        if (req.getHeader("Cookie") != null || req.getContentLengthLong() > 0
                || req.getHeader("Transfer-Encoding") != null) return 400;
        if (keys) return req.getHeader("Authorization") == null ? 0 : 400;
        var headers = req.getHeaders("Authorization");
        if (!headers.hasMoreElements()) return 401;
        String value = headers.nextElement();
        if (headers.hasMoreElements() || value.length() > 16391 || !value.startsWith("Bearer ")
                || value.length() <= 7 || value.indexOf(',') >= 0) return 401;
        try {
            int status = verifier.getObject().check(value.substring(7));
            return switch (status) {
                case 204, 401, 403 -> status;
                default -> 503;
            };
        } catch (RuntimeException unavailable) {
            return 503;
        }
    }
}
