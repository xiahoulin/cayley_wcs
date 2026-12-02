package com.cayleywcs.adapter.rm;

import com.cayleywcs.application.entity.ApplicationEntity;
import com.cayleywcs.application.mapper.ApplicationMapper;
import com.cayleywcs.protocol.ProtocolService;
import com.cayleywcs.protocol.entity.ProtocolEntity;
import com.cayleywcs.protocol.contract.ProtocolContractService;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.jdbc.core.JdbcTemplate;

@Service
public class RmProtocolService {
    private final ProtocolService protocols;private final ApplicationMapper apps;private final ProtocolContractService contracts;private final JdbcTemplate jdbc;
    public RmProtocolService(ProtocolService protocols,ApplicationMapper apps,ProtocolContractService contracts,JdbcTemplate jdbc){this.protocols=protocols;this.apps=apps;this.contracts=contracts;this.jdbc=jdbc;}
    public void initialize(ApplicationEntity app){ProtocolEntity primary=null;for(String op:List.of("navigate","lift","collect")){var p=new ProtocolEntity();p.setApp_id(app.getId());p.setProtocol_code("RM_"+app.getId()+"_"+op.toUpperCase(Locale.ROOT));p.setProtocol_name(app.getApp_name()+" · "+switch(op){case "navigate"->"导航并等待到位";case "lift"->"顶升并等待到位";default->"设备状态采集";});p.setProtocol_type("tcp");p.setStatus("enabled");p.setSuperseded(false);p.setData_format(Map.of());p.setTransport_template(Map.of());p=protocols.create(p);for(var point:RmProtocolCatalog.points(p.getId(),op))protocols.createPoint(point);p=protocols.getById(p.getId());p=protocols.publish(p.getId(),p.getRow_version());if(op.equals("collect"))primary=p;}app.setProtocol_id(primary.getId());app.setProtocol_revision_id(primary.getPublished_revision_id());app.setConfiguration_state("active");apps.updateById(app);jdbc.update("update wcs_application set configuration_state='active',configuration_epoch=configuration_epoch+1 where id=?",app.getId());app.setConfiguration_epoch(app.getConfiguration_epoch()+1);com.cayleywcs.faultcode.SeerFaultCatalog.seed(jdbc,app.getId(),app.getTenant_id());}
}
