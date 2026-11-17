package com.cayleywcs.faultcode;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** The application fault-code table is the only source of device-fault meanings and display levels. */
@Component
public class FaultCodeResolver {
    private final JdbcTemplate jdbc;
    private final Map<Long,Map<Long,FaultInfo>> cache=new ConcurrentHashMap<>();
    public FaultCodeResolver(JdbcTemplate jdbc) { this.jdbc=jdbc; }
    public synchronized FaultInfo resolveApplication(Long appId,long code) {
        if(appId==null)return FaultInfo.unknown(code);
        return cache.computeIfAbsent(appId,this::load).getOrDefault(code,FaultInfo.unknown(code));
    }
    /** Compatibility endpoint for application-owned protocols; never fall back to a different application. */
    public FaultInfo resolve(Long protocolId,long code) {
        if(protocolId==null)return FaultInfo.unknown(code);
        var ids=jdbc.queryForList("select app_id from wcs_protocol where id=? and is_valid=true",Long.class,protocolId);
        return ids.isEmpty()?FaultInfo.unknown(code):resolveApplication(ids.getFirst(),code);
    }
    public synchronized void invalidate() { cache.clear(); }
    public synchronized void invalidateProtocols(Collection<Long> ignored) { cache.clear(); }
    private Map<Long,FaultInfo> load(Long appId) {
        var result=new LinkedHashMap<Long,FaultInfo>();
        jdbc.query("select f.code,f.level,f.name,f.message,f.suggestion from wcs_fault_code f join wcs_application a on a.id=f.app_id and a.tenant_id=f.tenant_id where f.app_id=? and f.is_valid=true and a.is_valid=true",rs->{
            long code=rs.getLong(1);result.put(code,new FaultInfo(code,rs.getString(2),rs.getString(3),rs.getString(4),rs.getString(5),true));
        },appId);
        return Map.copyOf(result);
    }
}
