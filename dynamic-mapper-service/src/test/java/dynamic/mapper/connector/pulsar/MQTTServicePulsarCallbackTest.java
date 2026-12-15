/*
 * Copyright (c) 2022-2026 Cumulocity GmbH.
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package dynamic.mapper.connector.pulsar;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import org.apache.pulsar.client.api.Consumer;
import org.apache.pulsar.client.api.Message;
import org.apache.pulsar.client.api.MessageId;
import org.apache.pulsar.client.api.PulsarClientException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import dynamic.mapper.configuration.ServiceConfiguration;
import dynamic.mapper.connector.core.callback.ConnectorMessage;
import dynamic.mapper.connector.core.callback.GenericMessageCallback;
import dynamic.mapper.core.ServiceRegistry;
import dynamic.mapper.model.Qos;
import dynamic.mapper.processor.runtime.ProcessingContext;
import dynamic.mapper.processor.runtime.ProcessingResultWrapper;
import dynamic.mapper.processor.util.ProcessingResultHelper;

/**
 * {@link MQTTServicePulsarCallback}: the MQTT topic and client id come from message properties (not from the
 * internal Pulsar topic), and the message is settled (ack / nack / poison pill) from the pipeline outcome.
 */
@SuppressWarnings({ "unchecked", "rawtypes" })
class MQTTServicePulsarCallbackTest {

    private static final int LIMIT = 3;

    private MQTTServicePulsarCallback callback;
    private Consumer<byte[]> consumer;
    private Message<byte[]> message;
    private GenericMessageCallback dispatcher;
    private final AtomicReference<ConnectorMessage> dispatched = new AtomicReference<>();

    @BeforeEach
    void setUp() throws Exception {
        ServiceConfiguration configuration = mock(ServiceConfiguration.class);
        when(configuration.getLogPayload()).thenReturn(true);
        when(configuration.getMaxProcessingAttempts()).thenReturn(LIMIT);
        ExecutorService sameThread = mock(ExecutorService.class);
        when(sameThread.submit(any(Callable.class))).thenAnswer(inv -> {
            ((Callable<?>) inv.getArgument(0)).call();
            return CompletableFuture.completedFuture(null);
        });
        ServiceRegistry registry = mock(ServiceRegistry.class);
        when(registry.getServiceConfiguration("t1")).thenReturn(configuration);
        when(registry.getVirtualThreadPool()).thenReturn(sameThread);
        dispatcher = mock(GenericMessageCallback.class);
        consumer = mock(Consumer.class);
        message = mock(Message.class);
        when(message.getTopicName()).thenReturn("persistent://t1/mqtt/towards-device");
        when(message.getProperty(MQTTServicePulsarClient.PULSAR_PROPERTY_TOPIC)).thenReturn("device/9/cmd");
        when(message.getProperty(MQTTServicePulsarClient.PULSAR_PROPERTY_CLIENT_ID)).thenReturn("client-9");
        when(message.getData()).thenReturn("{\"a\":1}".getBytes(StandardCharsets.UTF_8));
        when(message.getMessageId()).thenReturn(MessageId.earliest);
        callback = new MQTTServicePulsarCallback("t1", registry, dispatcher, "conn-id", "conn-name");
    }

    private ProcessingResultWrapper<Object> succeeded() {
        return ProcessingResultHelper.success(List.<ProcessingContext<Object>>of());
    }

    private ProcessingResultWrapper<Object> failed() {
        CompletableFuture<List<ProcessingContext<Object>>> future = new CompletableFuture<>();
        future.completeExceptionally(new IllegalStateException("boom"));
        return ProcessingResultHelper.successAsync(future, Qos.AT_LEAST_ONCE, 1000);
    }

    private void dispatcherReturns(Supplier<ProcessingResultWrapper<Object>> result) {
        when(dispatcher.onMessage(any())).thenAnswer(inv -> {
            dispatched.set(inv.getArgument(0));
            return result.get();
        });
    }

    @Test
    void connectorMessageCarriesMqttTopicClientIdAndPayloadFromProperties() {
        dispatcherReturns(this::succeeded);

        callback.received(consumer, message);

        ConnectorMessage m = dispatched.get();
        assertEquals("device/9/cmd", m.getTopic()); // not the internal Pulsar topic
        assertEquals("client-9", m.getClientId());
        assertEquals("t1", m.getTenant());
        assertEquals("conn-id", m.getConnectorIdentifier());
        assertArrayEquals("{\"a\":1}".getBytes(StandardCharsets.UTF_8), m.getPayload());
        assertTrue(m.getSendPayload());
    }

    @Test
    void willMarkerSetsTheWillFlagAndPropertiesAreStillDeliveredAsMetadata() {
        dispatcherReturns(this::succeeded);
        when(message.getProperties()).thenReturn(Map.of("userProp", "v"));
        when(message.getProperty(MQTTServicePulsarClient.PULSAR_PROPERTY_LAST_WILL_MESSAGE)).thenReturn("true");

        callback.received(consumer, message);

        assertTrue(dispatched.get().getWillMessage());
        assertEquals("v", dispatched.get().getMetadata().get("property.userProp"));
    }

    @Test
    void willFlagSurvivesMoreThanTheMetadataCapOfProperties() {
        dispatcherReturns(this::succeeded);
        var many = new TreeMap<String, String>();
        for (int i = 0; i < 80; i++) {
            many.put(String.format("a%03d", i), "x");
        }
        many.put(MQTTServicePulsarClient.PULSAR_PROPERTY_LAST_WILL_MESSAGE, "true"); // sorts after the cap
        when(message.getProperties()).thenReturn(many);
        when(message.getProperty(MQTTServicePulsarClient.PULSAR_PROPERTY_LAST_WILL_MESSAGE)).thenReturn("true");

        callback.received(consumer, message);

        assertFalse(dispatched.get().getMetadata().containsKey("property.tx.lastWillMessage"), "capped out of metadata");
        assertTrue(dispatched.get().getWillMessage(), "the flag does not depend on the metadata");
    }

    @Test
    void regularMessageIsNotAWillMessage() {
        dispatcherReturns(this::succeeded);
        callback.received(consumer, message);
        assertFalse(dispatched.get().getWillMessage());
    }

    @Test
    void explicitFalseMarkerIsNotAWillMessage() {
        dispatcherReturns(this::succeeded);
        when(message.getProperty(MQTTServicePulsarClient.PULSAR_PROPERTY_LAST_WILL_MESSAGE)).thenReturn("false");
        callback.received(consumer, message);
        assertFalse(dispatched.get().getWillMessage());
    }

    @Test
    void successfulPipelineAcknowledges() throws Exception {
        dispatcherReturns(this::succeeded);

        callback.received(consumer, message);

        verify(consumer).acknowledge(message);
        verify(consumer, never()).negativeAcknowledge(any(Message.class));
    }

    @Test
    void failedPipelineIsNegativelyAcknowledgedUntilTheLimitThenDiscarded() throws Exception {
        dispatcherReturns(this::failed);

        for (int attempt = 1; attempt <= LIMIT; attempt++) {
            callback.received(consumer, message);
        }

        verify(consumer, times(LIMIT - 1)).negativeAcknowledge(message);
        verify(consumer, times(1)).acknowledge(message);
    }

    @Test
    void messageSkippedByTheDispatcherIsAcknowledgedWithoutRetry() throws Exception {
        dispatcherReturns(() -> ProcessingResultWrapper.<Object>builder().build());

        callback.received(consumer, message);

        verify(consumer).acknowledge(message);
        verify(consumer, never()).negativeAcknowledge(any(Message.class));
    }

    @Test
    void cancelledFutureIsCountedAsFailureAndNegativelyAcknowledged() throws Exception {
        dispatcherReturns(() -> {
            CompletableFuture<List<ProcessingContext<Object>>> cancelled = new CompletableFuture<>();
            cancelled.cancel(true);
            return ProcessingResultWrapper.<Object>builder().processingResult(cancelled)
                    .consolidatedQos(Qos.AT_LEAST_ONCE).pipelineTimeoutMS(0).build();
        });

        callback.received(consumer, message);

        verify(consumer).negativeAcknowledge(message);
        verify(consumer, never()).acknowledge(any(Message.class));
    }

    @Test
    void failingAcknowledgeDoesNotFallBackToNegativeAcknowledge() throws Exception {
        dispatcherReturns(this::succeeded);
        doThrow(new PulsarClientException("broker gone")).when(consumer).acknowledge(message);

        callback.received(consumer, message);

        verify(consumer, never()).negativeAcknowledge(any(Message.class));
    }

    @Test
    void failuresAreTrackedPerMessageId() throws Exception {
        dispatcherReturns(this::failed);
        Message<byte[]> other = mock(Message.class);
        when(other.getTopicName()).thenReturn("persistent://t1/mqtt/towards-device");
        when(other.getProperty(any())).thenReturn("x");
        when(other.getData()).thenReturn(new byte[0]);
        when(other.getMessageId()).thenReturn(MessageId.latest);

        for (int i = 1; i < LIMIT; i++) {
            callback.received(consumer, message);
            callback.received(consumer, other);
        }
        callback.received(consumer, message);

        verify(consumer, times(1)).acknowledge(message);
        verify(consumer, never()).acknowledge(other);
        verify(consumer, times(LIMIT - 1)).negativeAcknowledge(other);
    }
}
