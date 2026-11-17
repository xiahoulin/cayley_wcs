package com.cayleywcs.telemetry;

import com.cayleywcs.protocol.contract.PointContractValidator;
import com.cayleywcs.protocol.contract.impl.ProtocolContractServiceImpl;
import com.cayleywcs.telemetry.profile.SharedGatewayPoints;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.*;
import java.util.*;

/** Additive merge: original applications, point IDs, publications and history remain addressable. */
public final class SharedGatewayProvisioner {
    private static final ObjectMapper JSON=new ObjectMapper().findAndRegisterModules();
    public static long provision(Connection db,long gatewayId,long tenant)throws Exception {
        var gateways=rows(db,"select g.*,a.app_name from wcs_sensor_gateway g join wcs_application a on a.id=g.agv_app_id and a.tenant_id=g.tenant_id where g.id=? and g.tenant_id=? and g.is_valid=true and a.is_valid=true for update",gatewayId,tenant);
        if(gateways.isEmpty())throw new IllegalArgumentException("采集网关不存在或不可访问");
        var g=gateways.getFirst();
        if(g.get("application_id")!=null)return ((Number)g.get("application_id")).longValue();
        var old=rows(db,"select a.* from wcs_sensor_application s join wcs_application a on a.id=s.app_id where s.gateway_id=? and s.tenant_id=? and a.tenant_id=s.tenant_id and a.is_valid=true",gatewayId,tenant);
        boolean enabled=old.isEmpty() || old.stream().anyMatch(a->Boolean.TRUE.equals(a.get("enabled")));
        boolean open=Boolean.TRUE.equals(g.get("enabled")) || old.stream().anyMatch(a->"open".equals(a.get("desired_state")));
        String code="DR164_GATEWAY_"+gatewayId;
        long app=insert(db,"wcs_application",map("tenant_id",tenant,"creator","shared-gateway","app_code",code,"app_name",g.get("app_name")+" · 共享采集网关",
                "app_key","ak_"+UUID.randomUUID().toString().replace("-",""),"app_secret",UUID.randomUUID().toString().replace("-",""),
                "device_type",SharedGatewayPoints.KIND,"direction","downstream","adapter_type","dr164_sensor","conn_params",map("gatewayId",gatewayId,"sensorKind",SharedGatewayPoints.KIND),
                "enabled",enabled,"heartbeat_interval_ms",2000,"max_retry",5,"status","idle","configuration_state","active","desired_state",open?"open":"closed","collection_configured",true));
        long protocol=insert(db,"wcs_protocol",map("tenant_id",tenant,"creator","shared-gateway","app_id",app,"legacy_template",false,
                "protocol_code",code,"protocol_name","共享网关整轮采集","protocol_type","tcp","status","enabled","version","1","lifecycle_state","draft","row_version",0,"data_format","{}","transport_template","{}"));
        var points=SharedGatewayPoints.points(protocol);var ids=new ArrayList<Long>();
        for(var p:points) {
            p.setTenant_id(tenant);p.setCreator("shared-gateway");p.setIs_valid(true);p.setRow_version(0L);p.setActive_identity(PointContractValidator.identity(p));
            Map<String,Object> values=JSON.convertValue(p,Map.class);values.values().removeIf(Objects::isNull);
            long id=insert(db,"wcs_protocol_point",values);p.setId(id);ids.add(id);
        }
        String encoded=JSON.writeValueAsString(points);
        long revision=insert(db,"wcs_protocol_revision",map("tenant_id",tenant,"creator","shared-gateway","protocol_id",protocol,"revision",1,"protocol_type","tcp","fingerprint",ProtocolContractServiceImpl.hash(encoded),"points",encoded));
        update(db,"update wcs_protocol set lifecycle_state='published',published_revision_id=?,row_version=1 where id=?",revision,protocol);
        update(db,"update wcs_application set protocol_id=?,protocol_revision_id=? where id=?",protocol,revision,app);
        update(db,"insert into wcs_sensor_application(app_id,gateway_id,sensor_kind,tenant_id) values(?,?,?,?)",app,gatewayId,SharedGatewayPoints.KIND,tenant);
        long interval=2000;
        for(var row:rows(db,"select b.interval_ms from wcs_collection_binding b join wcs_sensor_application s on s.app_id=b.app_id where s.gateway_id=? and s.app_id<>? and b.enabled=true",gatewayId,app))interval=Math.max(interval,((Number)row.get("interval_ms")).longValue());
        long binding=insert(db,"wcs_collection_binding",map("tenant_id",tenant,"app_id",app,"protocol_id",protocol,"acquisition_mode","POLL","interval_ms",interval,"enabled",true));
        for(long id:ids)update(db,"insert into wcs_collection_binding_point(binding_id,point_id) values(?,?)",binding,id);
        // Keep users' old display selections; create the equivalent grouped selection for the new app.
        var users=new LinkedHashMap<Long,Set<String>>();
        for(var row:rows(db,"select d.user_id,s.sensor_kind,d.fields from wcs_dashboard_point_selection d join wcs_sensor_application s on s.app_id=d.app_id and s.tenant_id=d.tenant_id where s.gateway_id=? and d.tenant_id=?",gatewayId,tenant)) {
            if(JSON.readTree(row.get("fields").toString()).size()==0)continue;
            String kind=row.get("sensor_kind").toString();String field=kind.equals("vibration_sensor")?"vibration":kind.equals("noise_sensor")?"noise":"infrared_temperature";
            users.computeIfAbsent(((Number)row.get("user_id")).longValue(),k->new LinkedHashSet<>()).add(field);
        }
        for(var entry:users.entrySet()) {
            var fields=SharedGatewayPoints.FIELDS.stream().filter(entry.getValue()::contains).map(f->"point:"+ids.get(SharedGatewayPoints.FIELDS.indexOf(f))).toList();
            update(db,"insert into wcs_dashboard_point_selection(tenant_id,user_id,app_id,fields) values(?,?,?,?)",tenant,entry.getKey(),app,JSON.writeValueAsString(fields));
        }
        update(db,"update wcs_application set merged_into_app_id=?,desired_state='closed' where id in(select app_id from wcs_sensor_application where gateway_id=? and tenant_id=? and app_id<>?)",app,gatewayId,tenant,app);
        update(db,"update wcs_sensor_gateway set application_id=? where id=? and tenant_id=?",app,gatewayId,tenant);
        return app;
    }
    private static Map<String,Object> map(Object... args){var result=new LinkedHashMap<String,Object>();for(int i=0;i<args.length;i+=2)result.put(args[i].toString(),args[i+1]);return result;}
    private static long insert(Connection db,String table,Map<String,Object> values)throws Exception {
        try(var s=db.prepareStatement("insert into "+table+" ("+String.join(",",values.keySet().stream().map(k->"\""+k+"\"").toList())+") values ("+String.join(",",Collections.nCopies(values.size(),"?"))+")",Statement.RETURN_GENERATED_KEYS)) {
            int i=1;for(Object value:values.values())s.setObject(i++,value instanceof Map || value instanceof Collection?JSON.writeValueAsString(value):value);
            s.executeUpdate();try(var keys=s.getGeneratedKeys()){keys.next();return keys.getLong(1);}
        }
    }
    private static void update(Connection db,String sql,Object... args)throws SQLException {try(var s=db.prepareStatement(sql)){for(int i=0;i<args.length;i++)s.setObject(i+1,args[i]);s.executeUpdate();}}
    private static List<Map<String,Object>> rows(Connection db,String sql,Object... args)throws SQLException {
        try(var s=db.prepareStatement(sql)){for(int i=0;i<args.length;i++)s.setObject(i+1,args[i]);try(var r=s.executeQuery()){var result=new ArrayList<Map<String,Object>>();var m=r.getMetaData();while(r.next()){var row=new LinkedHashMap<String,Object>();for(int i=1;i<=m.getColumnCount();i++)row.put(m.getColumnLabel(i).toLowerCase(Locale.ROOT),r.getObject(i));result.add(row);}return result;}}
    }
    private SharedGatewayProvisioner() { }
}
