package com.cayleywcs.device.agv;

import com.cayleywcs.application.entity.ApplicationEntity;
import com.cayleywcs.protocol.contract.ProtocolContractService.Snapshot;
import com.cayleywcs.protocol.entity.ProtocolPointEntity;
import java.util.List;

public interface SeerProtocolService {
    Snapshot initialize(ApplicationEntity app);
    Snapshot selected(ApplicationEntity app,long revisionId);
    Snapshot binding(ApplicationEntity app,int api);
    boolean independent(ApplicationEntity app);
    boolean navigationEnabled(ApplicationEntity app);
    void enableNavigation(ApplicationEntity app);
    List<ProtocolPointEntity> monitorPoints(ApplicationEntity app);
}
