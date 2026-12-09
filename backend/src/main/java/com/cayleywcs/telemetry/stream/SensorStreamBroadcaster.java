package com.cayleywcs.telemetry.stream;

import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 传感器轮次广播：每轮采集完成后把一个全量快照放进每个订阅者的有界队列，由单线程排空。
 * 不阻塞采集线程；队列满时丢最旧帧（监测数据下一轮覆盖，不补发）。
 */
@Component
public class SensorStreamBroadcaster {
    private static final Logger log = LoggerFactory.getLogger(SensorStreamBroadcaster.class);

    private final int queueSize;
    private final long heartbeatMs;
    private final Map<Long, Subscriber> subscribers = new ConcurrentHashMap<>();
    private final AtomicLong sequence = new AtomicLong();

    public SensorStreamBroadcaster(@Value("${cayleywcs.telemetry.stream.queue:8}") int queueSize,
                                   @Value("${cayleywcs.telemetry.stream.heartbeat-ms:15000}") long heartbeatMs) {
        this.queueSize = Math.max(2, queueSize);
        this.heartbeatMs = Math.max(1000, heartbeatMs);
    }

    private static final class Subscriber {
        final Set<Long> gateways;
        final SseEmitter emitter;
        final ArrayBlockingQueue<Map<String,Object>> frames;
        volatile long lastWrite = System.currentTimeMillis();
        volatile boolean closed;

        Subscriber(Set<Long> gateways, SseEmitter emitter, int queueSize) {
            this.gateways = gateways;
            this.emitter = emitter;
            this.frames = new ArrayBlockingQueue<>(queueSize);
        }
    }

    public SseEmitter subscribe(Set<Long> gatewayIds) {
        SseEmitter emitter = new SseEmitter(0L);
        Subscriber subscriber = new Subscriber(Set.copyOf(gatewayIds), emitter, queueSize);
        long id = sequence.incrementAndGet();
        subscribers.put(id, subscriber);
        Runnable remove = () -> subscribers.remove(id);
        emitter.onCompletion(remove);
        emitter.onTimeout(remove);
        emitter.onError(error -> remove.run());
        return emitter;
    }

    public int subscribers() { return subscribers.size(); }

    /** 采集线程调用：只入队，不做任何网络 IO。 */
    public void publish(long gatewayId, Map<String,Object> view) {
        if (subscribers.isEmpty()) return;
        Map<String,Object> frame = frame(gatewayId, view);
        if (frame == null) return;
        for (Subscriber subscriber : subscribers.values()) {
            if (subscriber.closed || !subscriber.gateways.contains(gatewayId)) continue;
            if (!subscriber.frames.offer(frame)) {
                subscriber.frames.poll();
                subscriber.frames.offer(frame);
            }
        }
    }

    @Scheduled(fixedDelayString = "${cayleywcs.telemetry.stream.drain-ms:100}")
    public void flush() {
        long now = System.currentTimeMillis();
        for (Subscriber subscriber : subscribers.values()) {
            if (subscriber.closed) continue;
            try {
                Map<String,Object> frame;
                while ((frame = subscriber.frames.poll()) != null) {
                    subscriber.emitter.send(SseEmitter.event().name("cycle").data(frame, MediaType.APPLICATION_JSON));
                    subscriber.lastWrite = System.currentTimeMillis();
                }
                if (now - subscriber.lastWrite >= heartbeatMs) {
                    subscriber.emitter.send(SseEmitter.event().comment("heartbeat"));
                    subscriber.lastWrite = now;
                }
            } catch (IOException | IllegalStateException ex) {
                subscriber.closed = true;
                try { subscriber.emitter.complete(); } catch (RuntimeException ignored) { }
                log.debug("sensor stream subscriber closed: {}", ex.getMessage());
            }
        }
    }

    @PreDestroy
    public void close() {
        subscribers.values().forEach(subscriber -> {
            subscriber.closed = true;
            try { subscriber.emitter.complete(); } catch (RuntimeException ignored) { }
        });
        subscribers.clear();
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
