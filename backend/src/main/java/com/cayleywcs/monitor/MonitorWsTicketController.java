package com.cayleywcs.monitor;

import com.cayleywcs.auth.AuthService;
import com.cayleywcs.common.api.ApiResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** 浏览器用 Authorization: Bearer 换取一次性 WS 握手票据。 */
@RestController
@RequestMapping(consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
public class MonitorWsTicketController {
    private final AuthService auth;
    private final MonitorWsTickets tickets;

    public MonitorWsTicketController(AuthService auth, MonitorWsTickets tickets) {
        this.auth = auth;
        this.tickets = tickets;
    }

    @PostMapping("/monitor/ws-ticket")
    public ResponseEntity<ApiResponse<MonitorWsTickets.Ticket>> issue(@RequestHeader("Authorization") String authorization) {
        var grant = authorization.startsWith("Bearer ") ? auth.grant(authorization.substring(7)).orElse(null) : null;
        if (grant == null) return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                .body(ApiResponse.error("需要有效的登录会话", 401));
        try {
            return ResponseEntity.ok().header("Cache-Control", "no-store").body(ApiResponse.success(tickets.issue(grant)));
        } catch (ResponseStatusException ex) {
            return ResponseEntity.status(ex.getStatusCode()).body(ApiResponse.error("WS 票据暂不可用", ex.getStatusCode().value()));
        }
    }
}
