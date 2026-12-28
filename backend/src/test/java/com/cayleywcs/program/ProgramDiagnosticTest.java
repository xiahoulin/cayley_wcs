package com.cayleywcs.program;

import com.cayleywcs.adapter.rm.RobotManagerAdapter.RmFailure;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class ProgramDiagnosticTest {
    @Test void directFailureKeepsEvidenceInOperationAndFault() {
        var failure=new RmFailure("RM_LIFT_NOT_HOME","rm","顶升高度 0.06 m，导航要求回零");
        var operation=new LinkedHashMap<String,Object>();
        var fault=ProgramProtocolExecutor.rmFailure(failure,"run-04",Map.of(),operation::putAll);
        assertThat(fault.details).containsEntry("rmError",failure.rmError).containsEntry("operationId","run-04");
        assertThat(operation).containsEntry("phase","FAILED").containsEntry("rmError",failure.rmError);
        assertThat(failure.rmError).containsEntry("message",failure.getMessage()).containsEntry("source","rm")
                .containsEntry("code","RM_LIFT_NOT_HOME").containsKeys("reason","suggestion");
    }

    @Test void oldFailedRunsGainGuidanceWithoutChangingTheStoredError() {
        var row=new LinkedHashMap<String,Object>();
        row.put("fault",Map.of("code","STEP_CALLER_UNAVAILABLE"));
        row.put("error_code","STEP_CALLER_UNAVAILABLE");
        row.put("error_source","engine");
        row.put("message","调用应用不可用");
        var view=ProtocolTerminalView.project(row);
        assertThat(view).containsEntry("message","调用应用不可用");
        assertThat(ProgramJson.object(view.get("diagnostic"))).containsEntry("code","STEP_CALLER_UNAVAILABLE").containsKeys("reason","suggestion");
        assertThat(ProgramJson.object(view.get("fault"))).containsEntry("diagnostic",view.get("diagnostic"));
    }
}
