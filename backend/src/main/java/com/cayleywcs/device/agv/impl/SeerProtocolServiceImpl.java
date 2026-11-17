package com.cayleywcs.device.agv.impl;

import com.cayleywcs.adapter.seer.SeerFunctionCatalog;
import com.cayleywcs.application.entity.ApplicationEntity;
import com.cayleywcs.common.exception.WcsException;
import com.cayleywcs.device.agv.SeerProtocolService;
import com.cayleywcs.protocol.ProtocolService;
import com.cayleywcs.protocol.contract.ProtocolContractService;
import com.cayleywcs.protocol.contract.ProtocolContractService.Snapshot;
import com.cayleywcs.protocol.entity.ProtocolEntity;
import com.cayleywcs.protocol.entity.ProtocolPointEntity;
import com.cayleywcs.protocol.mapper.ProtocolMapper;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class SeerProtocolServiceImpl implements SeerProtocolService {
    private final ProtocolService protocols;
    private final ProtocolMapper mapper;
    private final ProtocolContractService contracts;
    private final JdbcTemplate jdbc;
    public SeerProtocolServiceImpl(ProtocolService protocols,ProtocolMapper mapper,ProtocolContractService contracts,JdbcTemplate jdbc){this.protocols=protocols;this.mapper=mapper;this.contracts=contracts;this.jdbc=jdbc;}
    @Override @Transactional public Snapshot initialize(ApplicationEntity app) {
        if(!"seer_agv".equals(app.getAdapter_type()) || !"agv".equals(app.getDevice_type()))throw new WcsException(4223,"不是仙工AGV应用");
        if(independent(app)) {
            if(jdbc.queryForObject("select count(*) from wcs_seer_function_binding where app_id=? and api=1050",Long.class,app.getId())==0)createFunction(app,1050);
            return binding(app,1020);
        }
        com.cayleywcs.faultcode.SeerFaultCatalog.seed(jdbc,app.getId(),app.getTenant_id());
        for(int api:SeerFunctionCatalog.APIS)createFunction(app,api);
        return binding(app,1020);
    }
    private void createFunction(ApplicationEntity app,int api) {
            var p=new ProtocolEntity();p.setApp_id(app.getId());p.setProtocol_code("SEER_"+app.getId()+"_"+api);
            p.setProtocol_name(app.getApp_name()+" · "+SeerFunctionCatalog.name(api)+" ("+api+")");p.setProtocol_type("tcp");p.setStatus("enabled");p.setFunction_api(api);p.setSuperseded(false);
            p.setData_format(Map.of());p.setTransport_template(Map.of());p=protocols.create(p);
            for(var point:SeerFunctionCatalog.points(p.getId(),api))protocols.createPoint(point);
            p=protocols.getById(p.getId());p=protocols.publish(p.getId(),p.getRow_version());
            jdbc.update("insert into wcs_seer_function_binding(app_id,api,protocol_id,revision_id,tenant_id) values(?,?,?,?,?)",app.getId(),api,p.getId(),p.getPublished_revision_id(),app.getTenant_id());
    }
    @Override public Snapshot selected(ApplicationEntity app,long revisionId) {
        var revision=contracts.resolveRevision(revisionId,"agv");var p=mapper.selectById(revision.protocolId());
        if(p==null || !Boolean.TRUE.equals(p.getIs_valid()) || Boolean.TRUE.equals(p.getSuperseded()) || !Objects.equals(p.getApp_id(),app.getId())
                || !Objects.equals(p.getTenant_id(),app.getTenant_id()) || !"published".equals(p.getLifecycle_state()) || !"enabled".equals(p.getStatus())
                || !"tcp".equals(revision.protocolType()) || SeerFunctionCatalog.api(revision.points())==0)
            throw new WcsException(4223,"请选择该应用下已发布且启用的独立仙工协议");
        return revision;
    }
    @Override public Snapshot binding(ApplicationEntity app,int api) {
        var rows=jdbc.queryForList("select revision_id from wcs_seer_function_binding where app_id=? and api=? and tenant_id=?",app.getId(),api,app.getTenant_id());
        if(rows.isEmpty())throw new WcsException(4223,"应用缺少独立仙工协议: "+api);
        var revision=selected(app,((Number)rows.getFirst().get("revision_id")).longValue());
        if(SeerFunctionCatalog.api(revision.points())!=api)throw new WcsException(4223,"仙工功能绑定与协议不匹配");return revision;
    }
    @Override public boolean independent(ApplicationEntity app){return "seer_agv".equals(app.getAdapter_type()) && jdbc.queryForObject("select count(*) from wcs_seer_function_binding where app_id=? and tenant_id=?",Integer.class,app.getId(),app.getTenant_id())>0;}
    @Override public boolean navigationEnabled(ApplicationEntity app){try{return SeerFunctionCatalog.api(binding(app,3051).points())==3051;}catch(WcsException e){return false;}}
    @Override public void enableNavigation(ApplicationEntity app) {
        initialize(app);
        jdbc.update("update wcs_protocol set status='enabled' where id in (select protocol_id from wcs_seer_function_binding where app_id=? and tenant_id=? and api=3051)",app.getId(),app.getTenant_id());
    }
    @Override public List<ProtocolPointEntity> monitorPoints(ApplicationEntity app) {
        var result=new ArrayList<ProtocolPointEntity>();
        for(int api:SeerFunctionCatalog.QUERIES)binding(app,api).points().stream().filter(SeerFunctionCatalog::monitorField).forEach(result::add);
        return result;
    }
}
