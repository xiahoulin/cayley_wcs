package com.cayleywcs.auth;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.security.cert.X509Certificate;
import java.util.Collections;
import java.util.List;
import javax.security.auth.x500.X500Principal;
import org.apache.catalina.connector.Connector;
import org.apache.catalina.connector.Request;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

class GatewaySessionTransportTest {
    final Connector channel = mock(Connector.class);
    final Request req = mock(Request.class);
    final X509Certificate client = mock(X509Certificate.class);
    final GatewaySessionVerifier sessions = mock(GatewaySessionVerifier.class);
    @SuppressWarnings("unchecked")
    final ObjectProvider<GatewaySessionVerifier> provider = mock(ObjectProvider.class);

    GatewaySessionTransportTest() throws Exception {
        when(req.getConnector()).thenReturn(channel);
        when(req.getMethod()).thenReturn("POST");
        when(req.getRequestURI()).thenReturn(GatewaySessionTransport.CHECK);
        when(req.getDecodedRequestURI()).thenReturn(GatewaySessionTransport.CHECK);
        when(req.isSecure()).thenReturn(true);
        when(req.getAttribute("jakarta.servlet.request.X509Certificate")).thenReturn(new X509Certificate[]{client});
        when(client.getSubjectX500Principal()).thenReturn(new X500Principal("CN=cayley-apisix-session"));
        when(client.getBasicConstraints()).thenReturn(-1);
        when(client.getExtendedKeyUsage()).thenReturn(List.of("1.3.6.1.5.5.7.3.2"));
        when(req.getHeaders("Authorization")).thenAnswer(i -> Collections.enumeration(List.of("Bearer a.b.c")));
        when(provider.getObject()).thenReturn(sessions);
    }

    int inspect() { return GatewaySessionTransport.inspect(req, channel, provider); }

    @Test void enforceRealConnectorAndExactTarget() {
        assertEquals(404, GatewaySessionTransport.inspect(req, mock(Connector.class), provider));
        when(req.getQueryString()).thenReturn("s");
        assertEquals(404, inspect());
        when(req.getQueryString()).thenReturn(null);
        when(req.getRequestURI()).thenReturn("/admin/me");
        when(req.getDecodedRequestURI()).thenReturn("/admin/me");
        assertEquals(404, inspect());
        assertEquals(0, GatewaySessionTransport.inspect(req, mock(Connector.class), provider));
        verifyNoInteractions(sessions);
    }

    @Test void requireDedicatedClientForKeysAndChecks() {
        when(client.getSubjectX500Principal()).thenReturn(new X500Principal("CN=cayley-apisix-logout"));
        assertEquals(403, inspect());
        when(req.getRequestURI()).thenReturn(GatewaySessionTransport.KEYS);
        when(req.getDecodedRequestURI()).thenReturn(GatewaySessionTransport.KEYS);
        when(req.getMethod()).thenReturn("GET");
        assertEquals(403, inspect());
        when(client.getSubjectX500Principal()).thenReturn(new X500Principal("CN=cayley-apisix-session"));
        assertEquals(0, inspect());
        when(req.getHeader("Authorization")).thenReturn("Bearer a.b.c");
        assertEquals(400, inspect());
        verifyNoInteractions(sessions);
    }

    @Test void disallowCookiesBodiesOrDuplicateAuthorization() {
        when(req.getHeader("Cookie")).thenReturn("test");
        assertEquals(400, inspect());
        when(req.getHeader("Cookie")).thenReturn(null);
        when(req.getContentLengthLong()).thenReturn(1L);
        assertEquals(400, inspect());
        when(req.getContentLengthLong()).thenReturn(0L);
        when(req.getHeaders("Authorization")).thenReturn(Collections.enumeration(List.of("Bearer a","Bearer b")));
        assertEquals(401, inspect());
        verifyNoInteractions(sessions);
    }

    @Test void onlyExplicitActiveResultAllows() {
        when(sessions.check("a.b.c")).thenReturn(204,401,403,200,503).thenThrow(new IllegalStateException());
        for (int code : new int[]{204,401,403,503,503,503}) assertEquals(code, inspect());
    }
}
