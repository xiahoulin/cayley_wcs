package com.cayleywcs.application;

import com.cayleywcs.adapter.ApplicationAdapterCatalog;
import com.cayleywcs.application.entity.ApplicationEntity;
import com.cayleywcs.binding.mapper.AppBindingMapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.cayleywcs.application.mapper.ApplicationMapper;
import com.cayleywcs.common.exception.ErrorCode;
import com.cayleywcs.common.exception.WcsException;
import com.cayleywcs.connection.ConnectionManager;
import com.cayleywcs.connection.DeviceExecutionCoordinator;
import com.cayleywcs.protocol.contract.ProtocolContractService;
import com.cayleywcs.task.TaskStatus;
import java.util.Objects;
import java.util.function.Supplier;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class ApplicationConfigurationService {
    private final DeviceExecutionCoordinator coordinator;
    private final ConnectionManager connections;
    private final JdbcTemplate jdbc;
    private final ProtocolContractService contracts;
    private final AppBindingMapper bindings;
    private final ApplicationMapper apps;
    private final TransactionTemplate transaction;
    @org.springframework.beans.factory.annotation.Autowired private com.cayleywcs.common.support.ResourceLifecycleGuard lifecycle;
    @org.springframework.beans.factory.annotation.Autowired private com.cayleywcs.protocol.mapper.ProtocolMapper protocols;
    @org.springframework.beans.factory.annotation.Autowired private com.cayleywcs.program.ProgramReferenceGuard programReferences;
    @org.springframework.beans.factory.annotation.Autowired @Lazy private com.cayleywcs.collection.CollectionService collections;

    public ApplicationConfigurationService(DeviceExecutionCoordinator coordinator,@Lazy ConnectionManager connections,
            JdbcTemplate jdbc,ProtocolContractService contracts,AppBindingMapper bindings,ApplicationMapper apps,
            PlatformTransactionManager manager) {
        this.coordinator=coordinator; this.connections=connections; this.jdbc=jdbc; this.contracts=contracts;
        this.bindings=bindings; this.apps=apps; transaction=new TransactionTemplate(manager);
    }

    public <T> T update(Long appId,Supplier<T> update) {
        return coordinator.exclusive(appId,()->transaction.execute(status->{ lifecycle.references(); return update.get(); }));
    }

    public void reopenAfterCommit(Long appId) {
        jdbc.update("update wcs_application set desired_state='open' where id=?",appId);
        com.cayleywcs.common.support.ResourceLifecycleGuard.afterCommit(()->{
            try {connections.open(appId);}
            catch(RuntimeException ex) {org.slf4j.LoggerFactory.getLogger(getClass()).warn("应用配置已保存，重连尚未成功 appId={}: {}",appId,ex.getMessage());}
        });
    }

    public void prepareChange(ApplicationEntity old,ApplicationEntity next) {
        for(var link:jdbc.queryForList("select gateway_id,sensor_kind from wcs_sensor_application where app_id=?",old.getId())) {
            var params=next.getConn_params();
            if(!Objects.equals(link.get("sensor_kind"),next.getDevice_type()) || params==null
                    || !String.valueOf(link.get("gateway_id")).equals(String.valueOf(params.get("gatewayId")))
                    || !Objects.equals(link.get("sensor_kind"),params.get("sensorKind")))
                throw new WcsException(ErrorCode.CONFLICT,"传感器应用的网关与类型关联不可修改，请使用采集档案管理");
        }
        if(next.getProtocol_id()==null && old.getProtocol_id()==null) return;
        var protocol=protocols.selectById(next.getProtocol_id());
        if(protocol==null || !Objects.equals(protocol.getApp_id(),old.getId()) || !Objects.equals(protocol.getTenant_id(),old.getTenant_id()))
            throw new WcsException(ErrorCode.CONFLICT,"请选择本应用下的协议（所属应用不匹配）");
        // The protocol is the user's selection. Snapshot IDs are maintained internally.
        next.setProtocol_revision_id(protocol.getPublished_revision_id());
        var revision=contracts.resolve(next);
        next.setProtocol_revision_id(revision.id());
        boolean changed=!Objects.equals(old.getProtocol_id(),next.getProtocol_id())
                || !Objects.equals(old.getProtocol_revision_id(),next.getProtocol_revision_id())
                || !Objects.equals(old.getDevice_type(),next.getDevice_type())
                || !Objects.equals(old.getAdapter_type(),next.getAdapter_type())
                || !Objects.equals(old.getConn_params(),next.getConn_params());
        if (!changed) return;
        assertIdle(old);
        collections.validateBindings(next);
        refreshBindings(old,next);
        jdbc.update("update wcs_application set configuration_state='switching',configuration_epoch=configuration_epoch+1 where id=?",old.getId());
        if (connections.isOpen(old.getId())) connections.close(old.getId());
        jdbc.update("update wcs_application set configuration_state='active' where id=?",old.getId());
        next.setConfiguration_epoch(old.getConfiguration_epoch()==null?1:old.getConfiguration_epoch()+1);
    }

    private void refreshBindings(ApplicationEntity old,ApplicationEntity next) {
        var rows=bindings.selectList(new QueryWrapper<com.cayleywcs.binding.entity.AppBindingEntity>()
                .eq("\"is_valid\"",true).eq("\"enabled\"",true)
                .and(q->q.eq("\"upstream_app_id\"",old.getId()).or().eq("\"downstream_app_id\"",old.getId())));
        for (var row:rows) {
            // 尚未核对的旧绑定没有授权效力；选定双方版本之后由管理端显式重新授权。
            if (row.getContract_fingerprint()==null || row.getUpstream_revision_id()==null || row.getDownstream_revision_id()==null) continue;
            ApplicationEntity up=Objects.equals(row.getUpstream_app_id(),old.getId())?next:apps.selectById(row.getUpstream_app_id());
            ApplicationEntity down=Objects.equals(row.getDownstream_app_id(),old.getId())?next:apps.selectById(row.getDownstream_app_id());
            var match=contracts.requireMatch(up,down);
            row.setUpstream_revision_id(match.upstreamSnapshotId()); row.setDownstream_revision_id(match.downstreamSnapshotId());
            row.setContract_fingerprint(match.fingerprint());
            if (bindings.updateById(row)!=1) throw new WcsException(ErrorCode.CONFLICT,"绑定同时被修改，切换已取消");
        }
    }

    /** Called inside update(appId, ...) after a complete definition has been snapshotted. */
    public void useCurrentProtocol(com.cayleywcs.protocol.entity.ProtocolEntity protocol) {
        var old=apps.selectById(protocol.getApp_id());
        boolean main=Objects.equals(old.getProtocol_id(),protocol.getId())
                || old.getProtocol_id()==null && !java.util.Set.of("seer_agv","robot_manager").contains(old.getAdapter_type());
        boolean function=jdbc.queryForObject("select count(*) from wcs_seer_function_binding where app_id=? and protocol_id=? and tenant_id=?",Long.class,old.getId(),protocol.getId(),old.getTenant_id())>0;
        function=function || "robot_manager".equals(old.getAdapter_type()) && old.getProtocol_id()!=null;
        boolean collection=jdbc.queryForObject("select count(*) from wcs_collection_binding where app_id=? and protocol_id=? and tenant_id=?",Long.class,old.getId(),protocol.getId(),old.getTenant_id())>0;
        if(!main && !function && !collection) return;
        assertIdle(old);
        var next=apps.selectById(old.getId());
        if(main) {next.setProtocol_id(protocol.getId());next.setProtocol_revision_id(protocol.getPublished_revision_id());}
        if (main && ApplicationAdapterCatalog.usesH5u(next)) {
            var revision = contracts.resolveRevision(protocol.getPublished_revision_id(), "stacker");
            ApplicationAdapterCatalog.validateContract(next, revision.protocolType(), revision.points());
        }
        collections.validateBindings(next);
        if(Boolean.TRUE.equals(old.getEnabled()) && "enabled".equals(protocol.getStatus()))refreshBindings(old,next);
        if(function)jdbc.update("update wcs_seer_function_binding set revision_id=? where app_id=? and protocol_id=? and tenant_id=?",protocol.getPublished_revision_id(),old.getId(),protocol.getId(),old.getTenant_id());
        if(main)jdbc.update("update wcs_application set protocol_id=?,protocol_revision_id=?,configuration_state='active' where id=?",protocol.getId(),protocol.getPublished_revision_id(),old.getId());
        jdbc.update("update wcs_application set configuration_epoch=configuration_epoch+1 where id=?",old.getId());
        boolean reconnect=connections.isOpen(old.getId()) || "open".equals(old.getDesired_state());
        if(connections.isOpen(old.getId()))connections.close(old.getId());
        if(reconnect)reopenAfterCommit(old.getId());
    }

    @org.springframework.beans.factory.annotation.Autowired private com.cayleywcs.program.ProgramApplicationLease programLeases;

    public void assertIdle(ApplicationEntity app) {
        programReferences.assertNoActiveRun(app.getId());
        assertDispatchAllowed(app);
    }

    /** Commands may execute inside their owning program; configuration changes may not. */
    public void assertDispatchAllowed(ApplicationEntity app) {
        programLeases.assertAvailable(app.getId());
        if(jdbc.queryForObject("select count(*) from wcs_agv_navigation_command where app_id=? and status in ('sending','accepted','unknown') and acknowledged_at is null",Long.class,app.getId())>0)
            throw new WcsException(ErrorCode.CONFLICT,"存在待核对的 AGV 导航指令，请确认车辆状态后解除下发锁定");
        Long active=jdbc.queryForObject("select count(*) from wcs_task where (app_id=? or caller_app_id=?) and is_valid=true and status not in ('completed','failed','cancelled')",Long.class,app.getId(),app.getId());
        Long leases=jdbc.queryForObject("select count(*) from wcs_device_task_number_lease where app_id=?",Long.class,app.getId());
        if (active>0 || leases>0) throw new WcsException(ErrorCode.CONFLICT,"设备存在活动任务或未清理设备任务号，禁止切换配置");
        if ("agv".equals(app.getDevice_type()) || com.cayleywcs.telemetry.profile.SensorPointCatalog.isSensor(app.getDevice_type())) return;
        if (connections.isOpen(app.getId())) {
            var snapshot=connections.snapshot(app.getId());
            if (!"RUNNING".equals(snapshot.state())) throw new WcsException(ErrorCode.CONFLICT,"设备状态无法确认，禁止切换");
            if (!"auto_door".equals(app.getDevice_type())) {
                Object state=connections.readPoint(app.getId(),"status_Task");
                if (!(state instanceof Number n) || n.longValue()!=0) throw new WcsException(ErrorCode.CONFLICT,"设备尚未空闲");
            } else {
                Object state=connections.readPoint(app.getId(),"status_DoorState");
                if (!(state instanceof Number n) || (n.longValue()!=0 && n.longValue()!=1)) throw new WcsException(ErrorCode.CONFLICT,"自动门仍在动作");
            }
        } else if ("open".equals(app.getDesired_state())) {
            throw new WcsException(ErrorCode.CONFLICT,"设备连接未恢复，不能确认物理空闲");
        }
    }

}
