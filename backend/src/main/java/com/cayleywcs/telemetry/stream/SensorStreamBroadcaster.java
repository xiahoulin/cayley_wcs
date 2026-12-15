package com.cayleywcs.telemetry.stream;

import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 传感器轮次广播：每轮采集完成后把一个全量快照放进每个订阅者的有界队列，每个订阅串行复核并发送。
 * 不阻塞采集线程；队列满时丢最旧帧（监测数据下一轮覆盖，不补发）。
 */
@Component
public class SensorStreamBroadcaster {
    private static final long LEASE_NANOS = TimeUnit.MILLISECONDS.toNanos(2500);
    private final int queueSize;
    private final long heartbeatMs;
    private final Set<Subscriber> subscribers = ConcurrentHashMap.newKeySet();

    public SensorStreamBroadcaster(@Value("${cayleywcs.telemetry.stream.queue:8}") int queueSize,
                                   @Value("${cayleywcs.telemetry.stream.heartbeat-ms:15000}") long heartbeatMs) {
        this.queueSize = Math.max(2, queueSize);
        this.heartbeatMs = Math.max(1000, heartbeatMs);
    }

    private static final class Subscriber {
        final Set<Long> gateways;
        final SseEmitter emitter;
        final ArrayBlockingQueue<Map<String,Object>> frames;
        final long expiresAt;
        final Runnable authorize;
        final AtomicBoolean busy = new AtomicBoolean();
        volatile long lastCheck = System.nanoTime();
        volatile long lastWrite = System.currentTimeMillis();

        Subscriber(Set<Long> gateways, SseEmitter emitter, int queueSize, long expiresAt, Runnable authorize) {
            this.gateways = Set.copyOf(gateways);
            this.emitter = emitter;
            this.frames = new ArrayBlockingQueue<>(queueSize);
            this.expiresAt = expiresAt;
            this.authorize = authorize;
        }

        boolean expired() {
            return System.currentTimeMillis() >= expiresAt || System.nanoTime() - lastCheck >= LEASE_NANOS;
        }
    }

    public void subscribe(SseEmitter emitter, Set<Long> gatewayIds, long expiresAt, Runnable authorize) {
        Subscriber subscriber = new Subscriber(gatewayIds, emitter, queueSize, expiresAt, authorize);
        Runnable remove = () -> subscribers.remove(subscriber);
        emitter.onCompletion(remove);
        emitter.onTimeout(remove);
        emitter.onError(error -> remove.run());
        subscribers.add(subscriber);
    }

    public int subscribers() { return subscribers.size(); }

    /** 采集线程调用：只入队，不做任何网络 IO。 */
    public void publish(long gatewayId, Map<String,Object> view) {
        if (subscribers.isEmpty()) return;
        Map<String,Object> frame = frame(gatewayId, view);
        if (frame == null) return;
        for (Subscriber subscriber : subscribers) {
            if (!subscriber.gateways.contains(gatewayId)) continue;
            if (!subscriber.frames.offer(frame)) {
                subscriber.frames.poll();
                subscriber.frames.offer(frame);
            }
        }
    }

    @Scheduled(fixedDelayString = "${cayleywcs.telemetry.stream.drain-ms:100}")
    public void flush() {
        long now = System.currentTimeMillis();
        for (Subscriber subscriber : subscribers) {
            if (!subscriber.frames.isEmpty() || now - subscriber.lastWrite >= heartbeatMs) {
                dispatch(subscriber);
            }
        }
    }

    /** The deadline clock keeps running even while a reader waits on the database or a slow client. */
    @Scheduled(fixedRate = 500, scheduler = "monitorAuthScheduler")
    public void enforceAuthorization() {
        subscribers.forEach(this::dispatch);
    }

    private void dispatch(Subscriber sub) {
        if (sub.expired()) {
            disconnect(sub);
        } else if (sub.busy.compareAndSet(false, true)) {
            Thread.startVirtualThread(() -> {
                try {
                    do {
                        // Only a check started after dequeue can authorize this frame.
                        Map<String,Object> frame = sub.frames.poll();
                        long started = System.nanoTime();
                        sub.authorize.run();
                        // A slow result must not renew an expired lease or release queued data after removal.
                        if (sub.expired() || !subscribers.contains(sub)) {
                            disconnect(sub);
                            return;
                        }
                        sub.lastCheck = started;
                        if (frame != null) {
                            sub.emitter.send(SseEmitter.event().name("cycle").data(frame, MediaType.APPLICATION_JSON));
                        } else if (System.currentTimeMillis() - sub.lastWrite >= heartbeatMs) {
                            sub.emitter.send(SseEmitter.event().comment("heartbeat"));
                        } else {
                            return;
                        }
                        sub.lastWrite = System.currentTimeMillis();
                    } while (!sub.frames.isEmpty() && subscribers.contains(sub));
                } catch (IOException disconnected) {
                    // The servlet container completes a failed write. Do not flush a broken socket twice.
                    subscribers.remove(sub);
                } catch (RuntimeException failure) {
                    disconnect(sub);
                } finally {
                    sub.busy.set(false);
                }
            });
        }
    }

    private void disconnect(Subscriber sub) {
        if (subscribers.remove(sub)) {
            Thread.startVirtualThread(() -> {
                try { sub.emitter.complete(); } catch (RuntimeException ignored) { }
            });
        }
    }

    @PreDestroy
    public void close() {
        subscribers.forEach(this::disconnect);
    }

    private Map<String,Object> frame(long gatewayId, Map<String,Object> view) {
        if (!(view.get("measurements") instanceof Map<?,?> measurements)) return null;
        Map<String,Object> frame = new LinkedHashMap<>();
        frame.put("gatewayId", gatewayId);
        frame.put("cycleId", view.get("cycleId"));
        frame.put("startedAt", view.get("startedAt"));
        frame.put("finishedAt", view.get("finishedAt"));
        frame.put("connectionState", view.get("connectionState"));
        if (view.get("diagnostics") instanceof Map<?,?> status && status.get("acquisitionState")!=null)
            frame.put("acquisitionState",status.get("acquisitionState"));
        Map<String,Object> samples = new LinkedHashMap<>();
        Set<String> qualities = new LinkedHashSet<>();
        int good = 0, total = 0;
        for (var entry : measurements.entrySet()) {
            if (!(entry.getValue() instanceof Map<?,?> sample)) continue;
            Map<String,Object> item = new LinkedHashMap<>();
            item.put("value", sample.get("value"));
            item.put("unit", sample.get("unit"));
            item.put("quality", sample.get("quality"));
            item.put("raw", sample.get("raw"));
            item.put("receivedAt", sample.get("receivedAt"));
            samples.put(String.valueOf(entry.getKey()), item);
            String quality = String.valueOf(sample.get("quality"));
            qualities.add(quality);
            total++;
            if ("GOOD".equals(quality)) good++;
        }
        frame.put("quality", good == total ? "GOOD" : good > 0 ? "PARTIAL"
                : qualities.size() == 1 ? qualities.iterator().next() : "UNKNOWN");
        if (view.get("diagnostics") instanceof Map<?,?> diagnostics && diagnostics.get("infrared_ambient") != null) {
            frame.put("ambient", diagnostics.get("infrared_ambient"));
        }
        frame.put("measurements", samples);
        return frame;
    }
}
