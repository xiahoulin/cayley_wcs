package com.cayleywcs.program;

import com.cayleywcs.common.api.PageData;

public interface TaskManagementService {
    record Row(String programId,String programName,String taskName,String taskCode,Long ownerAppId,
            String callerName,String callerCode,String protocolName,String protocolLabel,
            boolean published,Long taskVersion,boolean everPublished,String managementToken) {}

    PageData<Row> list(long tenant);
    TaskPublicationService.Publication publish(long tenant,String id,String expected);
    void withdraw(long tenant,String id,String expected);
    void delete(long tenant,String id,String expected);
}
