package com.cayleywcs.monitor;

import com.cayleywcs.auth.AuthService;
import com.cayleywcs.auth.AuthService.SessionGrant;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.io.IOException;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

/** Monitor authorization runs independently of frame production, including on idle connections. */
@Component
public class MonitorWebSocketHandler extends TextWebSocketHandler {
    private static final long LEASE_NANOS = TimeUnit.MILLISECONDS.toNanos(2500);
    private final ConcurrentHashMap<WebSocketSession, Subscription> sessions = new ConcurrentHashMap<>();
    private final AuthService auth;

    private static final class Subscription {
        final SessionGrant grant;
        final AtomicBoolean checking = new AtomicBoolean();
        volatile long checkedAt = System.nanoTime();

        Subscription(SessionGrant grant) {
            this.grant = grant;
        }

        boolean expired() {
            return grant.expiresAtMillis() <= System.currentTimeMillis()
                    || System.nanoTime() - checkedAt >= LEASE_NANOS;
        }
    }

    public MonitorWebSocketHandler(AuthService auth) {
        this.auth = auth;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) throws IOException {
        Object attr = session.getAttributes().get(MonitorWsHandshakeInterceptor.GRANT);
        if (!(attr instanceof SessionGrant grant) || grant.expiresAtMillis() <= System.currentTimeMillis()) {
            session.close(CloseStatus.POLICY_VIOLATION);
            return;
        }
        sessions.put(session, new Subscription(grant));
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        sessions.remove(session);
    }

    /** Never perform blocking database, Redis or socket I/O on the deadline scheduler. */
    @Scheduled(fixedRate = 500, scheduler = "monitorAuthScheduler")
    public void enforceAuthorization() {
        sessions.forEach((session, sub) -> {
            if (!session.isOpen()) {
                sessions.remove(session, sub);
            } else if (sub.expired()) {
                disconnect(session, sub);
            } else if (sub.checking.compareAndSet(false, true)) {
                Thread.startVirtualThread(() -> {
                    long started = System.nanoTime();
                    try {
                        // A slow read cannot renew an expired lease or extend it by its own latency.
                        if (!auth.accepts(sub.grant) || sub.expired()) disconnect(session, sub);
                        else sub.checkedAt = started;
                    } catch (RuntimeException ex) {
                        disconnect(session, sub);
                    } finally {
                        sub.checking.set(false);
                    }
                });
            }
        });
    }

    private void disconnect(WebSocketSession session, Subscription sub) {
        if (sessions.remove(session, sub)) {
            Thread.startVirtualThread(() -> {
                try {
                    session.close(CloseStatus.POLICY_VIOLATION);
                } catch (IOException | RuntimeException ignored) {
                    // Already removed from all broadcasts. Transport exceptions may contain the ticket URL.
                }
            });
        }
    }

    Set<Long> tenants() {
        return sessions.values().stream().map(s -> s.grant.user().tenantId()).collect(Collectors.toSet());
    }

    void broadcast(long tenant, String json) {
        TextMessage message = new TextMessage(json);
        sessions.forEach((session, sub) -> {
            if (sub.grant.user().tenantId() != tenant) return;
            try {
                if (sub.expired() || !auth.accepts(sub.grant)) {
                    disconnect(session, sub);
                    return;
                }
                synchronized (session) {
                    if (sessions.get(session) == sub && !sub.expired() && session.isOpen()) session.sendMessage(message);
                }
            } catch (RuntimeException | IOException ex) {
                disconnect(session, sub);
            }
        });
    }

    public int sessionCount() {
        return sessions.size();
    }
}
