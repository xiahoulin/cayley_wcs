package com.cayleywcs.monitor;

import com.cayleywcs.auth.AuthService;
import com.cayleywcs.auth.JwtService;
import com.cayleywcs.auth.LoginPolicy;
import com.cayleywcs.auth.SessionUnavailableException;
import org.junit.jupiter.api.Test;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.http.server.ServletServerHttpResponse;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketSession;

import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MonitorTicketStageTest {
    private final MonitorSecurityFixture shared = new MonitorSecurityFixture();
    private final String signing = UUID.randomUUID().toString();
    private final AuthService a = shared.testMonitorAuth(new JwtService(signing));
    private final AuthService b = shared.testMonitorAuth(new JwtService(signing));
    private final MonitorWsTickets first = new MonitorWsTickets(shared.provider(), a, 30000);
    private final MonitorWsTickets peer = new MonitorWsTickets(shared.provider(), b, 30000);
    private final String access = a.login(MonitorSecurityFixture.LOGIN).orElseThrow().accessToken();
    private final AuthService.SessionGrant grant = a.grant(access).orElseThrow();

    @Test void atomicCrossNodeRedemptionUsesDigestAndDoesNotStoreTheBearer() throws Exception {
        var ticket = first.issue(grant);
        assertEquals(43, ticket.ticket().length());
        assertTrue(ticket.expiresAtMillis() <= System.currentTimeMillis() + 30000);
        assertFalse(shared.redis.data.toString().contains(access));
        assertFalse(shared.redis.data.toString().contains(ticket.ticket()));
        var barrier = new CyclicBarrier(2);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var x = workers.submit(() -> { barrier.await(); return first.consume(ticket.ticket()); });
            var y = workers.submit(() -> { barrier.await(); return peer.consume(ticket.ticket()); });
            var one = x.get(3, TimeUnit.SECONDS);
            var two = y.get(3, TimeUnit.SECONDS);
            assertNotEquals(one == null, two == null);
            assertEquals(grant, one == null ? two : one);
        }
        assertNull(peer.consume(ticket.ticket()));
        shared.redis.full = true;
        var error = assertThrows(ResponseStatusException.class, () -> first.issue(grant));
        assertEquals(429, error.getStatusCode().value());
    }

    @Test void strictHandshakeUrlRejectsAlternateResourcesAndLegacyTokenParameters() {
        String query = "ticket=" + first.issue(grant).ticket();
        assertEquals(403, handshake("/ws/other", query));
        assertEquals(403, handshake("/ws/monitor", query + "&" + query));
        assertEquals(403, handshake("/ws/monitor", query + "&token=extra"));
        assertEquals(403, handshake("/ws/monitor", "ticket=" + access));
        assertEquals(200, handshake("/ws/monitor", query));
        assertEquals(403, handshake("/ws/monitor", query));
    }

    private int handshake(String path, String query) {
        var request = new MockHttpServletRequest("GET", path);
        request.setQueryString(query);
        var response = new MockHttpServletResponse();
        var attrs = new HashMap<String, Object>();
        boolean ok = new MonitorWsHandshakeInterceptor(peer).beforeHandshake(
                new ServletServerHttpRequest(request), new ServletServerHttpResponse(response), null, attrs);
        if (ok) assertEquals(grant, attrs.get(MonitorWsHandshakeInterceptor.GRANT));
        else assertTrue(attrs.isEmpty());
        return response.getStatus();
    }

    @Test void revokedDisabledAndRevisedParentsCannotRedeemUnusedTickets() {
        var loggedOut = first.issue(grant);
        assertTrue(b.logout(access));
        assertNull(first.consume(loggedOut.ticket()));

        var next = a.login(MonitorSecurityFixture.LOGIN).orElseThrow();
        var disabled = first.issue(a.grant(next.accessToken()).orElseThrow());
        shared.disabled = true;
        assertNull(peer.consume(disabled.ticket()));
        shared.disabled = false;

        var third = b.login(MonitorSecurityFixture.LOGIN).orElseThrow();
        var revised = peer.issue(b.grant(third.accessToken()).orElseThrow());
        shared.user.setRoleRevision("new");
        assertNull(first.consume(revised.ticket()));
        assertTrue(a.grant(third.accessToken()).isEmpty());
    }

    @Test void missingBackendRejectsIssueAndHandshake() {
        String value = first.issue(grant).ticket();
        shared.redis.down = true;
        assertThrows(SessionUnavailableException.class, () -> first.issue(grant));
        assertEquals(503, handshake("/ws/monitor", "ticket=" + value));
    }

    @Test void localReactivationInvalidatesPendingTicketsAndIdleMonitorsOnBothNodes() throws Exception {
        var unused = a.login(MonitorSecurityFixture.LOGIN).orElseThrow().accessToken();
        var staleTicket = first.issue(a.grant(unused).orElseThrow());
        var epoch = mock(LoginPolicy.class);
        when(epoch.local()).thenReturn(true);
        when(epoch.localEpoch()).thenReturn(7L);
        var next = shared.authAt(new JwtService(signing), epoch);
        var sibling = shared.authAt(new JwtService(signing), epoch);
        var issuer = new MonitorWsTickets(shared.provider(), next, 30000);
        var consumer = new MonitorWsTickets(shared.provider(), sibling, 30000);
        assertNull(consumer.consume(staleTicket.ticket()));
        var token = next.login(MonitorSecurityFixture.LOGIN).orElseThrow().accessToken();
        var fresh = next.grant(token).orElseThrow();
        assertNotEquals(grant.identityTag(), fresh.identityTag());
        assertEquals(fresh, consumer.consume(issuer.issue(fresh).ticket()));

        var retiring = mock(LoginPolicy.class);
        when(retiring.local()).thenReturn(true);
        var old = shared.authAt(new JwtService(signing), retiring);
        assertTrue(old.accepts(grant));
        var handler = new MonitorWebSocketHandler(old);
        var client = new Client();
        handler.afterConnectionEstablished(client.socket);
        when(retiring.local()).thenReturn(false);
        handler.enforceAuthorization();
        client.assertClosed();
        assertTrue(old.authenticate(token).isEmpty());
        assertTrue(sibling.authenticate(token).isPresent());
    }

    @Test void idleChecksCloseOnLogoutOrDependencyFailureWithoutFrames() throws Exception {
        var handler = new MonitorWebSocketHandler(b);
        var outage = new Client();
        handler.afterConnectionEstablished(outage.socket);
        shared.redis.down = true;
        handler.enforceAuthorization();
        outage.assertClosed();
        shared.redis.down = false;

        var logout = new Client();
        handler.afterConnectionEstablished(logout.socket);
        a.logout(access);
        handler.enforceAuthorization();
        logout.assertClosed();
        assertEquals(0, handler.sessionCount());
    }

    @Test void staleFrameOrAnotherTenantsFrameCannotBeDelivered() throws Exception {
        var handler = new MonitorWebSocketHandler(b);
        var client = new Client();
        handler.afterConnectionEstablished(client.socket);
        handler.broadcast(2, "other");
        assertEquals(0, client.frames.get());
        handler.broadcast(1, "own");
        assertEquals(1, client.frames.get());
        shared.user.setUserRevision("changed");
        handler.broadcast(1, "stale");
        client.assertClosed();
        assertEquals(1, client.frames.get());
    }

    @Test void stalledReviewCannotRenewIdleConnectionPastItsLease() throws Exception {
        var handler = new MonitorWebSocketHandler(b);
        var client = new Client();
        handler.afterConnectionEstablished(client.socket);
        shared.stalled = new CountDownLatch(1);
        try {
            handler.enforceAuthorization();
            Thread.sleep(2600);
            handler.enforceAuthorization();
            client.assertClosed();
        } finally {
            shared.stalled.countDown();
        }
        assertEquals(0, handler.sessionCount());
    }

    private final class Client {
        final CompletableFuture<CloseStatus> closed = new CompletableFuture<>();
        final AtomicInteger frames = new AtomicInteger();
        final WebSocketSession socket = (WebSocketSession) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{WebSocketSession.class}, (proxy, method, args) ->
                        switch (method.getName()) {
                            case "hashCode" -> System.identityHashCode(proxy);
                            case "equals" -> proxy == args[0];
                            case "getAttributes" -> Map.of(MonitorWsHandshakeInterceptor.GRANT, grant);
                            case "isOpen" -> !closed.isDone();
                            case "sendMessage" -> { frames.incrementAndGet(); yield null; }
                            case "close" -> { closed.complete((CloseStatus) args[0]); yield null; }
                            default -> throw new AssertionError(method.getName());
                        });

        void assertClosed() throws Exception {
            assertEquals(CloseStatus.POLICY_VIOLATION, closed.get(2, TimeUnit.SECONDS));
        }
    }
}
