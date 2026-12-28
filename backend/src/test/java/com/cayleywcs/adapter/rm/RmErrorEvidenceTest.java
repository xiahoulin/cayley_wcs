package com.cayleywcs.adapter.rm;

import com.cayleywcs.adapter.RobotManagerSlowStopDockerProbe;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class RmErrorEvidenceTest {
    @Test void bothTimeoutOrdersAndConfirmedArrivalUseTheActualAdapter() throws Exception {
        RobotManagerSlowStopDockerProbe.main(new String[0]);
    }

    @Test void originalDeviceErrorSurvivesEvenIfTheWaitingPollWasMissed() {
        var result=Map.of("original_code",52200,"original_source","application","original_message","robot is blocked","token","hidden");
        var data=Map.of("result",result,"sent",false,"permit","hidden",
                "diagnostic",Map.of("reason","车辆通道被阻挡","suggestion","检查前方通道","extra","hidden"));
        var saved=RmErrorEvidence.from(data,"PROTOCOL_EXCEPTION_TIMEOUT","rm","等待原操作超时",Map.of());
        assertThat(saved).containsEntry("code","PROTOCOL_EXCEPTION_TIMEOUT").containsEntry("message","等待原操作超时")
                .containsEntry("original_code","52200").containsEntry("original_source","application")
                .containsEntry("original_message","robot is blocked").containsEntry("sent",false)
                .containsEntry("reason","车辆通道被阻挡").containsEntry("suggestion","检查前方通道");
        assertThat(saved.toString()).doesNotContain("hidden");
    }

    @Test void unknownCodeKeepsItsOriginalTextAndGetsChineseGuidance() {
        var saved=RmErrorEvidence.from(Map.of(),"VENDOR_NEW_90","application","carrier blocked",Map.of());
        assertThat(saved).containsEntry("code","VENDOR_NEW_90").containsEntry("message","carrier blocked").doesNotContainKey("sent");
        for(var field:new String[]{"reason","suggestion"})assertThat(saved.get(field).toString()).containsPattern("\\p{IsHan}");
    }

    @Test void preservesTheSpecificSynchronousCodeAndHidesSecrets() {
        var data=Map.of("diagnostic",Map.of("code","RM_LIFT_NOT_HOME","suggestion","请核对导航的回零要求"));
        var saved=RmErrorEvidence.from(data,"RM_NAV_ADMISSION_TIMEOUT","rm","连接失败 token=private",Map.of());
        assertThat(saved).containsEntry("code","RM_NAV_ADMISSION_TIMEOUT").containsEntry("original_code","RM_LIFT_NOT_HOME")
                .containsEntry("suggestion","请核对导航的回零要求");
        assertThat(saved.toString()).doesNotContain("private");
    }
}
