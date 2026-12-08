package com.cayleywcs.adapter.mqtt;

import com.cayleywcs.adapter.AbstractProtocolAdapter;
import com.cayleywcs.adapter.AdapterContext;
import com.cayleywcs.adapter.CollectionContract;
import com.cayleywcs.adapter.ProtocolException;
import com.cayleywcs.adapter.message.PointMessage;
import com.cayleywcs.protocol.entity.ProtocolPointEntity;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.eclipse.paho.mqttv5.client.MqttCallback;
import org.eclipse.paho.mqttv5.client.MqttAsyncClient;
import org.eclipse.paho.mqttv5.client.MqttConnectionOptions;
import org.eclipse.paho.mqttv5.client.MqttDisconnectResponse;
import org.eclipse.paho.mqttv5.client.IMqttToken;
import org.eclipse.paho.mqttv5.client.persist.MemoryPersistence;
import org.eclipse.paho.mqttv5.common.MqttException;
import org.eclipse.paho.mqttv5.common.MqttMessage;
import org.eclipse.paho.mqttv5.common.packet.MqttProperties;

/** 显式选择关联点位对象或单点 JSON；PUBACK 仅表示代理接收，点位对象另等设备回执。 */
public class MqttAdapter extends AbstractProtocolAdapter {
    private static final ObjectMapper JSON = new ObjectMapper();
    private record Pending(String topic, CompletableFuture<PointMessage> reply) { }
    private record Sample(byte[] body, long collectedAt) { }
    private final Map<String, Pending> pending = new ConcurrentHashMap<>();
    private final Map<String, Sample> latest = new ConcurrentHashMap<>();
    private volatile MqttAsyncClient client;
    private int qos;
    private long timeoutMs;
    private int maxMessageBytes;
    private String format;
    private volatile java.util.List<ProtocolPointEntity> collectionPoints;
    private final java.util.Set<String> subscriptions=ConcurrentHashMap.newKeySet();

    @Override public String protocolType() { return "mqtt"; }
    @Override public CollectionContract.Capability collectionCapability(AdapterContext definition) {
        var base=super.collectionCapability(definition);
        var modes="single-point-json".equals(definition.connParam("messageFormat","point-json-v1"))?java.util.List.of("SUBSCRIBE"):java.util.List.of("POLL");
        return new CollectionContract.Capability(base.supported(),base.reason(),modes,base.points(),base.faults());
    }
    @Override protected long collectionObservedAt(ProtocolPointEntity point) {
        var sample=latest.get(point.getAddress());
        return "single-point-json".equals(format)?sample==null?0:sample.collectedAt:System.currentTimeMillis();
    }
    @Override public void configureCollection(CollectionContract.Plan plan) {
        collectionPoints=plan.operations().stream().flatMap(operation->operation.points().stream()).toList();
        if(isConnected())try {subscribe();}catch(MqttException ex){throw ProtocolException.io("MQTT 采集订阅重载",ex);}
    }

    @Override protected void doConnect(AdapterContext ctx) throws Exception {
        qos = Math.toIntExact(ctx.connParamLong("qos", 1));
        timeoutMs = ctx.timeoutMs();
        maxMessageBytes = Math.toIntExact(ctx.connParamLong("maxMessageBytes", 1048576));
        format = ctx.connParam("messageFormat", "point-json-v1");
        if (qos < 0 || qos > 2 || timeoutMs <= 0 || maxMessageBytes <= 0 || maxMessageBytes > 8388608
                || !("point-json-v1".equals(format) || "single-point-json".equals(format))) {
            throw new IllegalArgumentException("MQTT 消息格式、QoS、长度上限或超时无效");
        }
        latest.clear();
        subscriptions.clear();
        client = new MqttAsyncClient(ctx.connParam("broker", "tcp://127.0.0.1:1883"),
                ctx.connParam("clientId", "wcs-" + ctx.application().getApp_code()), new MemoryPersistence());
        var budget=new com.cayleywcs.adapter.ProtocolTimeout.Budget(timeoutMs);
        client.setCallback(new ResponseCallback());
        var options = new MqttConnectionOptions();
        options.setAutomaticReconnect(false);
        options.setConnectionTimeout((int)((timeoutMs+999)/1000));
        options.setCleanStart(true);
        String username = ctx.connParam("username", "");
        if (!username.isBlank()) {
            options.setUserName(username);
            options.setPassword(ctx.connParam("password", "").getBytes(StandardCharsets.UTF_8));
        }
        client.connect(options).waitForCompletion(budget.remaining());
        subscribe(budget);
    }

    private final java.util.concurrent.locks.ReentrantLock topicsLock=new java.util.concurrent.locks.ReentrantLock(true);
    private void subscribe() throws MqttException { subscribe(new com.cayleywcs.adapter.ProtocolTimeout.Budget(timeoutMs)); }
    private void subscribe(com.cayleywcs.adapter.ProtocolTimeout.Budget budget) throws MqttException {
        budget.lock(topicsLock);
        try {
        var points=collectionPoints==null?context.points():new java.util.ArrayList<>(collectionPoints);
        if(collectionPoints!=null && "point-json-v1".equals(format))points.addAll(context.points().stream().filter(p->"request".equals(p.getDirection())).toList());
        var desired=new java.util.LinkedHashSet<String>();
        for (ProtocolPointEntity point : points) {
            // 关联点位报文的请求写入也需要设备回执；单点采样则订阅响应和驱动内部点位。
            if ("point-json-v1".equals(format)) { desired.add(responseTopic(point)); }
            else if ("response".equals(point.getDirection()) || "internal".equals(point.getPoint_scope())) {
                desired.add(point.getAddress());
            }
        }
        for(String topic:java.util.Set.copyOf(subscriptions))if(!desired.contains(topic)){client.unsubscribe(topic).waitForCompletion(budget.remaining());subscriptions.remove(topic);latest.remove(topic);}
        for(String topic:desired)subscribeTopic(topic,budget);
        } finally {topicsLock.unlock();}
    }
    private void subscribeTopic(String topic,com.cayleywcs.adapter.ProtocolTimeout.Budget budget) throws MqttException {
        budget.lock(topicsLock);
        try { validateTopic(topic);
            if(!subscriptions.contains(topic)){client.subscribe(topic,qos).waitForCompletion(budget.remaining());subscriptions.add(topic);}
        } finally {topicsLock.unlock();}
    }

    @Override protected void doDisconnect() throws Exception {
        failPending("MQTT 连接已关闭");
        latest.clear();
        subscriptions.clear();
        MqttAsyncClient active = client;
        client = null;
        if (active != null) {
            try { if (active.isConnected()) { active.disconnect(0).waitForCompletion(Math.max(1,timeoutMs)); } }
            finally { active.close(); }
        }
    }

    @Override public boolean isConnected() { return client != null && client.isConnected(); }
    @Override public boolean heartbeat() { return isConnected(); }

    @Override public Object read(ProtocolPointEntity point) {
        requireConnected();
        if ("point-json-v1".equals(format)) {
            return decodeResponse(point, exchange(point,
                    PointMessage.request("read", point.getField_name(), null)));
        }
        try {
            Sample sample = latest.get(point.getAddress());
            if (sample == null || System.currentTimeMillis() - sample.collectedAt >
                    context.connParamLong("maxSampleAgeMs", 10000)) {
                throw new IllegalStateException("MQTT 点位没有新鲜采集值");
            }
            return decodeResponse(point, JSON.readValue(sample.body, Object.class));
        } catch (Exception ex) { throw ProtocolException.io(point.getField_name(), ex); }
    }

    @Override public void write(ProtocolPointEntity point, Object value) {
        requireConnected();
        Object encoded = encodeValue(point, value);
        if ("point-json-v1".equals(format)) {
            verifyWriteEcho(point, encoded, exchange(point, PointMessage.request("write", point.getField_name(), encoded)));
        } else {
            try {
                byte[] bytes = JSON.writeValueAsBytes(encoded);
                checkLength(bytes);
                client.publish(point.getAddress(), bytes, qos, false).waitForCompletion(com.cayleywcs.adapter.ProtocolTimeout.current(timeoutMs));
            } catch (Exception ex) { throw ProtocolException.io(point.getField_name(), ex); }
        }
    }

    private Object exchange(ProtocolPointEntity point, PointMessage request) {
        CompletableFuture<PointMessage> reply = new CompletableFuture<>();
        pending.put(request.correlation_id(), new Pending(responseTopic(point), reply));
        try {
            var budget=new com.cayleywcs.adapter.ProtocolTimeout.Budget(timeoutMs);
            subscribeTopic(responseTopic(point),budget);
            byte[] bytes = request.bytes();
            checkLength(bytes);
            budget.remaining();
            client.publish(requestTopic(point), bytes, qos, false).waitForCompletion(budget.remaining());
            return reply.get(budget.remaining(), TimeUnit.MILLISECONDS).responseValue(request, point.getField_name());
        } catch (Exception ex) { throw ProtocolException.io(point.getField_name(), ex); }
        finally { pending.remove(request.correlation_id()); }
    }

    private String requestTopic(ProtocolPointEntity point) {
        String topic = context.connParam("requestTopic", point.getAddress());
        validateTopic(topic);
        return topic;
    }
    private String responseTopic(ProtocolPointEntity point) {
        String topic = context.connParam("responseTopic", point.getAddress() + "/response");
        validateTopic(topic);
        return topic;
    }
    private void validateTopic(String topic) {
        if (topic == null || topic.isBlank() || topic.contains("+") || topic.contains("#")) {
            throw new IllegalArgumentException("MQTT 关联主题必须是确定的主题名称");
        }
    }
    private void checkLength(byte[] bytes) {
        if (bytes.length > maxMessageBytes) { throw new IllegalArgumentException("MQTT 消息超过长度上限"); }
    }
    private void failPending(String message) {
        pending.values().forEach(p -> p.reply.completeExceptionally(new IllegalStateException(message)));
        pending.clear();
    }

    private final class ResponseCallback implements MqttCallback {
        @Override public void disconnected(MqttDisconnectResponse response) {
            latest.clear(); failPending("MQTT 连接中断"); markDisconnected();
        }
        @Override public void mqttErrorOccurred(MqttException exception) { failPending("MQTT 协议错误"); }
        @Override public void messageArrived(String topic, MqttMessage message) {
            // A retained sample, duplicate or late reply cannot complete a new request.
            if (message.isRetained() || message.getPayload().length > maxMessageBytes) { return; }
            if ("single-point-json".equals(format)) {
                latest.put(topic, new Sample(message.getPayload().clone(), System.currentTimeMillis()));
                return;
            }
            try {
                PointMessage body = PointMessage.parse(message.getPayload());
                Pending waiter = pending.get(body.correlation_id());
                if (waiter != null && waiter.topic.equals(topic)) { waiter.reply.complete(body); }
            } catch (RuntimeException ex) { log.warn("MQTT 点位响应格式无效，等待请求超时"); }
        }
        @Override public void deliveryComplete(IMqttToken token) { }
        @Override public void connectComplete(boolean reconnect, String uri) {
            if (reconnect) {
                latest.clear(); failPending("MQTT 重连，原操作结果不明，不自动重放");
                subscriptions.clear();
                try { subscribe(); } catch (MqttException ex) { markDisconnected(); }
            }
        }
        @Override public void authPacketArrived(int reasonCode, MqttProperties properties) { }
    }
}
