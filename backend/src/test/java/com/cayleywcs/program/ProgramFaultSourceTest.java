package com.cayleywcs.program;

import com.cayleywcs.adapter.ApplicationAdapterCatalog;
import com.cayleywcs.adapter.plc4x.H5uStackerContract;
import com.cayleywcs.application.entity.ApplicationEntity;
import com.cayleywcs.protocol.contract.ProtocolContractService;
import com.cayleywcs.protocol.entity.ProtocolPointEntity;
import com.cayleywcs.task.entity.TaskEntity;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ProgramFaultSourceTest {
    @Test void signedH5uRegisterErrorsAreDeviceFaults() {
        var app=new ApplicationEntity();
        app.setAdapter_type(ApplicationAdapterCatalog.H5U_STACKER);
        var fault=H5uStackerContract.POINTS.stream().filter(p->"status_ErrorCode".equals(p.field())).findFirst().orElseThrow();
        var contract=new ProtocolContractService.Snapshot(1L,1L,2L,"opcua","stacker",
                List.of(H5uStackerContract.apply(fault,new ProtocolPointEntity(),3)),"test");
        var invocation=new TaskEntity();invocation.setId(1L);invocation.setError_code(-32768L);
        var result=ProgramProtocolExecutor.invocationFailure(app,contract,invocation);
        assertThat(result.code).isEqualTo("-32768");
        assertThat(result.source).isEqualTo("application");
        assertThat(result.details).containsEntry("sent",false);

        invocation.setError_code(0L);
        var handshake=ProgramProtocolExecutor.invocationFailure(app,contract,invocation);
        assertThat(handshake.code).isEqualTo("STACKER_HANDSHAKE_FAILED");
        assertThat(handshake.source).isEqualTo("engine");
    }
}
