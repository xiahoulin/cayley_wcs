package com.cayleywcs.protocol;

import com.cayleywcs.common.api.PageData;
import com.cayleywcs.common.api.PageSearch;
import com.cayleywcs.protocol.entity.ProtocolEntity;
import com.cayleywcs.protocol.entity.ProtocolPointEntity;
import java.util.List;

public interface ProtocolService {
    record H5uAlignment(Long protocolId, Long rowVersion, Long deviceProtocolId, Long deviceRowVersion, Long httpProtocolId,
                        List<com.cayleywcs.protocol.contract.ProtocolContractService.Difference> differences) { }

    H5uAlignment alignH5u(Long id, Long rowVersion, Long deviceAppId, Long deviceProtocolId, Long deviceRowVersion, boolean publish);

    PageData<ProtocolEntity> page(PageSearch pageSearch);

    List<ProtocolEntity> listAll();
    List<ProtocolEntity> listTemplates();

    ProtocolEntity getById(Long id);

    ProtocolEntity create(ProtocolEntity entity);

    ProtocolEntity update(ProtocolEntity entity);

    boolean delete(Long id);

    List<ProtocolPointEntity> listPoints(Long protocolId);

    ProtocolPointEntity createPoint(ProtocolPointEntity entity);

    ProtocolPointEntity updatePoint(ProtocolPointEntity entity);

    boolean deletePoint(Long id);
    boolean deletePoint(Long id, Long rowVersion);

    ProtocolEntity cloneDraft(Long id);
    ProtocolEntity cloneDraft(Long id, Long appId);
    ProtocolEntity publish(Long id, Long rowVersion);
}
