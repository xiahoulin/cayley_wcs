package com.cayleywcs.device.endpoint.impl;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.cayleywcs.common.exception.ErrorCode;
import com.cayleywcs.common.exception.WcsException;
import com.cayleywcs.common.support.Audits;
import com.cayleywcs.device.endpoint.DeviceEndpointService;
import com.cayleywcs.device.endpoint.entity.DeviceEndpointEntity;
import com.cayleywcs.device.endpoint.mapper.DeviceEndpointMapper;
import com.cayleywcs.system.CurrentUserProvider;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class DeviceEndpointServiceImpl implements DeviceEndpointService {

    private final DeviceEndpointMapper endpoints;
    private final JdbcTemplate jdbc;
    private final CurrentUserProvider users;

    public DeviceEndpointServiceImpl(DeviceEndpointMapper endpoints, JdbcTemplate jdbc, CurrentUserProvider users) {
        this.endpoints = endpoints;
        this.jdbc = jdbc;
        this.users = users;
    }

    @Override public List<DeviceEndpointEntity> list() {
        return endpoints.selectList(new QueryWrapper<DeviceEndpointEntity>()
                .eq("tenant_id", users.currentUser().tenantId()).eq("is_valid", true).orderByAsc("id"));
    }

    @Override @Transactional public DeviceEndpointEntity save(Save request) {
        Long tenant = users.currentUser().tenantId();
        String ref = normalizeRef(request.ref());
        String host = normalizeHost(request.host());
        int port = requirePort(request.port());
        if(request.timeoutMs()!=null) throw new WcsException(4223,"端点不设置超时，请在协议管理维护");
        DeviceEndpointEntity duplicate = endpoints.selectOne(new QueryWrapper<DeviceEndpointEntity>()
                .eq("tenant_id", tenant).eq("ref", ref).eq("is_valid", true).last("limit 1"));
        if (duplicate != null && !Objects.equals(duplicate.getId(), request.id())) {
            throw new WcsException(ErrorCode.CONFLICT, "端点引用已存在: " + ref);
        }
        DeviceEndpointEntity row;
        if (request.id() == null) {
            row = new DeviceEndpointEntity();
            Audits.fillCreate(row, users.currentUser());
            row.setTenant_id(tenant);
            row.setRef(ref);
        } else {
            row = required(request.id(), tenant);
            row.setRef(ref);
        }
        row.setHost(host);
        row.setPort(port);
        Audits.touch(row);
        if (request.id() == null) endpoints.insert(row);
        else endpoints.updateById(row);
        return row;
    }

    @Override @Transactional public boolean delete(Long id) {
        DeviceEndpointEntity row = required(id, users.currentUser().tenantId());
        Long used = jdbc.queryForObject("select count(*) from wcs_sensor_gateway"
                + " where endpoint_ref=? and tenant_id=? and is_valid=true", Long.class, row.getRef(), row.getTenant_id());
        if (used != null && used > 0) {
            throw new WcsException(ErrorCode.CONFLICT, "端点仍被采集网关引用，请先切换网关端点");
        }
        row.setIs_valid(false);
        Audits.touch(row);
        return endpoints.updateById(row) > 0;
    }

    @Override public ProbeResult test(Probe request) {
        String host = normalizeHost(request.host());
        int port = requirePort(request.port());
        if(request.timeoutMs()!=null || request.protocolId()==null)throw new WcsException(4223,"端点探测须选择执行协议，不单设超时");
        var result=jdbc.queryForList("select timeout_ms from wcs_protocol where id=? and tenant_id=? and is_valid=true and legacy_template=false and lifecycle_state<>'retired' and status='enabled'",Integer.class,request.protocolId(),users.currentUser().tenantId());
        if(result.size()!=1) throw new WcsException(404,"执行协议不存在或不可访问");
        int timeout=com.cayleywcs.adapter.ProtocolTimeout.resolve(result.getFirst(),null);
        long started = System.nanoTime();
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), timeout);
            return new ProbeResult(true, (System.nanoTime() - started) / 1_000_000, "TCP 可连通");
        } catch (Exception ex) {
            return new ProbeResult(false, (System.nanoTime() - started) / 1_000_000,
                    "TCP 不可达: " + (ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage()));
        }
    }

    private DeviceEndpointEntity required(Long id, Long tenant) {
        DeviceEndpointEntity row = endpoints.selectById(id);
        if (row == null || !Boolean.TRUE.equals(row.getIs_valid()) || !Objects.equals(row.getTenant_id(), tenant)) {
            throw new WcsException(ErrorCode.NOT_FOUND, "端点不存在或不可访问");
        }
        return row;
    }

    private static String normalizeRef(String value) {
        String ref = value == null || value.isBlank() ? "ep-" + UUID.randomUUID().toString().substring(0, 8) : value.trim();
        if (!ref.matches("[a-z][a-z0-9-]{0,47}")) {
            throw new WcsException(ErrorCode.BAD_REQUEST, "端点引用只能包含小写字母、数字和短横线");
        }
        return ref;
    }

    private static String normalizeHost(String value) {
        String host = value == null ? "" : value.trim();
        if (host.isEmpty() || host.length() > 128) {
            throw new WcsException(ErrorCode.BAD_REQUEST, "主机地址必填且不超过 128 字符");
        }
        return host;
    }

    private static int requirePort(Integer value) {
        if (value == null || value < 1 || value > 65535) {
            throw new WcsException(ErrorCode.BAD_REQUEST, "端口必须在 1–65535");
        }
        return value;
    }
}
