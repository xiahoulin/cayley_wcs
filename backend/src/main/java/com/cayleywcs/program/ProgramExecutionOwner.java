package com.cayleywcs.program;

import jakarta.annotation.PreDestroy;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** PostgreSQL-session lifetime distinguishes an abandoned run from a second live WCS executor. */
@Component
public final class ProgramExecutionOwner {
    private final long generation=UUID.randomUUID().getMostSignificantBits();
    private final Connection session;
    private final boolean postgres;
    public ProgramExecutionOwner(DataSource source) throws SQLException {
        var c=source.getConnection();boolean pg;
        try{
            pg="PostgreSQL".equals(c.getMetaData().getDatabaseProductName());
            if(pg)try(var q=c.prepareStatement("select pg_try_advisory_lock(?)")){
                q.setLong(1,generation);try(var r=q.executeQuery()){if(!r.next() || !r.getBoolean(1))throw new SQLException("WCS execution identity unavailable");}
            }
        }catch(SQLException|RuntimeException e){c.close();throw e;}
        postgres=pg;session=pg?c:null;if(!pg)c.close();
    }
    long id(){return generation;}
    public synchronized void assertLive(){
        if(!postgres)return;
        try{if(session.isValid(2))return;}catch(SQLException ignored){}
        throw new ProgramProtocolExecutor.Failure("EXECUTOR_OWNERSHIP_LOST","engine","执行者数据库连接已丢失，禁止新的设备写入");
    }
    boolean abandoned(JdbcTemplate jdbc,Long previous){
        if(previous!=null && previous==generation)return false;
        return previous==null || !postgres || Boolean.TRUE.equals(jdbc.queryForObject("select pg_try_advisory_xact_lock(?)",Boolean.class,previous));
    }
    @PreDestroy public synchronized void close() throws SQLException{
        if(session==null)return;
        try(var q=session.prepareStatement("select pg_advisory_unlock(?)")){q.setLong(1,generation);q.execute();}
        finally{session.close();}
    }
}
