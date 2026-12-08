package com.cayleywcs.adapter;

import static org.junit.jupiter.api.Assertions.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class ProtocolRecoveryTest {
    @Test void healthyTimeIsUnboundedAndOnlyContinuousAnomaliesShareOneDeadline(){
        var now=new AtomicLong(500_000_000_000L);var writes=new ArrayList<Map<String,Object>>();
        var w=new ProtocolRecovery(100,now::get,()->now.get()/1_000_000,writes::add);
        w.healthy();assertTrue(writes.isEmpty());var warning=new ProtocolRecovery.Observation("17","warn","blocked");
        w.signal(warning,now.get());now.addAndGet(60_000_000);w.signal(new ProtocolRecovery.Observation("4294","unknown","link lost"),now.get());
        assertEquals(writes.getFirst().get("deadlineAt"),writes.getLast().get("deadlineAt"));assertEquals(40,w.remaining());
        now.addAndGet(39_000_000);w.healthy();assertFalse(w.waiting());
        now.addAndGet(300_000_000_000L);w.signal(warning,now.get());now.addAndGet(100_000_000);
        assertThrows(ProtocolRecovery.Expired.class,w::healthy);
    }
    @Test void concurrentFatalAtDeadlinePreservesSafetyEvidenceAndYieldsOnlyOneTimeout(){
        for(long when:new long[]{99,100,101}){
            var clock=new AtomicLong();var window=new ProtocolRecovery(100,clock::get,()->0L,x->{});
            window.signal(new ProtocolRecovery.Observation("17","warn","obstacle"),0);
            clock.set(when*1_000_000);
            var severe=new ProtocolRecovery.Observation("88","fatal","emergency");
            if(when<100)assertThrows(ProtocolRecovery.Abnormal.class,()->window.signal(severe,clock.get()));
            else assertEquals("fatal",assertThrows(ProtocolRecovery.Expired.class,()->window.signal(severe,clock.get())).observation.severity());
            assertEquals(when>=100,window.expiredAt(clock.get()));
        }
    }
    @Test void unacceptedMotionCanBeObservedButCannotAdvanceAfterRecovery(){
        var clock=new AtomicLong();var w=new ProtocolRecovery(1000,clock::get,()->0L,x->{});
        w.allowAutoContinue(false);w.healthy();
        w.signal(new ProtocolRecovery.Observation("17","warn","obstacle"),0L);
        assertEquals("SITE_ACCEPTANCE_REQUIRED",assertThrows(ProtocolRecovery.Abnormal.class,w::healthy).observation.code());
        assertTrue(w.waiting());
    }
    @Test void blockedDeviceWriteDoesNotBlockRegisteringAStop() throws Exception {
        var scope=new ExecutionStop.Scope();scope.protocolBudget(2000);
        var entered=new java.util.concurrent.CountDownLatch(1);var release=new java.util.concurrent.CountDownLatch(1);
        var stopCount=new java.util.concurrent.atomic.AtomicInteger();
        scope.onStop(()->{stopCount.incrementAndGet();return ExecutionStop.Result.stopped("stopped",Map.of());});
        var sending=Thread.ofVirtual().start(()->{try{scope.dispatch(()->{
            entered.countDown();try{release.await();}catch(InterruptedException e){throw new java.io.IOException(e);}
        });}catch(java.io.IOException e){throw new RuntimeException(e);}});
        assertTrue(entered.await(1,java.util.concurrent.TimeUnit.SECONDS));
        try {
            var recorded=java.util.concurrent.CompletableFuture.runAsync(scope::request);
            recorded.get(300,java.util.concurrent.TimeUnit.MILLISECONDS);
            scope.request();assertNotNull(scope.requestedAtNanos());assertEquals(0,stopCount.get());
        }finally{release.countDown();}
        sending.join();assertTrue(scope.finish().confirmed());assertEquals(1,stopCount.get());
    }
    @Test void alreadySpentRequestTimeIsNotGrantedAgain(){
        var now=new AtomicLong(200_000_000);var w=new ProtocolRecovery(100,now::get,()->200L,e->{});
        assertThrows(ProtocolRecovery.Expired.class,()->w.signal(new ProtocolRecovery.Observation("io","unknown","no reply"),0));
    }
    @Test void nativeEmergencyAndLateSeriousCodeCannotBeMasked(){
        try(var b=ProtocolRecovery.classifier(code->code==23?"fatal":"warn")){
            var ex=assertThrows(ProtocolRecovery.Abnormal.class,()->ProtocolRecovery.assess(List.of(new FaultFeedback.Signal(4,"warn"),new FaultFeedback.Signal(23,"error"))));assertEquals("fatal",ex.observation.severity());
            var hard=assertThrows(ProtocolRecovery.Abnormal.class,()->ProtocolRecovery.assess(List.of(new FaultFeedback.Signal(4,"fatal"))));assertEquals("fatal",hard.observation.severity());
        }
    }
}
