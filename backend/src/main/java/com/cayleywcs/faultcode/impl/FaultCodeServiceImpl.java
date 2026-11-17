package com.cayleywcs.faultcode.impl;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.cayleywcs.common.exception.WcsException;
import com.cayleywcs.common.support.*;
import com.cayleywcs.faultcode.*;
import com.cayleywcs.faultcode.entity.FaultCodeEntity;
import com.cayleywcs.faultcode.mapper.FaultCodeMapper;
import com.cayleywcs.system.CurrentUserProvider;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class FaultCodeServiceImpl implements FaultCodeService {
    @org.springframework.beans.factory.annotation.Autowired private ResourceLifecycleGuard lifecycle;
    @org.springframework.beans.factory.annotation.Autowired private com.cayleywcs.protocol.ProtocolService protocols;
    @org.springframework.beans.factory.annotation.Autowired private com.cayleywcs.application.ApplicationService applications;
    @org.springframework.beans.factory.annotation.Autowired private org.springframework.jdbc.core.JdbcTemplate jdbc;
    private final FaultCodeMapper mapper;
    private final FaultCodeResolver resolver;
    private final CurrentUserProvider users;
    public FaultCodeServiceImpl(FaultCodeMapper mapper,FaultCodeResolver resolver,CurrentUserProvider users) {
        this.mapper=mapper;this.resolver=resolver;this.users=users;
    }
    private QueryWrapper<FaultCodeEntity> scope() {
        return new QueryWrapper<FaultCodeEntity>().eq("is_valid",true).eq("tenant_id",users.currentUser().tenantId());
    }
    @Override public List<FaultCodeEntity> listByApplication(Long appId) {
        applications.getById(appId);
        return mapper.selectList(scope().eq("app_id",appId).orderByAsc("code"));
    }
    @Override public List<FaultCodeEntity> listByProtocol(Long protocolId) {
        var protocol=protocols.getById(protocolId);
        return protocol.getApp_id()!=null?listByApplication(protocol.getApp_id()):mapper.selectList(scope().eq("protocol_id",protocolId).isNull("app_id").orderByAsc("code"));
    }
    private FaultCodeEntity existing(Long id) {
        var row=mapper.selectOne(scope().eq("id",id));
        if(row==null)throw new WcsException(404,"故障码不存在或不可访问");
        return row;
    }
    private void prepare(FaultCodeEntity entity,Long excluding) {
        if(entity.getApp_id()==null && entity.getProtocol_id()!=null)entity.setApp_id(protocols.getById(entity.getProtocol_id()).getApp_id());
        if(entity.getApp_id()==null)throw new WcsException(4223,"请选择故障码所属应用");
        applications.getById(entity.getApp_id());
        jdbc.queryForObject("select id from wcs_application where id=? and tenant_id=? for update",Long.class,entity.getApp_id(),users.currentUser().tenantId());
        if(entity.getCode()==null || entity.getCode()<=0 || entity.getCode()>Integer.MAX_VALUE)throw new WcsException(4223,"设备故障码必须是正整数且不超过2147483647");
        if(entity.getLevel()==null || !Set.of("fatal","error","warn","info").contains(entity.getLevel()))throw new WcsException(4223,"故障级别无效");
        if(entity.getName()==null || entity.getName().isBlank() || entity.getName().length()>256)throw new WcsException(4223,"故障名称必填且不超过256个字符");
        if(entity.getMessage()==null)entity.setMessage("");
        if(entity.getSuggestion()==null)entity.setSuggestion("");
        if(entity.getSource_ref()==null)entity.setSource_ref("");
        if(entity.getMessage().length()>1024 || entity.getSuggestion().length()>2048 || entity.getSource_ref().length()>1024)throw new WcsException(4223,"故障说明、建议或来源过长");
        var query=scope().eq("app_id",entity.getApp_id()).eq("code",entity.getCode());
        if(excluding!=null)query.ne("id",excluding);
        if(mapper.selectCount(query)>0)throw new WcsException(409,"该应用已配置相同故障码");
    }
    @Override @Transactional public FaultCodeEntity create(FaultCodeEntity entity) {
        lifecycle.references();prepare(entity,null);entity.setId(null);
        entity.setProtocol_id(null);Audits.fillCreate(entity,users.currentUser());mapper.insert(entity);
        ResourceLifecycleGuard.afterCommit(resolver::invalidate);return entity;
    }
    @Override @Transactional public FaultCodeEntity update(FaultCodeEntity entity) {
        lifecycle.references();var old=existing(entity.getId());
        if(entity.getApp_id()==null)entity.setApp_id(old.getApp_id());
        if(!Objects.equals(old.getApp_id(),entity.getApp_id()))throw new WcsException(409,"故障码不能移动到其他应用");
        prepare(entity,entity.getId());entity.setProtocol_id(old.getProtocol_id());
        entity.setCreator(old.getCreator());entity.setCreate_time(old.getCreate_time());entity.setTenant_id(old.getTenant_id());entity.setIs_valid(true);Audits.touch(entity);
        mapper.updateById(entity);ResourceLifecycleGuard.afterCommit(resolver::invalidate);return mapper.selectById(entity.getId());
    }
    @Override @Transactional public boolean delete(Long id) {
        lifecycle.references();var row=existing(id);applications.getById(row.getApp_id());
        row.setIs_valid(false);Audits.touch(row);boolean ok=mapper.updateById(row)==1;
        ResourceLifecycleGuard.afterCommit(resolver::invalidate);return ok;
    }
}
