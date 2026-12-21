/*
 * Copyright (c) 2022-2026 Cumulocity GmbH.
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package dynamic.mapper.connector.mqtt;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;

import com.cumulocity.sdk.client.SDKException;
import com.hivemq.client.mqtt.datatypes.MqttQos;
import com.hivemq.client.mqtt.datatypes.MqttTopic;
import com.hivemq.client.mqtt.datatypes.MqttUtf8String;
import com.hivemq.client.mqtt.mqtt5.datatypes.Mqtt5UserProperties;
import com.hivemq.client.mqtt.mqtt5.datatypes.Mqtt5UserProperty;
import com.hivemq.client.mqtt.mqtt5.message.publish.Mqtt5Publish;

import dynamic.mapper.configuration.ConnectorConfiguration;
import dynamic.mapper.configuration.ConnectorConfigurationService;
import dynamic.mapper.configuration.ServiceConfiguration;
import dynamic.mapper.connector.core.callback.ConnectorMessage;
import dynamic.mapper.connector.core.callback.GenericMessageCallback;
import dynamic.mapper.core.ServiceRegistry;
import dynamic.mapper.model.Qos;
import dynamic.mapper.processor.ProcessingException;
import dynamic.mapper.processor.runtime.ProcessingContext;
import dynamic.mapper.processor.runtime.ProcessingResultWrapper;

/**
 * MQTT 5 specifics of {@link MQTT5Callback}: how the publish is translated into a
 * {@link ConnectorMessage} (topic, payload, user properties, content type, ...) and that the shared QoS/ack/
 * poison-pill/reconnect logic of {@link AbstractMqttCallback} acknowledges through the MQTT 5 message.
 */
class MQTT5CallbackTest {

    private static final int LIMIT = 3;
    private static final String TENANT = "t1";

    private final AtomicBoolean pipelineFails = new AtomicBoolean();
    private final List<ConnectorMessage> received = new CopyOnWriteArrayList<>();
    private Qos mappingQos = Qos.AT_LEAST_ONCE;

    private MQTT5Callback callback(boolean reconnectOnProcessingError, Runnable reconnect) {
        ServiceConfiguration configuration = mock(ServiceConfiguration.class);
        when(configuration.getLogPayload()).thenReturn(true);
        when(configuration.getMaxProcessingAttempts()).thenReturn(LIMIT);

        ExecutorService sameThread = mock(ExecutorService.class);
        when(sameThread.submit(any(Callable.class))).thenAnswer(inv -> {
            ((Callable<?>) inv.getArgument(0)).call();
            return CompletableFuture.completedFuture(null);
        });

        ConnectorConfiguration connectorConfiguration = mock(ConnectorConfiguration.class);
        when(connectorConfiguration.getProperties())
                .thenReturn(Map.of("reconnectOnProcessingError", reconnectOnProcessingError));
        ConnectorConfigurationService ccs = mock(ConnectorConfigurationService.class);
        when(ccs.getConnectorConfiguration("id", TENANT)).thenReturn(connectorConfiguration);

        ServiceRegistry registry = mock(ServiceRegistry.class);
        when(registry.getServiceConfiguration(TENANT)).thenReturn(configuration);
        when(registry.getVirtualThreadPool()).thenReturn(sameThread);

        GenericMessageCallback dispatcher = mock(GenericMessageCallback.class);
        when(dispatcher.onMessage(any())).thenAnswer(inv -> {
            received.add(inv.getArgument(0));
            return result(pipelineFails.get());
        });
        return new MQTT5Callback(TENANT, registry, ccs, dispatcher, "id", "name", reconnect);
    }

    @SuppressWarnings({ "unchecked", "rawtypes" })
    private ProcessingResultWrapper<Object> result(boolean error) {
        ProcessingContext<Object> context = mock(ProcessingContext.class);
        when(context.hasError()).thenReturn(error);
        when(context.getErrors()).thenReturn(error
                ? List.of(new ProcessingException("boom", new SDKException(502, "Bad Gateway")))
                : List.of());
        return ProcessingResultWrapper.<Object>builder()
                .processingResult((Future) CompletableFuture
                        .completedFuture(Collections.singletonList(context)))
                .consolidatedQos(mappingQos)
                .pipelineTimeoutMS(0)
                .build();
    }

    private static Mqtt5Publish publish(String topic, byte[] payload, MqttQos qos, Mqtt5UserProperty... props) {
        Mqtt5Publish publish = mock(Mqtt5Publish.class);
        when(publish.getTopic()).thenReturn(MqttTopic.of(topic));
        when(publish.getPayload()).thenAnswer(inv -> Optional.ofNullable(payload).map(ByteBuffer::wrap));
        when(publish.getQos()).thenReturn(qos);
        when(publish.getUserProperties()).thenReturn(Mqtt5UserProperties.of(props));
        when(publish.getContentType()).thenReturn(Optional.empty());
        when(publish.getCorrelationData()).thenReturn(Optional.empty());
        when(publish.getResponseTopic()).thenReturn(Optional.empty());
        return publish;
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void qos0MessageIsMappedAndAcknowledgedImmediatelyEvenWhenTheMappingWantsQos1() {
        MQTT5Callback cb = callback(false, () -> {
        });
        pipelineFails.set(true); // would be a retry if QoS 1 applied
        Mqtt5Publish message = publish("device/7/measurement", bytes("{\"t\":1}"), MqttQos.AT_MOST_ONCE);

        cb.accept(message);

        verify(message, times(1)).acknowledge();
        assertEquals(1, received.size());
        ConnectorMessage m = received.get(0);
        assertEquals("device/7/measurement", m.getTopic());
        assertArrayEquals(bytes("{\"t\":1}"), m.getPayload());
        assertEquals("id", m.getConnectorIdentifier());
        assertEquals(TENANT, m.getTenant());
    }

    @Test
    void userPropertiesBecomeMetadataAndClientIdPropertyIdentifiesThePublisher() {
        MQTT5Callback cb = callback(false, () -> {
        });
        Mqtt5Publish message = publish("a/b", bytes("x"), MqttQos.AT_MOST_ONCE,
                Mqtt5UserProperty.of("clientId", "sensor-42"), Mqtt5UserProperty.of("site", "berlin"));
        when(message.getContentType()).thenReturn(Optional.of(
                MqttUtf8String.of("application/json")));
        when(message.getResponseTopic()).thenReturn(Optional.of(MqttTopic.of("reply/to")));
        when(message.getCorrelationData()).thenReturn(Optional.of(ByteBuffer.wrap(bytes("corr-1"))));

        cb.accept(message);

        ConnectorMessage m = received.get(0);
        assertEquals("sensor-42", m.getClientId());
        Map<String, String> md = m.getMetadata();
        assertEquals("sensor-42", md.get("property.clientId"));
        assertEquals("berlin", md.get("property.site"));
        assertEquals("application/json", md.get("contentType"));
        assertEquals("reply/to", md.get("responseTopic"));
        assertEquals("corr-1", md.get("correlationData"));
    }

    @Test
    void messageWithoutUserPropertiesHasNoClientIdAndNoMetadata() {
        MQTT5Callback cb = callback(false, () -> {
        });

        cb.accept(publish("a/b", bytes("x"), MqttQos.AT_MOST_ONCE));

        ConnectorMessage m = received.get(0);
        assertNull(m.getClientId());
        assertNull(m.getMetadata());
    }

    @Test
    void emptyPayloadIsDeliveredAsNull() {
        MQTT5Callback cb = callback(false, () -> {
        });

        cb.accept(publish("a/b", null, MqttQos.AT_MOST_ONCE));

        assertNull(received.get(0).getPayload());
    }

    @Test
    void qos1MessageIsAcknowledgedOnlyAfterTheMappingSucceeded() {
        MQTT5Callback cb = callback(false, () -> {
        });
        Mqtt5Publish message = publish("a/b", bytes("ok"), MqttQos.AT_LEAST_ONCE);

        cb.accept(message);

        verify(message, times(1)).acknowledge();
    }

    @Test
    void failedQos1MessageStaysUnacknowledgedUntilTheLimitThenIsDiscardedAsPoisonPill() {
        MQTT5Callback cb = callback(false, () -> {
        });
        pipelineFails.set(true);
        Mqtt5Publish message = publish("a/b", bytes("bad"), MqttQos.AT_LEAST_ONCE);

        for (int i = 1; i < LIMIT; i++) {
            cb.accept(message); // broker redelivers
            verify(message, never()).acknowledge();
        }
        cb.accept(message);

        verify(message, times(1)).acknowledge();
        assertEquals(LIMIT, received.size());
    }

    @Test
    void sameTopicWithDifferentPayloadHasItsOwnFailureCount() {
        MQTT5Callback cb = callback(false, () -> {
        });
        pipelineFails.set(true);
        Mqtt5Publish a = publish("a/b", bytes("A"), MqttQos.AT_LEAST_ONCE);
        Mqtt5Publish b = publish("a/b", bytes("B"), MqttQos.AT_LEAST_ONCE);

        for (int i = 1; i < LIMIT; i++) {
            cb.accept(a);
            cb.accept(b);
        }
        cb.accept(a); // reaches the limit for A only

        verify(a, times(1)).acknowledge();
        verify(b, never()).acknowledge();
    }

    @Test
    void failedMessageTriggersReconnectWhenConfiguredAndIsNotAcknowledged() throws Exception {
        CountDownLatch reconnected = new CountDownLatch(1);
        MQTT5Callback cb = callback(true, reconnected::countDown);
        pipelineFails.set(true);
        Mqtt5Publish message = publish("a/b", bytes("bad"), MqttQos.AT_LEAST_ONCE);

        cb.accept(message);

        assertTrue(reconnected.await(5, TimeUnit.SECONDS), "first failure reconnects without back-off");
        verify(message, never()).acknowledge();
    }

    @Test
    void failedMessageDoesNotReconnectWhenDisabled() throws Exception {
        CountDownLatch reconnected = new CountDownLatch(1);
        MQTT5Callback cb = callback(false, reconnected::countDown);
        pipelineFails.set(true);

        cb.accept(publish("a/b", bytes("bad"), MqttQos.AT_LEAST_ONCE));

        // settle() is synchronous here, so a reconnect thread, if any, was already started
        assertFalse(reconnected.await(300, TimeUnit.MILLISECONDS));
    }

    @Test
    void topicLevelsAreRejoinedWithSlashIncludingEmptyLevels() {
        MQTT5Callback cb = callback(false, () -> {
        });

        cb.accept(publish("/leading//double/", bytes("x"), MqttQos.AT_MOST_ONCE));

        assertEquals("/leading//double/", received.get(0).getTopic());
    }
}
