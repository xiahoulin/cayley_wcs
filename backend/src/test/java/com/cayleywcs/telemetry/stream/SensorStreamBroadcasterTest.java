package com.cayleywcs.telemetry.stream;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

class SensorStreamBroadcasterTest {
    private final SensorStreamBroadcaster streams = new SensorStreamBroadcaster(4, 15000);

    private static final class Recorder extends SseEmitter {
        final AtomicInteger sends = new AtomicInteger();
        final CountDownLatch sent = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(1);

        @Override public void send(SseEventBuilder event) {
            sends.incrementAndGet();
            sent.countDown();
        }

        @Override public void complete() {
            done.countDown();
        }
    }

    private void enqueue() {
        streams.publish(7, Map.of("measurements", Map.of()));
    }

    @AfterEach void close() {
        streams.close();
    }

    @Test
    void dependencyFailureClosesIdleSubscription() throws Exception {
        var emitter = new Recorder();
        streams.subscribe(emitter, Set.of(7L), Long.MAX_VALUE, () -> {
            throw new DataAccessResourceFailureException("offline");
        });
        streams.enforceAuthorization();
        assertThat(emitter.done.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(streams.subscribers()).isZero();
        assertThat(emitter.sends.get()).isZero();
    }

    @Test
    void everyQueuedCycleGetsItsOwnCheckOutsideTheProducer() throws Exception {
        var emitter = new Recorder();
        AtomicInteger checks = new AtomicInteger();
        streams.subscribe(emitter, Set.of(7L), Long.MAX_VALUE, () -> {
            if (checks.incrementAndGet() > 1) throw new DataAccessResourceFailureException("offline");
        });
        enqueue();
        enqueue();
        assertThat(checks.get()).isZero();
        streams.flush();
        assertThat(emitter.done.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(emitter.sends.get()).isOne();
        assertThat(checks.get()).isEqualTo(2);
        assertThat(streams.subscribers()).isZero();
    }

    @Test
    void hardDeadlineRejectsAQueuedFrameWithoutWaitingForTheDatabase() throws Exception {
        var emitter = new Recorder();
        AtomicInteger checks = new AtomicInteger();
        streams.subscribe(emitter, Set.of(7L), System.currentTimeMillis(), checks::incrementAndGet);
        enqueue();
        streams.flush();
        assertThat(emitter.done.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(checks.get()).isZero();
        assertThat(emitter.sends.get()).isZero();
    }

    @Test
    void stalledCheckCannotBlockOtherSubscribersOrRenewAnExpiredLease() throws Exception {
        var stalled = new Recorder();
        var healthy = new Recorder();
        CountDownLatch checking = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        streams.subscribe(stalled, Set.of(7L), Long.MAX_VALUE, () -> {
            checking.countDown();
            try {
                if (!release.await(8, TimeUnit.SECONDS)) throw new IllegalStateException("test stalled");
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(ex);
            }
        });
        try {
            enqueue();
            streams.flush();
            assertThat(checking.await(2, TimeUnit.SECONDS)).isTrue();
            streams.subscribe(healthy, Set.of(7L), Long.MAX_VALUE, () -> {});
            enqueue();
            streams.flush();
            assertThat(healthy.sent.await(2, TimeUnit.SECONDS)).isTrue();
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < until && !stalled.done.await(100, TimeUnit.MILLISECONDS)) {
                streams.enforceAuthorization();
            }
            assertThat(stalled.done.getCount()).isZero();
            assertThat(stalled.sends.get()).isZero();
            assertThat(streams.subscribers()).isOne();
        } finally {
            release.countDown();
        }
    }
}
