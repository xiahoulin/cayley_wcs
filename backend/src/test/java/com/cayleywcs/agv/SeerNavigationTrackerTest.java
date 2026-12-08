package com.cayleywcs.agv;

import com.cayleywcs.adapter.seer.SeerNavigationTracker;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class SeerNavigationTrackerTest {
    final Object connection=new Object();
    SeerNavigationTracker.Feedback feedback(String target,int status,String station,boolean stop,double vx){
        var nav=Map.<String,Object>of("target_id",target,"task_status",status,"task_type",3);
        return new SeerNavigationTracker.Feedback(connection,nav,Map.of("current_station",station,"confidence",0.95),Map.of("is_stop",stop,"vx",vx,"vy",0,"w",0),Map.of("warnings",List.of(Map.of("54231",1))),nav,100);
    }
    SeerNavigationTracker tracker(){return new SeerNavigationTracker("AP17",feedback("AP0",4,"AP0",true,0));}
    @Test void retiringHistoryUsesCurrentIdleStateRatherThanItsOldDestination(){
        assertThat(SeerNavigationTracker.canReconcile(feedback("AP0",4,"AP0",true,0))).isTrue();
        for(int status:List.of(0,5,6))assertThat(SeerNavigationTracker.canReconcile(feedback("AP12",status,"AP0",true,0))).isTrue();
        for(int status:List.of(1,2,3))assertThat(SeerNavigationTracker.canReconcile(feedback("AP0",status,"AP0",true,0))).isFalse();
        assertThat(SeerNavigationTracker.canReconcile(feedback("AP12",4,"AP0",true,0))).isFalse();
        assertThat(SeerNavigationTracker.canReconcile(feedback("AP0",4,"AP0",true,.2))).isFalse();
    }
    @Test void cancelledOrFailedVehicleCanBeReconciledBetweenStationsWithValidMapPose(){
        for(int status:List.of(0,5,6,4,2)){
            var sample=feedback("AP12",status,"",true,0);
            var pose=Map.<String,Object>of("current_station","","confidence",0.93,"x",-1.102,"y",0.0);
            var nav=new HashMap<String,Object>(sample.navigation());nav.put("unfinished_path",List.of());
            var located=new SeerNavigationTracker.Feedback(connection,nav,pose,sample.speed(),sample.alarms(),nav,100);
            assertThat(SeerNavigationTracker.canReconcile(located)).isEqualTo(Set.of(0,5,6).contains(status));
            var noPath=new SeerNavigationTracker.Feedback(connection,sample.before(),pose,sample.speed(),sample.alarms(),sample.navigation(),100);
            assertThat(SeerNavigationTracker.canReconcile(noPath)).isFalse();
            nav.put("unfinished_path",List.of("AP12"));
            assertThat(SeerNavigationTracker.canReconcile(located)).isFalse();
            assertThat(SeerNavigationTracker.canReconcile(sample)).isFalse();
        }
        var stopped=feedback("AP12",6,"",true,0);
        for(var pose:List.of(Map.<String,Object>of("current_station","","confidence",0,"x",1,"y",2),
                Map.<String,Object>of("current_station","","confidence",1,"x",Double.NaN,"y",2))){
            var unknown=new SeerNavigationTracker.Feedback(connection,stopped.before(),pose,stopped.speed(),stopped.alarms(),stopped.navigation(),100);
            assertThat(SeerNavigationTracker.canReconcile(unknown)).isFalse();
        }
    }
    @Test void unknownFaultArraysAndConflictingNativeCodesCannotConfirmIdle(){
        assertThat(SeerNavigationTracker.faultsKnown(Map.of("fatals",List.of(),"errors",List.of(),"warnings",List.of()))).isTrue();
        assertThat(SeerNavigationTracker.faultsKnown(Map.of("errors",List.of(),"warnings",List.of()))).isFalse();
        assertThat(SeerNavigationTracker.faultsKnown(Map.of("fatals",List.of(),"errors",List.of(Map.of("code",52200,"52202",1)),"warnings",List.of()))).isFalse();
        assertThat(SeerNavigationTracker.faults(Map.of("errors",List.of(Map.of("code",52200))))).containsExactly("52200");
    }
    @Test void latePacketAndUnchangedOldSuccessAreNotThisRun(){
        var f=feedback("AP17",4,"AP17",true,0);var t=new SeerNavigationTracker("AP17",f);
        assertThat(t.observe(f,0).arrived()).isFalse();assertThat(t.observe(f,1_000_000_000).arrived()).isFalse();assertThat(t.observed()).isFalse();
    }
    @Test void arrivalNeedsTwoStableFreshSamplesAndAllStopSignals(){
        var t=tracker();var f=feedback("AP17",4,"AP17",true,0);
        assertThat(t.observe(f,0).arrived()).isFalse();assertThat(t.observe(f,200_000_000).arrived()).isTrue();
        for(var bad:List.of(feedback("AP17",4,"AP0",true,0),feedback("AP17",4,"AP17",true,0.1),feedback("AP17",4,"AP17",false,0))) {
            t=tracker();assertThat(t.observe(bad,0).arrived()).isFalse();assertThat(t.observe(bad,1_000_000_000).arrived()).isFalse();
        }
    }
    @Test void inconsistentBracketingDoesNotAccumulateStationaryTime(){
        var t=tracker();var good=feedback("AP17",4,"AP17",true,0);t.observe(good,0);
        var bad=new SeerNavigationTracker.Feedback(connection,feedback("AP17",2,"AP17",true,0).navigation(),good.location(),good.speed(),good.alarms(),good.navigation(),100);
        assertThat(t.observe(bad,500_000_000).phase()).isEqualTo("sampling");assertThat(t.observe(good,600_000_000).arrived()).isFalse();
    }
    @Test void externalTargetAndConnectionChangeFailInsteadOfCompleting(){
        var t=tracker();t.observe(feedback("AP17",2,"AP0",false,.2),0);
        assertThat(t.observe(feedback("AP99",4,"AP99",true,0),100).errorCode()).isEqualTo("AGV_TARGET_CHANGED");
        var f=feedback("AP17",4,"AP17",true,0);
        assertThat(tracker().observe(new SeerNavigationTracker.Feedback(new Object(),f.before(),f.location(),f.speed(),f.alarms(),f.navigation(),100),100).errorCode()).isEqualTo("AGV_CONNECTION_CHANGED");
    }
    @Test void missingDeviceFaultIsNotInventedAndWarningsAreNotFatal(){
        var t=tracker();t.observe(feedback("AP17",2,"AP0",false,.2),0);
        var result=t.observe(feedback("AP17",5,"AP0",true,0),100);
        assertThat(result.errorCode()).isEqualTo("AGV_NAV_FAILED");assertThat(result.errorSource()).isEqualTo("engine");
        assertThat(SeerNavigationTracker.faults(Map.of("warnings",List.of(Map.of("54231",1))))).isEmpty();
    }
    @Test void onlyCorrelatedTerminalFailureAtRestAllowsRelease(){
        var t=tracker();t.observe(feedback("AP17",2,"AP0",false,.2),0);
        for(int status:List.of(5,6))assertThat(t.confirmedFailure(feedback("AP17",status,"AP0",true,0))).isTrue();
        for(var f:List.of(feedback("AP17",2,"AP0",true,0),feedback("AP99",5,"AP0",true,0),
                feedback("AP17",5,"AP0",true,.2),feedback("AP17",5,"AP0",false,0)))assertThat(t.confirmedFailure(f)).isFalse();
        var terminal=feedback("AP17",5,"AP0",true,0);
        assertThat(tracker().confirmedFailure(terminal)).isFalse();
        assertThat(t.confirmedFailure(new SeerNavigationTracker.Feedback(new Object(),terminal.before(),terminal.location(),terminal.speed(),terminal.alarms(),terminal.navigation(),100))).isFalse();
        assertThat(t.confirmedFailure(new SeerNavigationTracker.Feedback(connection,feedback("AP17",2,"AP0",true,0).navigation(),terminal.location(),terminal.speed(),terminal.alarms(),terminal.navigation(),100))).isFalse();
    }
}
