package com.cayleywcs.program;

import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Names are read directly from the selected protocol in the application's tenant. */
@Component
public class TaskProtocolNames {
    private static final String DEVICE = """
            select p.app_id,p.id,p.protocol_name from wcs_protocol p join wcs_application a
              on a.id=p.app_id and a.tenant_id=p.tenant_id and a.protocol_id=p.id
             where p.tenant_id=? and p.protocol_type='http' and p.status='enabled' and p.is_valid=true
               and p.superseded=false and p.lifecycle_state='published' and a.direction='upstream'
            """;
    private final JdbcTemplate jdbc;
    public TaskProtocolNames(JdbcTemplate jdbc){this.jdbc=jdbc;}
    public record Display(String name,String label){}
    public record DeviceChoice(long protocolId,String label){}
    private record Key(long app,String code){}
    public static final class Names {
        private final Map<Long,DeviceChoice> devices=new HashMap<>();
        private final Map<Key,String> custom=new HashMap<>();
        public Display resolve(Map<String,Object> root){
            if(root==null || root.isEmpty())return new Display("","");
            Long owner=id(root.get("ownerAppId"));if(owner==null)owner=id(root.get("protocolAppId"));
            if(owner==null)return new Display("","");
            String name;
            if("stacker".equals(root.get("protocolMode"))){
                var d=devices.get(owner);Long selected=id(root.get("protocolId"));
                name=d!=null&&(selected==null||selected==d.protocolId())?d.label():null;
            } else {
                String code=Objects.toString(root.get("protocolCode"),"");
                if(code.isBlank())return new Display("","");
                name=custom.get(new Key(owner,code));
            }
            return name==null?new Display("","所选协议不可用"):new Display(name,name);
        }
    }
    public Names forTenant(long tenant){
        var result=new Names();
        jdbc.query(DEVICE,rs->{result.devices.put(rs.getLong("app_id"),new DeviceChoice(rs.getLong("id"),rs.getString("protocol_name")));},tenant);
        jdbc.query("select app_id,code,name from wcs_task_contract where tenant_id=?",rs->{
            result.custom.put(new Key(rs.getLong("app_id"),rs.getString("code")),rs.getString("name"));},tenant);
        return result;
    }
    public List<DeviceChoice> devicesForApp(long tenant,long app){
        return jdbc.query(DEVICE+" and p.app_id=?",(rs,n)->new DeviceChoice(rs.getLong("id"),rs.getString("protocol_name")),tenant,app);
    }
    private static Long id(Object raw){try{return raw==null?null:Long.valueOf(raw.toString());}catch(NumberFormatException e){return null;}}
}
