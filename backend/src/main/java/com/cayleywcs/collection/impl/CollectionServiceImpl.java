package com.cayleywcs.collection.impl;

import static com.cayleywcs.program.ProgramJson.*;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.cayleywcs.adapter.*;
import com.cayleywcs.application.ApplicationService;
import com.cayleywcs.application.entity.ApplicationEntity;
import com.cayleywcs.collection.CollectionService;
import com.cayleywcs.common.exception.WcsException;
import com.cayleywcs.common.support.ResourceLifecycleGuard;
import com.cayleywcs.connection.*;
import com.cayleywcs.protocol.contract.ProtocolContractService;
import com.cayleywcs.protocol.entity.*;
import com.cayleywcs.protocol.mapper.ProtocolMapper;
import com.cayleywcs.system.CurrentUserProvider;
import java.util.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class CollectionServiceImpl implements CollectionService {
    private final ApplicationService apps;
    private final ProtocolMapper protocols;
    private final ProtocolContractService contracts;
    private final ProtocolAdapterFactory factory;
    private final CurrentUserProvider users;
    private final JdbcTemplate jdbc;
    private final ResourceLifecycleGuard lifecycle;
    private final DeviceExecutionCoordinator coordinator;
    private final TransactionTemplate transaction;
    @Autowired @Lazy private ConnectionManager connections;
    @Autowired @Lazy private com.cayleywcs.telemetry.polling.SensorPollingService sensorPolling;
    @Autowired private com.cayleywcs.protocol.mapper.ProtocolPointMapper pointMapper;
    public CollectionServiceImpl(ApplicationService apps,ProtocolMapper protocols,ProtocolContractService contracts,ProtocolAdapterFactory factory,
            CurrentUserProvider users,JdbcTemplate jdbc,ResourceLifecycleGuard lifecycle,DeviceExecutionCoordinator coordinator,org.springframework.transaction.PlatformTransactionManager manager) {
        this.apps=apps;this.protocols=protocols;this.contracts=contracts;this.factory=factory;this.users=users;this.jdbc=jdbc;
        this.lifecycle=lifecycle;this.coordinator=coordinator;this.transaction=new TransactionTemplate(manager);
    }
    private void operator(){if(!"admin".equals(users.currentUser().userRole()))throw new WcsException(403,"仅管理员可维护应用采集配置");}
    private List<ProtocolEntity> owned(ApplicationEntity app){return protocols.selectList(new QueryWrapper<ProtocolEntity>().eq("app_id",app.getId()).eq("tenant_id",app.getTenant_id()).eq("is_valid",true).eq("superseded",false).orderByAsc("id"));}
    private ProtocolAdapter applicationAdapter(ApplicationEntity app){return factory.create(definition(app,protocols.selectById(app.getProtocol_id())));}
    private AdapterContext definition(ApplicationEntity app,ProtocolEntity protocol) {
        if(protocol==null || !Objects.equals(protocol.getApp_id(),app.getId()) || !Objects.equals(protocol.getTenant_id(),app.getTenant_id()) || !Boolean.TRUE.equals(protocol.getIs_valid()) || Boolean.TRUE.equals(protocol.getSuperseded()))throw new WcsException(4223,"采集协议不属于当前应用");
        if(!"enabled".equals(protocol.getStatus()) || protocol.getPublished_revision_id()==null)throw new WcsException(4223,"采集协议未启用或点位尚未就绪");
        var snapshot=contracts.resolveRevision(protocol.getPublished_revision_id(),app.getDevice_type());
        return new AdapterContext(app,protocol,snapshot.points());
    }
    @Override public long epoch(long appId){return jdbc.queryForObject("select collection_epoch from wcs_application where id=?",Long.class,appId);}
    private List<Map<String,Object>> bindings(ApplicationEntity app) {
        var rows=jdbc.queryForList("select * from wcs_collection_binding where app_id=? and tenant_id=? order by sort,id",app.getId(),app.getTenant_id());
        for(var row:rows)row.put("pointIds",jdbc.queryForList("select point_id from wcs_collection_binding_point where binding_id=? order by point_id",Long.class,row.get("id")));
        return rows;
    }
    @Override public void ensureDefaults(ApplicationEntity app) {
        transaction.executeWithoutResult(status->{
            lifecycle.references();
            boolean configured=jdbc.queryForObject("select collection_configured from wcs_application where id=? for update",Boolean.class,app.getId());
            if(configured)return;
            int order=0;
            ProtocolAdapter adapter=null;
            if("downstream".equals(app.getDirection()) && app.getProtocol_id()!=null) {
                try {adapter=applicationAdapter(app);}catch(WcsException ex){/* Incomplete applications stay uncollected until explicitly configured. */}
            }
            for(var p:adapter==null?List.<ProtocolEntity>of():owned(app)) {
                boolean independent="seer_agv".equals(app.getAdapter_type());
                if(!independent && !Objects.equals(app.getProtocol_id(),p.getId()))continue;
                AdapterContext def;
                try {def=definition(app,p);}catch(WcsException ex){continue;}
                var capability=adapter.collectionCapability(def);
                if(!capability.supported())continue;
                var points=capability.points();
                if(independent)points=points.stream().filter(com.cayleywcs.adapter.seer.SeerFunctionCatalog::monitorField).toList();
                if(points.isEmpty())continue;
                long interval=com.cayleywcs.telemetry.profile.SensorPointCatalog.isSensor(app.getDevice_type())?2000:Math.max(500,app.getHeartbeat_interval_ms()==null?5000:app.getHeartbeat_interval_ms());
                long id=jdbc.queryForObject("insert into wcs_collection_binding(tenant_id,app_id,protocol_id,acquisition_mode,interval_ms,sort) values(?,?,?,?,?,?) returning id",Long.class,app.getTenant_id(),app.getId(),p.getId(),capability.modes().getFirst(),interval,order++);
                for(var point:points)jdbc.update("insert into wcs_collection_binding_point(binding_id,point_id) values(?,?)",id,point.getId());
            }
            jdbc.update("update wcs_application set collection_configured=true,collection_epoch=collection_epoch+1 where id=?",app.getId());
        });
    }
    @Override public Map<String,Object> configuration(long appId) {
        operator();var app=apps.getById(appId);ensureDefaults(app);var definitions=new ArrayList<Map<String,Object>>();
        for(var p:owned(app)) {
            var row=new LinkedHashMap<String,Object>();row.put("id",p.getId());row.put("name",p.getProtocol_name());row.put("code",p.getProtocol_code());row.put("type",p.getProtocol_type());
            try {
                var def=definition(app,p);var capability=applicationAdapter(app).collectionCapability(def);
                row.put("collectable",capability.supported());row.put("reason",capability.reason());row.put("modes",capability.modes());row.put("faults",capability.faults());row.put("minIntervalMs",com.cayleywcs.telemetry.profile.SensorPointCatalog.isSensor(app.getDevice_type())?2000:500);row.put("points",def.points());
            }catch(WcsException ex){row.put("collectable",false);row.put("reason",ex.getMessage());row.put("modes",List.of());row.put("points",pointMapper.selectList(new QueryWrapper<ProtocolPointEntity>().eq("protocol_id",p.getId()).eq("is_valid",true).orderByAsc("sort","id")));}
            definitions.add(row);
        }
        var points=statePoints(app);
        return Map.of("appId",appId,"appName",app.getApp_name(),"epoch",epoch(appId),"bindings",bindings(app),"protocols",definitions,"displayPointIds",displayIds(app,points));
    }
    private List<Long> displayIds(ApplicationEntity app,List<Map<String,Object>> points) {
        var rows=jdbc.queryForList("select fields from wcs_dashboard_point_selection where tenant_id=? and user_id=? and app_id=?",app.getTenant_id(),users.currentUser().userId(),app.getId());
        Set<String> fields;
        if(rows.isEmpty())fields=new LinkedHashSet<>(List.of("vibration","noise","infrared_temperature","loc_current_station","nav_task_status","speed_vx","speed_vy","speed_w","nav_target_id","nav_target_dist","loc_confidence","PLC_Heart","status_Mode","status_Task","status_ErrorCode","status_CurrentColumnNum","status_CurrentFloorNum","status_Speed_Walk","status_Speed_Lift"));
        else fields=new LinkedHashSet<>(((List<?>)parse(text(rows.getFirst(),"fields"))).stream().map(String::valueOf).toList());
        var ordered=new LinkedHashSet<Long>();
        for(String field:fields)points.stream().filter(p->Boolean.TRUE.equals(p.get("collected")) && (field.equals(p.get("field")) || field.equals(p.get("key"))))
                .findFirst().ifPresent(p->ordered.add(number(p.get("pointId"))));
        var selected=new ArrayList<>(ordered);
        if(rows.isEmpty() && selected.isEmpty())return points.stream().filter(p->Boolean.TRUE.equals(p.get("collected")) && "business".equals(p.get("scope"))).map(p->number(p.get("pointId"))).limit(8).toList();
        return selected;
    }
    @Override public Map<String,Object> save(Map<String,Object> request) {
        operator();long appId=number(request.get("appId"));var app=apps.getById(appId);
        coordinator.exclusive(appId,()->transaction.execute(status->{
            lifecycle.references();jdbc.queryForObject("select id from wcs_application where id=? and tenant_id=? for update",Long.class,appId,app.getTenant_id());
            if(number(request.get("epoch"))!=epoch(appId))throw new WcsException(409,"采集配置已被修改，请刷新后重试");
            var sources=nodes(request.get("bindings"));if(sources.size()>64)throw new WcsException(4223,"单应用最多配置64个采集协议");
            if(!sources.isEmpty() && !"downstream".equals(app.getDirection()))throw new WcsException(4223,"上位应用不参与设备状态采集");
            var chosen=new HashSet<Long>();var collected=new HashSet<Long>();
            for(var source:sources) {
                long protocol=number(source.get("protocol_id"));if(!chosen.add(protocol))throw new WcsException(4223,"同一协议不能重复配置采集");
                var def=definition(app,protocols.selectById(protocol));var adapter=applicationAdapter(app);var capability=adapter.collectionCapability(def);
                if(!capability.supported())throw new WcsException(4223,capability.reason());
                String operation=text(source,"operation_key"),mode=text(source,"acquisition_mode");long interval=number(source.get("interval_ms"));
                if(!"read".equals(operation) || !capability.modes().contains(mode) || interval<500 || interval>3600000)throw new WcsException(4223,"采集操作、方式或周期无效");
                var ids=ids(source.get("pointIds"));var available=capability.points().stream().map(ProtocolPointEntity::getId).collect(java.util.stream.Collectors.toSet());
                if(!available.containsAll(ids))throw new WcsException(4223,"采集点位不属于所选协议的可读点位");
                if(Boolean.TRUE.equals(source.get("enabled"))) {
                    adapter.planCollection(new AdapterContext(app,def.protocol(),def.points().stream().filter(p->ids.contains(p.getId())).toList()),0,operation,mode,interval);
                    collected.addAll(ids);
                }
            }
            var display=ids(request.get("displayPointIds"));if(!collected.containsAll(display))throw new WcsException(4223,"看板展示只能选择已启用采集的点位");
            jdbc.update("delete from wcs_collection_binding where app_id=? and tenant_id=?",appId,app.getTenant_id());int sort=0;
            for(var source:sources) {
                long id=jdbc.queryForObject("insert into wcs_collection_binding(tenant_id,app_id,protocol_id,operation_key,acquisition_mode,interval_ms,enabled,sort) values(?,?,?,?,?,?,?,?) returning id",Long.class,app.getTenant_id(),appId,number(source.get("protocol_id")),text(source,"operation_key"),text(source,"acquisition_mode"),number(source.get("interval_ms")),Boolean.TRUE.equals(source.get("enabled")),sort++);
                for(long point:ids(source.get("pointIds")))jdbc.update("insert into wcs_collection_binding_point(binding_id,point_id) values(?,?)",id,point);
            }
            String fields=encode(display.stream().map(CollectionContract::key).toList());
            jdbc.update("insert into wcs_dashboard_point_selection(tenant_id,user_id,app_id,fields) values(?,?,?,?) on conflict(tenant_id,user_id,app_id) do update set fields=excluded.fields",app.getTenant_id(),users.currentUser().userId(),appId,fields);
            jdbc.update("update wcs_application set collection_configured=true,collection_epoch=collection_epoch+1 where id=?",appId);
            ResourceLifecycleGuard.afterCommit(()->{connections.reloadCollection(appId);sensorPolling.reconcile();});return null;
        }));
        return configuration(appId);
    }
    private static Set<Long> ids(Object raw) {
        if(!(raw instanceof List<?> list) || list.size()>2048)throw new WcsException(4223,"点位选择格式无效或超过2048项");
        var result=new LinkedHashSet<Long>();for(Object value:list)if(!result.add(number(value)))throw new WcsException(4223,"点位选择存在重复项");return result;
    }
    @Override public void validateBindings(ApplicationEntity app) {
        var sources=bindings(app);
        if(sources.isEmpty())return;
        try {
            var adapter=applicationAdapter(app);
            if(!"downstream".equals(app.getDirection()))throw new WcsException(4223,"上位应用不支持设备状态采集");
            for(var row:sources) {
                var def=definition(app,protocols.selectById(number(row.get("protocol_id"))));var selected=ids(row.get("pointIds"));
                var points=def.points().stream().filter(p->selected.contains(p.getId())).toList();
                if(points.size()!=selected.size())throw new WcsException(4223,"已选择的采集点位缺失");
                if(!adapter.collectionCapability(def).supported() || points.stream().anyMatch(p->!"response".equals(p.getDirection())))throw new WcsException(4223,"采集协议或点位不再支持只读采集");
                if(Boolean.TRUE.equals(row.get("enabled")))adapter.planCollection(new AdapterContext(app,def.protocol(),points),number(row.get("id")),text(row,"operation_key"),text(row,"acquisition_mode"),number(row.get("interval_ms")));
            }
        }catch(WcsException ex){throw new WcsException(409,"变更会使已有采集配置失效，请先调整采集配置："+ex.getMessage());}
    }
    @Override public CollectionContract.Plan plan(ApplicationEntity app,ProtocolAdapter adapter) {
        ensureDefaults(app);var result=new ArrayList<CollectionContract.Operation>();
        for(var row:bindings(app))if(Boolean.TRUE.equals(row.get("enabled"))) {
            var def=definition(app,protocols.selectById(number(row.get("protocol_id"))));var selected=ids(row.get("pointIds"));
            result.add(adapter.planCollection(new AdapterContext(app,def.protocol(),def.points().stream().filter(p->selected.contains(p.getId())).toList()),number(row.get("id")),text(row,"operation_key"),text(row,"acquisition_mode"),number(row.get("interval_ms"))));
        }
        return new CollectionContract.Plan(epoch(app.getId()),result);
    }
    @Override public List<Map<String,Object>> statePoints(ApplicationEntity app) {
        var active=new HashSet<Long>();var intervals=new HashMap<Long,Long>();
        for(var row:bindings(app))if(Boolean.TRUE.equals(row.get("enabled")))for(long id:ids(row.get("pointIds"))){active.add(id);intervals.put(id,number(row.get("interval_ms")));}
        var result=new ArrayList<Map<String,Object>>();
        var ordered=new ArrayList<>(owned(app));
        ordered.sort(Comparator.<ProtocolEntity>comparingInt(p->Objects.equals(p.getId(),app.getProtocol_id())?0:1).thenComparing(ProtocolEntity::getId));
        for(var protocol:ordered) {
            if(protocol.getPublished_revision_id()==null)continue;
            List<ProtocolPointEntity> points;
            try {points=contracts.resolveRevision(protocol.getPublished_revision_id(),app.getDevice_type()).points();}
            catch(WcsException ex) {
                boolean selected=jdbc.queryForObject("select count(*) from wcs_collection_binding where app_id=? and protocol_id=? and enabled=true",Long.class,app.getId(),protocol.getId())>0;
                if(selected)throw ex;
                continue;
            }
            for(var point:points) {
                var row=new LinkedHashMap<String,Object>();row.put("pointId",point.getId());row.put("protocolId",protocol.getId());row.put("protocolName",protocol.getProtocol_name());
                row.put("key",CollectionContract.key(point.getId()));row.put("field",point.getField_name());row.put("scope",point.getPoint_scope());row.put("definition",point);row.put("collected",active.contains(point.getId()));row.put("intervalMs",intervals.getOrDefault(point.getId(),0L));result.add(row);
            }
        }
        return result;
    }
}
