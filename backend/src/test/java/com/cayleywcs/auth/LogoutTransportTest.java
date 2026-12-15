package com.cayleywcs.auth;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.security.cert.CertificateExpiredException;
import java.security.cert.X509Certificate;
import java.util.List;
import javax.security.auth.x500.X500Principal;
import org.apache.catalina.connector.Connector;
import org.apache.catalina.connector.Request;
import org.junit.jupiter.api.Test;

class LogoutTransportTest {
    private static final String PATH = "/auth/sso/backchannel-logout";

    private Request request(Connector connector, String path) {
        var request = mock(Request.class);
        when(request.getRequestURI()).thenReturn(path);
        when(request.getDecodedRequestURI()).thenReturn(path);
        when(request.getConnector()).thenReturn(connector);
        when(request.getMethod()).thenReturn("POST");
        when(request.isSecure()).thenReturn(true);
        return request;
    }

    @Test void noImplicitListenerOrPartialConfiguration() {
        assertNull(LogoutTransport.connector(0, "127.0.0.1", ""));
        assertThrows(IllegalStateException.class, () -> LogoutTransport.connector(0, "localhost", "present"));
        assertThrows(IllegalStateException.class, () -> LogoutTransport.connector(443, "localhost", ""));
        assertThrows(IllegalStateException.class, () -> LogoutTransport.connector(65536, "localhost", "relative"));
    }

    @Test void ordinaryTrafficCannotReachLogoutEvenWhenThePrivatePortIsOff() {
        Connector normal = mock(Connector.class);
        Connector dedicated = mock(Connector.class);
        var logout = request(normal, PATH);
        assertEquals(404, LogoutTransport.reject(logout, null));
        assertEquals(404, LogoutTransport.reject(logout, dedicated));
        when(logout.getRequestURI()).thenReturn(PATH + ";extra");
        assertEquals(404, LogoutTransport.reject(logout, dedicated));
        assertEquals(0, LogoutTransport.reject(request(normal, "/auth/options"), dedicated));
        assertEquals(404, LogoutTransport.reject(request(dedicated, "/auth/options"), dedicated));
    }

    @Test void dedicatedListenerOnlyAcceptsAnExactPost() {
        Connector channel = mock(Connector.class);
        var req = request(channel, PATH);
        when(req.getMethod()).thenReturn("GET");
        assertEquals(404, LogoutTransport.reject(req, channel));
        when(req.getMethod()).thenReturn("POST");
        when(req.getQueryString()).thenReturn("x");
        assertEquals(404, LogoutTransport.reject(req, channel));
        when(req.getQueryString()).thenReturn(null);
        when(req.getRequestURI()).thenReturn(PATH + ";extra");
        assertEquals(404, LogoutTransport.reject(req, channel));
    }

    @Test void requireVerifiedRelayLeafAndClientOnlyUsage() throws Exception {
        Connector channel = mock(Connector.class);
        var req = request(channel, PATH);
        assertEquals(403, LogoutTransport.reject(req, channel));
        var leaf = mock(X509Certificate.class);
        when(req.getAttribute("jakarta.servlet.request.X509Certificate")).thenReturn(new X509Certificate[]{leaf});
        when(leaf.getBasicConstraints()).thenReturn(-1);
        when(leaf.getSubjectX500Principal()).thenReturn(new X500Principal("CN=other"));
        when(leaf.getExtendedKeyUsage()).thenReturn(List.of("1.3.6.1.5.5.7.3.2"));
        assertEquals(403, LogoutTransport.reject(req, channel));
        when(leaf.getSubjectX500Principal()).thenReturn(new X500Principal("CN=cayley-apisix-logout"));
        assertEquals(0, LogoutTransport.reject(req, channel));
        when(req.isSecure()).thenReturn(false);
        assertEquals(403, LogoutTransport.reject(req, channel));
        when(req.isSecure()).thenReturn(true);
        when(leaf.getExtendedKeyUsage()).thenReturn(List.of("1.3.6.1.5.5.7.3.1"));
        assertEquals(403, LogoutTransport.reject(req, channel));
        when(leaf.getExtendedKeyUsage()).thenReturn(List.of("1.3.6.1.5.5.7.3.2"));
        doThrow(new CertificateExpiredException()).when(leaf).checkValidity();
        assertEquals(403, LogoutTransport.reject(req, channel));
    }
}
