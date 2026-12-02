package com.cayleywcs.adapter;

import static org.assertj.core.api.Assertions.*;
import static com.cayleywcs.adapter.ExternalPlcTransportTest.context;
import static com.cayleywcs.adapter.ExternalPlcTransportTest.point;
import com.cayleywcs.adapter.mqtt.MqttAdapter;
import com.cayleywcs.common.exception.WcsException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.eclipse.paho.mqttv5.client.MqttClient;
import org.eclipse.paho.mqttv5.client.persist.MemoryPersistence;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

@EnabledIfEnvironmentVariable(named="WCS_COLLECTION_MQTT_URL",matches=".+")
class CollectionMqttTransportTest {
    @Test void executionIdleUsesSubscriptionTimestampsAndNeverTreatsAnUnchangedCacheAsANewSample()throws Exception {
        String broker=System.getenv("WCS_COLLECTION_MQTT_URL"),prefix="idle-"+UUID.randomUUID();
        var task=point("status_Task",prefix+"/task","INT16","response");var fault=point("status_ErrorCode",prefix+"/fault","INT16","response");
        var adapter=new MqttAdapter();var device=new MqttClient(broker,prefix+"-device",new MemoryPersistence());device.connect();
        adapter.connect(context("mqtt",List.of(task,fault),Map.of("broker",broker,"clientId",prefix+"-wcs","messageFormat","single-point-json","maxSampleAgeMs",500)));
        try {
            publish(device,task.getAddress(),0);publish(device,fault.getAddress(),0);
            ExecutionIdleFeedback first=null;long end=System.currentTimeMillis()+3000;
            while(first==null)try{first=adapter.executionIdle();}catch(WcsException ex){if(System.currentTimeMillis()>end)throw ex;Thread.sleep(10);}
            assertThat(first.idle()).isTrue();assertThat(adapter.executionIdle().observedAt()).isEqualTo(first.observedAt());
            Thread.sleep(20);publish(device,task.getAddress(),0);publish(device,fault.getAddress(),0);
            while(adapter.executionIdle().observedAt()<=first.observedAt()){if(System.currentTimeMillis()>end)throw new AssertionError("new source feedback missing");Thread.sleep(10);}
            Thread.sleep(550);assertThatThrownBy(adapter::executionIdle).isInstanceOf(WcsException.class);
        }finally{adapter.disconnect();device.disconnect();device.close();}
    }
    @Test void selectedProtocolTopicsReplaceSubscriptionsWithoutReconnectOrPollingCommands() throws Exception {
        String broker=System.getenv("WCS_COLLECTION_MQTT_URL"),prefix="collection-"+UUID.randomUUID();
        var first=point("temperature",prefix+"/temperature","INT32","response");first.setId(1L);
        var second=point("temperature",prefix+"/secondary","INT32","response");second.setId(2L);
        var params=Map.<String,Object>of("broker",broker,"clientId",prefix+"-wcs","messageFormat","single-point-json");
        var primary=context("mqtt",List.of(first),params);var secondary=context("mqtt",List.of(second),params);secondary.protocol().setId(2L);
        var adapter=new MqttAdapter();var secondOperation=adapter.planCollection(secondary,2,"read","SUBSCRIBE",500);
        adapter.configureCollection(new CollectionContract.Plan(1,List.of(secondOperation)));
        var device=new MqttClient(broker,prefix+"-device",new MemoryPersistence());device.connect();
        adapter.connect(primary);
        try {
            publish(device,first.getAddress(),10);publish(device,second.getAddress(),42);
            assertSample(adapter,secondOperation,"temperature",42L);
            assertThatThrownBy(()->adapter.read(first)).isInstanceOf(WcsException.class);
            var firstOperation=adapter.planCollection(primary,1,"read","SUBSCRIBE",500);
            adapter.configureCollection(new CollectionContract.Plan(2,List.of(firstOperation)));
            publish(device,first.getAddress(),81);publish(device,second.getAddress(),99);
            assertSample(adapter,firstOperation,"temperature",81L);
            assertThatThrownBy(()->adapter.read(second)).isInstanceOf(WcsException.class);assertThat(adapter.isConnected()).isTrue();
            adapter.configureCollection(new CollectionContract.Plan(3,List.of()));
            assertThatThrownBy(()->adapter.read(first)).isInstanceOf(WcsException.class);
        }finally{adapter.disconnect();device.disconnect();device.close();}
    }
    @Test void nativeTopicNamesNeedNoFunctionNumberAndWritePointsCannotBecomeCollectionOperations() {
        var response=point("ready","factory/line-A/readiness","BOOL","response");
        var request=point("start","factory/line-A/start","BOOL","request");
        var adapter=new MqttAdapter();var definition=context("mqtt",List.of(request,response),Map.of("messageFormat","single-point-json"));
        assertThat(adapter.collectionCapability(definition).points()).containsExactly(response);
        assertThat(adapter.collectionCapability(definition).modes()).containsExactly("SUBSCRIBE");
        assertThatThrownBy(()->adapter.planCollection(definition,1,"read","SUBSCRIBE",500)).isInstanceOf(WcsException.class);
        assertThatThrownBy(()->adapter.planCollection(context("mqtt",List.of(response),Map.of("messageFormat","single-point-json")),1,"write","SUBSCRIBE",500)).isInstanceOf(WcsException.class);
    }
    private static void publish(MqttClient device,String topic,long value)throws Exception{device.publish(topic,Long.toString(value).getBytes(StandardCharsets.UTF_8),1,false);}
    private static void assertSample(MqttAdapter adapter,CollectionContract.Operation operation,String field,long expected)throws Exception {
        long end=System.currentTimeMillis()+3000;
        while(true)try{var sample=adapter.collect(operation);assertThat(sample.values().get(field)).isEqualTo(expected);assertThat(sample.observedAt().get(field)).isPositive();return;}
        catch(WcsException ex){if(System.currentTimeMillis()>=end)throw ex;Thread.sleep(20);}
    }
}
