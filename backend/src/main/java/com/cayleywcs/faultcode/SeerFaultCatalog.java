package com.cayleywcs.faultcode;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;

/** One-time/manual configuration seed, never a runtime fallback for unknown device codes. */
public final class SeerFaultCatalog {
    public static final String SOURCE="仙工报警码手册，用户提供正文2026-11-15；含3.4.6.14.20240323格式与3.4.7.1019维护标记";
    private SeerFaultCatalog() { }
    public static int seed(JdbcTemplate jdbc,Long appId,Long tenant) {
        int count=0;
        try(var stream=Objects.requireNonNull(SeerFaultCatalog.class.getResourceAsStream("/faults/seer-manual-20261115.tsv"));
            var reader=new BufferedReader(new InputStreamReader(stream,StandardCharsets.UTF_8))) {
            var seen=new HashSet<Long>();
            for(String line;(line=reader.readLine())!=null;) {
                if(line.isBlank() || line.startsWith("#"))continue;
                String[] cells=line.split("\\|",-1);
                if(cells.length!=6 && (cells.length!=7 || cells[6].isBlank()))throw new IllegalStateException("仙工故障码资料格式无效");
                long code=Long.parseLong(cells[0]);
                if(!seen.add(code))throw new IllegalStateException("仙工故障码资料重复: "+code);
                String message=cells[3]+(cells[5].isBlank()?"":"（手册维护标记："+cells[5]+"）");
                count+=jdbc.update("insert into wcs_fault_code(app_id,code,level,name,message,suggestion,source_ref,creator,tenant_id) select ?,?,?,?,?,?,?,?,? where not exists(select 1 from wcs_fault_code where app_id=? and code=?)",
                        appId,code,cells[1],cells[2],message,cells[4],cells.length==7?cells[6]:SOURCE,cells.length==7?"seer-api-1050":"seer-manual-20261115",tenant,appId,code);
            }
        }catch(IOException ex) { throw new IllegalStateException("仙工故障码资料不可读",ex); }
        return count;
    }
}
