package com.cayleywcs.program;

import java.util.List;
import java.util.Map;
import com.cayleywcs.task.entity.TaskEntity;

public interface ProgramService {
    List<Map<String,Object>> list();
    Map<String,Object> save(Map<String,Object> request);
    Map<String,Object> start(Map<String,Object> request);
    Map<String,Object> control(String runId, String action);
    List<Map<String,Object>> runs();
    Map<String,Object> detail(String runId);
    List<Map<String,Object>> parameters(String scopeId);
    void parameter(Map<String,Object> request);
    void deleteParameter(Map<String,Object> request);
    List<Map<String,Object>> catalog();
    void release(Long appId, String runId);
    Map<String,Object> project(String id);
    Map<String,Object> directories(Map<String,Object> request);
    Map<String,Object> importProject(Map<String,Object> request);
    Map<String,Object> exportProject(String id);
    Map<String,Object> current(String id);
    OpenProgramRepository.Work startOpen(OpenProgramRepository.Work work, String programId,
            Map<String,Object> snapshot, TaskEntity direct);
    OpenProgramRepository.Command controlOpen(OpenProgramRepository.Work work, String action, String commandId, long controlVersion);
}
