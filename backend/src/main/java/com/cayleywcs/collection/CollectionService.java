package com.cayleywcs.collection;

import com.cayleywcs.adapter.*;
import com.cayleywcs.application.entity.ApplicationEntity;
import java.util.*;

public interface CollectionService {
    Map<String,Object> configuration(long appId);
    Map<String,Object> save(Map<String,Object> request);
    void ensureDefaults(ApplicationEntity app);
    void validateBindings(ApplicationEntity app);
    CollectionContract.Plan plan(ApplicationEntity app,ProtocolAdapter adapter);
    List<Map<String,Object>> statePoints(ApplicationEntity app);
    long epoch(long appId);
}
