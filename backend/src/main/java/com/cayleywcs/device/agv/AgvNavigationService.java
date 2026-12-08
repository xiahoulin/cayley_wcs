package com.cayleywcs.device.agv;

import com.cayleywcs.adapter.ExecutionStop;
import java.util.Map;

public interface AgvNavigationService {
    record Command(Long appId,Long protocolId,Long configurationEpoch,String requestId,String stationName) { }
    record Acknowledge(Long appId,String requestId) { }
    Map<String,Object> enable(Long appId);
    Map<String,Object> state(Long appId);
    /** Reconcile historical records from fresh feedback without dispatching a navigation command. */
    Map<String,Object> reconcile(Long appId);
    Map<String,Object> send(Command request);
    /** Called before durable admission can occur, never for a preflight rejection. */
    Map<String,Object> send(Command request,Runnable onDispatchAttempt);
    Map<String,Object> send(Command request,Runnable onDispatchAttempt,ExecutionStop.Scope stop);
    Map<String,Object> acknowledge(Acknowledge request);
    /** Internal handoff after the current program has confirmed cancellation on the device. */
    void acknowledgeStopped(Acknowledge request);
}
