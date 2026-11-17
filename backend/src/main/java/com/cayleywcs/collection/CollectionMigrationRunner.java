package com.cayleywcs.collection;

import com.cayleywcs.application.mapper.ApplicationMapper;
import com.cayleywcs.auth.JwtUser;
import com.cayleywcs.device.agv.SeerProtocolService;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.cayleywcs.application.entity.ApplicationEntity;
import java.util.List;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

/** Runs before application-ready connection recovery; preserves existing protocol/program identities. */
@Component
@Order(-1000)
public class CollectionMigrationRunner implements ApplicationRunner {
    private final ApplicationMapper apps;
    private final CollectionService collections;
    private final SeerProtocolService seer;
    public CollectionMigrationRunner(ApplicationMapper apps,CollectionService collections,SeerProtocolService seer){this.apps=apps;this.collections=collections;this.seer=seer;}
    @Override public void run(ApplicationArguments arguments) {
        var previous=SecurityContextHolder.getContext().getAuthentication();
        try {
            for(var app:apps.selectList(new QueryWrapper<ApplicationEntity>().eq("is_valid",true))) {
                SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(new JwtUser(1L,"migration","migration","admin",app.getTenant_id(),1L),null,List.of()));
                if("seer_agv".equals(app.getAdapter_type()))seer.initialize(app);
                collections.ensureDefaults(app);
            }
        } finally {SecurityContextHolder.getContext().setAuthentication(previous);}
    }
}
