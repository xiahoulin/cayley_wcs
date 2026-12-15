package com.cayleywcs.monitor;

import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;
import com.cayleywcs.auth.SessionUnavailableException;

/** /ws/monitor 在 Security 过滤器中放行 GET，仅此拦截器能放行实际升级。 */
@Component
public class MonitorWsHandshakeInterceptor implements HandshakeInterceptor {
    static final String GRANT = "monitorSessionGrant";
    private final MonitorWsTickets tickets;

    public MonitorWsHandshakeInterceptor(MonitorWsTickets tickets) {
        this.tickets = tickets;
    }

    @Override
    public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                   WebSocketHandler wsHandler, Map<String, Object> attributes) {
        String query = request.getURI().getRawQuery();
        try {
            if (MonitorWsTickets.RESOURCE.equals(request.getURI().getRawPath())
                    && query != null && query.matches("ticket=[A-Za-z0-9_-]{43}")) {
                var grant = tickets.consume(query.substring("ticket=".length()));
                if (grant != null) {
                    attributes.put(GRANT, grant);
                    return true;
                }
            }
            response.setStatusCode(HttpStatus.FORBIDDEN);
        } catch (SessionUnavailableException ex) {
            response.setStatusCode(HttpStatus.SERVICE_UNAVAILABLE);
            response.getHeaders().set("Retry-After", "3");
        }
        return false;
    }

    @Override
    public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
                               WebSocketHandler wsHandler, Exception exception) {
    }
}
