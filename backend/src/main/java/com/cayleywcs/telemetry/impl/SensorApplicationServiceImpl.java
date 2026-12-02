package com.cayleywcs.telemetry.impl;

import com.cayleywcs.application.ApplicationService;
import com.cayleywcs.application.entity.ApplicationEntity;
import com.cayleywcs.common.exception.WcsException;
import com.cayleywcs.protocol.ProtocolService;
import com.cayleywcs.protocol.entity.ProtocolEntity;
import com.cayleywcs.system.CurrentUserProvider;
import com.cayleywcs.telemetry.SensorApplicationService;
import com.cayleywcs.telemetry.entity.SensorGatewayEntity;
import com.cayleywcs.telemetry.mapper.SensorGatewayMapper;
import com.cayleywcs.telemetry.profile.SensorPointCatalog;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class SensorApplicationServiceImpl implements SensorApplicationService {
    @org.springframework.beans.factory.annotation.Autowired private com.cayleywcs.common.support.ResourceLifecycleGuard lifecycle;
    private final JdbcTemplate jdbc;
    private final SensorGatewayMapper gateways;
    private final ApplicationService applications;
    private final ProtocolService protocols;
    private final CurrentUserProvider users;
    public SensorApplicationServiceImpl(JdbcTemplate jdbc,SensorGatewayMapper gateways,ApplicationService applications,
            ProtocolService protocols,CurrentUserProvider users) {
        this.jdbc=jdbc;this.gateways=gateways;this.applications=applications;this.protocols=protocols;this.users=users;
    }
    @Override @Transactional public List<Link> provision(Long gatewayId) {
        if(lifecycle!=null) lifecycle.references();
        Long tenant=users.currentUser().tenantId();
        if(jdbc.queryForList("select id from wcs_sensor_gateway where id=? and tenant_id=? and is_valid=true for update",gatewayId,tenant).isEmpty())
            throw new WcsException(404,"采集网关不存在或不可访问");
        var source=Objects.requireNonNull(jdbc.getDataSource());
        var db=org.springframework.jdbc.datasource.DataSourceUtils.getConnection(source);
        try {
            long id=com.cayleywcs.telemetry.SharedGatewayProvisioner.provision(db,gatewayId,tenant);
            return List.of(new Link(id,gatewayId,"sensor_gateway",tenant));
        } catch(Exception ex) { throw new WcsException(4223,"创建共享网关应用失败："+ex.getMessage()); }
        finally {org.springframework.jdbc.datasource.DataSourceUtils.releaseConnection(db,source);}
    }
    @Override public Long sharedApplication(Long gatewayId) {
        return jdbc.queryForObject("select application_id from wcs_sensor_gateway where id=? and is_valid=true",Long.class,gatewayId);
    }
    @Override public Link find(Long appId,Long tenantId) {
        var rows=jdbc.query("select s.app_id,s.gateway_id,s.sensor_kind,s.tenant_id from wcs_sensor_application s join wcs_sensor_gateway g on g.id=s.gateway_id join wcs_application a on a.id=s.app_id where s.app_id=? and s.tenant_id=? and g.tenant_id=s.tenant_id and g.is_valid=true and a.tenant_id=s.tenant_id and a.is_valid=true and a.device_type=s.sensor_kind",
                (rs,row)->new Link(rs.getLong(1),rs.getLong(2),rs.getString(3),rs.getLong(4)),appId,tenantId);
        return rows.isEmpty()?null:rows.getFirst();
    }
    @Override public boolean hasApplications(Long gatewayId) { return jdbc.queryForObject("select count(*) from wcs_sensor_application where gateway_id=?",Long.class,gatewayId)>0; }
    @Override public Set<Integer> activeUnits(SensorGatewayEntity gateway) {
        Long shared=sharedApplication(gateway.getId());
        if(shared!=null) {
            Long active=jdbc.queryForObject("select count(*) from wcs_application a join wcs_sensor_application s on s.app_id=a.id and s.tenant_id=a.tenant_id where s.gateway_id=? and s.tenant_id=? and a.enabled=true and a.is_valid=true and a.desired_state='open' and a.configuration_state='active' and (a.merged_into_app_id is not null or exists(select 1 from wcs_collection_binding b join wcs_collection_binding_point p on p.binding_id=b.id where b.app_id=a.id and b.enabled=true))",Long.class,gateway.getId(),gateway.getTenant_id());
            return active>0?SensorPointCatalog.ALL_UNITS:Set.of();
        }
        if(!hasApplications(gateway.getId()))return Boolean.TRUE.equals(gateway.getEnabled())?SensorPointCatalog.ALL_UNITS:Set.of();
        var kinds=jdbc.queryForList("select s.sensor_kind from wcs_sensor_application s join wcs_application a on a.id=s.app_id where s.gateway_id=? and s.tenant_id=? and a.tenant_id=s.tenant_id and a.is_valid=true and a.enabled=true and a.desired_state='open' and a.configuration_state='active' and a.device_type=s.sensor_kind and (a.collection_configured=false or exists(select 1 from wcs_collection_binding b join wcs_collection_binding_point p on p.binding_id=b.id where b.app_id=a.id and b.enabled=true))",String.class,gateway.getId(),gateway.getTenant_id());
        Set<Integer> units=new HashSet<>();for(String kind:kinds)units.add(SensorPointCatalog.UNITS.get(kind));return Set.copyOf(units);
    }
}
