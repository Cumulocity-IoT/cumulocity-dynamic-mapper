/*
 * Copyright (c) 2022-2026 Cumulocity GmbH.
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package dynamic.mapper.connector.mqtt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hivemq.client.internal.mqtt.MqttClientConfig;
import com.hivemq.client.mqtt.MqttClientState;
import com.hivemq.client.mqtt.MqttGlobalPublishFilter;
import com.hivemq.client.mqtt.datatypes.MqttQos;
import com.hivemq.client.mqtt.lifecycle.MqttClientDisconnectedContext;
import com.hivemq.client.mqtt.lifecycle.MqttClientDisconnectedListener;
import com.hivemq.client.mqtt.mqtt5.Mqtt5AsyncClient;
import com.hivemq.client.mqtt.mqtt5.Mqtt5BlockingClient;
import com.hivemq.client.mqtt.mqtt5.message.connect.Mqtt5ConnectBuilder;
import com.hivemq.client.mqtt.mqtt5.message.connect.connack.Mqtt5ConnAck;
import com.hivemq.client.mqtt.mqtt5.message.connect.connack.Mqtt5ConnAckReasonCode;
import com.hivemq.client.mqtt.mqtt5.message.publish.Mqtt5Publish;
import com.hivemq.client.mqtt.mqtt5.message.subscribe.suback.Mqtt5SubAck;
import com.hivemq.client.mqtt.mqtt5.message.unsubscribe.Mqtt5Unsubscribe;

import dynamic.mapper.configuration.ConnectorConfiguration;
import dynamic.mapper.connector.core.client.ConnectionStateManager;
import dynamic.mapper.connector.core.client.ConnectionTestResult;
import dynamic.mapper.connector.core.client.ConnectorException;
import dynamic.mapper.connector.core.client.ConnectorType;
import dynamic.mapper.model.Qos;
import dynamic.mapper.model.status.ConnectorStatus;

/**
 * The decision-bearing parts of the MQTT 5 connector: how the HiveMQ client is configured from the connector
 * properties, how the disconnect listener tells a genuine drop from our own disconnect, the connect/subscribe/
 * unsubscribe/disconnect calls and the Sparkplug transport. The HiveMQ clients are mocks, nothing touches the network.
 */
class MQTT5ClientTest {

    /** MQTT5Client whose connection-state collaborators are replaced and whose subscription events are recorded. */
    private static class TestClient extends MQTT5Client {
        boolean shouldConnect = true;
        final List<String> subscriptionEvents = new ArrayList<>();

        @Override
        public boolean shouldConnect() {
            return shouldConnect;
        }

        @Override
        public void sendSubscriptionEvents(String topic, String action) {
            subscriptionEvents.add(action + ":" + topic);
        }

        void beginIntentionalDisconnect() {
            beginDisconnection();
        }
    }

    private TestClient client;
    private ConnectorConfiguration config;
    private Map<String, Object> props;
    private ConnectionStateManager state;
    private Mqtt5BlockingClient blocking;
    private Mqtt5AsyncClient async;

    @BeforeEach
    void setUp() {
        client = new TestClient();
        props = new HashMap<>();
        props.put("mqttHost", "broker.example");
        props.put("mqttPort", 1883);
        props.put("clientId", "cid");
        config = mock(ConnectorConfiguration.class);
        when(config.getProperties()).thenReturn(props);
        when(config.getEnabled()).thenReturn(true);
        state = mock(ConnectionStateManager.class);
        blocking = mock(Mqtt5BlockingClient.class, RETURNS_DEEP_STUBS);
        async = mock(Mqtt5AsyncClient.class, RETURNS_DEEP_STUBS);
        when(blocking.toAsync()).thenReturn(async);
        ReflectionTestUtils.setField(client, "tenant", "t1");
        ReflectionTestUtils.setField(client, "connectorName", "mqtt5");
        ReflectionTestUtils.setField(client, "connectorConfiguration", config);
        ReflectionTestUtils.setField(client, "connectionStateManager", state);
    }

    private void useMockClient(boolean connected) {
        ReflectionTestUtils.setField(client, "mqttClient", blocking);
        when(blocking.getState()).thenReturn(connected ? MqttClientState.CONNECTED : MqttClientState.DISCONNECTED);
        when(state.isConnected()).thenReturn(connected);
    }

    private MqttClientConfig builtConfig() {
        client.buildMqttClient();
        Mqtt5BlockingClient built = (Mqtt5BlockingClient) ReflectionTestUtils.getField(client, "mqttClient");
        return (MqttClientConfig) built.getConfig();
    }

    // ---- client configuration ----------------------------------------------------------------

    @Test
    void clientIsBuiltFromHostPortAndClientIdWithTheTestSuffix() {
        ReflectionTestUtils.setField(client, "additionalSubscriptionIdTest", "_test");

        MqttClientConfig cfg = builtConfig();

        assertEquals("broker.example", cfg.getServerHost());
        assertEquals(1883, cfg.getServerPort());
        assertEquals("cid_test", cfg.getClientIdentifier().orElseThrow().toString());
        assertTrue(client.cleanSession, "cleanSession defaults to true");
        assertFalse(cfg.getSimpleAuth().isPresent());
        assertFalse(cfg.getTransportConfig().getSslConfig().isPresent());
        assertFalse(cfg.getTransportConfig().getWebSocketConfig().isPresent());
    }

    @Test
    void credentialsAndCleanSessionAreTakenFromTheProperties() {
        props.put("user", "bob");
        props.put("password", "secret");
        props.put("cleanSession", false);

        MqttClientConfig cfg = builtConfig();

        assertEquals("bob", cfg.getSimpleAuth().orElseThrow().getUsername().orElseThrow().toString());
        assertEquals("secret", StandardCharsets.UTF_8.decode(
                cfg.getSimpleAuth().orElseThrow().getPassword().orElseThrow()).toString());
        assertFalse(client.cleanSession);
    }

    @Test
    void usernameWithoutPasswordSendsNoPassword() {
        props.put("user", "bob");

        MqttClientConfig cfg = builtConfig();

        assertTrue(cfg.getSimpleAuth().orElseThrow().getPassword().isEmpty());
    }

    @Test
    void secureProtocolEnablesTlsAndWebSocketProtocolEnablesWebSocketWithPath() {
        props.put("protocol", "mqtts://");
        assertTrue(builtConfig().getTransportConfig().getSslConfig().isPresent());

        props.put("protocol", "wss://");
        props.put("serverPath", "/mqtt");
        MqttClientConfig cfg = builtConfig();
        assertTrue(cfg.getTransportConfig().getSslConfig().isPresent());
        assertEquals("mqtt", cfg.getTransportConfig().getWebSocketConfig().orElseThrow().getServerPath());

        props.put("protocol", "ws://");
        cfg = builtConfig();
        assertFalse(cfg.getTransportConfig().getSslConfig().isPresent());
        assertTrue(cfg.getTransportConfig().getWebSocketConfig().isPresent());
    }

    // ---- disconnect listener -----------------------------------------------------------------

    /** Fires the disconnect listener of the client that buildMqttClient() created. */
    private void fireDisconnected() {
        MqttClientConfig cfg = builtConfig();
        MqttClientDisconnectedContext ctx = mock(MqttClientDisconnectedContext.class);
        when(ctx.getCause()).thenReturn(new RuntimeException("link lost"));
        for (MqttClientDisconnectedListener l : cfg.getDisconnectedListeners()) {
            l.onDisconnected(ctx);
        }
    }

    private boolean reconnectDue() {
        return client.reconnectBackoff.isDue(System.currentTimeMillis());
    }

    @Test
    void unexpectedDropOfAConnectedClientIsReportedAndScheduledForReconnect() {
        when(state.isConnected()).thenReturn(true);
        client.reconnectBackoff.holdWhileConnected();
        assertFalse(reconnectDue());

        fireDisconnected();

        assertTrue(reconnectDue());
        verify(state).setConnected(eq(false), any(Throwable.class));
    }

    @Test
    void dropAfterOurOwnDisconnectIsNotReportedTwiceAndNotRetried() {
        when(state.isConnected()).thenReturn(true);
        client.reconnectBackoff.holdWhileConnected();
        client.beginIntentionalDisconnect();

        fireDisconnected();

        assertFalse(reconnectDue());
        verify(state, never()).setConnected(anyBoolean(), any(Throwable.class));
    }

    @Test
    void dropOfASupersededClientDoesNotTriggerAReconnect() {
        when(state.isConnected()).thenReturn(true);
        MqttClientConfig cfg = builtConfig();
        client.reconnectBackoff.holdWhileConnected();
        ((java.util.concurrent.atomic.AtomicLong) ReflectionTestUtils.getField(client, "connectGeneration"))
                .incrementAndGet(); // a newer connect() replaced this client
        MqttClientDisconnectedContext ctx = mock(MqttClientDisconnectedContext.class);
        when(ctx.getCause()).thenReturn(new RuntimeException("old"));

        cfg.getDisconnectedListeners().forEach(l -> l.onDisconnected(ctx));

        assertFalse(reconnectDue());
    }

    @Test
    void dropOfAClientThatWasNeverConnectedOrIsDisabledDoesNotTriggerAReconnect() {
        client.reconnectBackoff.holdWhileConnected();
        when(state.isConnected()).thenReturn(false);
        fireDisconnected();
        assertFalse(reconnectDue());

        when(state.isConnected()).thenReturn(true);
        when(config.getEnabled()).thenReturn(false);
        fireDisconnected();
        assertFalse(reconnectDue());
    }

    @Test
    void connectedListenerHoldsTheHousekeepingBackoffAndMarksTheStateConnected() {
        MqttClientConfig cfg = builtConfig();
        client.reconnectBackoff.retryNow();
        assertTrue(reconnectDue());

        cfg.getConnectedListeners().forEach(l -> l.onConnected(null));

        assertFalse(reconnectDue());
        verify(state).setConnected(true);
    }

    // ---- connect -----------------------------------------------------------------------------

    @SuppressWarnings("unchecked")
    private Mqtt5ConnectBuilder.Send<Mqtt5ConnAck> connectBuilder(Mqtt5ConnAckReasonCode code, boolean sessionPresent) {
        Mqtt5ConnAck ack = mock(Mqtt5ConnAck.class);
        when(ack.getReasonCode()).thenReturn(code);
        when(ack.isSessionPresent()).thenReturn(sessionPresent);
        Mqtt5ConnectBuilder.Send<Mqtt5ConnAck> send = mock(Mqtt5ConnectBuilder.Send.class, RETURNS_SELF);
        doReturn(ack).when(send).send();
        when(blocking.connectWith()).thenReturn(send);
        // like the real state manager: once reported connected, the retry loop sees it and stops
        doAnswer(inv -> {
            when(state.isConnected()).thenReturn(true);
            return null;
        }).when(state).setConnected(true);
        return send;
    }

    @Test
    void successfulConnectUsesConfiguredCleanStartAndReportsConnected() {
        useMockClient(false);
        client.cleanSession = false;
        Mqtt5ConnectBuilder.Send<Mqtt5ConnAck> send = connectBuilder(Mqtt5ConnAckReasonCode.SUCCESS, true);

        client.connectMqttWithRetry();

        verify(send).cleanStart(false);
        verify(send).keepAlive(60);
        verify(send, never()).willPublish(any(Mqtt5Publish.class));
        verify(state).setConnected(true);
        verify(state).updateStatus(ConnectorStatus.CONNECTED, true, true);
    }

    @Test
    void sparkplugHostConnectsWithADeathCertificateAsRetainedWill() throws Exception {
        useMockClient(false);
        client.isSparkplugHost = true;
        client.sparkplugCertificateManager = new SparkplugCertificateManager("t1", "host-A", new ObjectMapper(),
                mock(SparkplugCertificateManager.SparkplugPublisher.class));
        Mqtt5ConnectBuilder.Send<Mqtt5ConnAck> send = connectBuilder(Mqtt5ConnAckReasonCode.SUCCESS, false);

        client.connectMqttWithRetry();

        ArgumentCaptor<Mqtt5Publish> will = ArgumentCaptor.forClass(Mqtt5Publish.class);
        verify(send).willPublish(will.capture());
        assertEquals("spBv1.0/STATE/host-A", will.getValue().getTopic().toString());
        assertEquals(MqttQos.AT_LEAST_ONCE, will.getValue().getQos());
        assertTrue(will.getValue().isRetain());
        assertTrue(new String(will.getValue().getPayloadAsBytes(), StandardCharsets.UTF_8)
                .contains("\"online\":false"));
        verify(state).setConnected(true);
    }

    @Test
    void brokerRefusalIsNotReportedAsConnectedAndAnInterruptedRetryStops() {
        useMockClient(false);
        Mqtt5ConnectBuilder.Send<Mqtt5ConnAck> send = connectBuilder(Mqtt5ConnAckReasonCode.NOT_AUTHORIZED, false);
        // After the first failure the loop would sleep 10 s before retrying; an interrupt (shutdown) ends it instead.
        doReturn(null).when(send).send();
        Mqtt5ConnAck refused = mock(Mqtt5ConnAck.class);
        when(refused.getReasonCode()).thenAnswer(inv -> {
            Thread.currentThread().interrupt();
            return Mqtt5ConnAckReasonCode.NOT_AUTHORIZED;
        });
        doReturn(refused).when(send).send();

        try {
            client.connectMqttWithRetry();
        } finally {
            assertTrue(Thread.interrupted(), "interrupt flag must be preserved for the caller; clearing it here");
        }

        verify(send).send();
        verify(state, never()).setConnected(true);
        verify(state, never()).updateStatus(eq(ConnectorStatus.CONNECTED), anyBoolean(), anyBoolean());
    }

    @Test
    void noConnectAttemptWhenAlreadyConnectedOrNotAllowedOrClientTornDown() {
        useMockClient(true);
        client.connectMqttWithRetry();
        verify(blocking, never()).connectWith();

        when(state.isConnected()).thenReturn(false);
        client.shouldConnect = false;
        client.connectMqttWithRetry();
        verify(blocking, never()).connectWith();

        client.shouldConnect = true;
        ReflectionTestUtils.setField(client, "mqttClient", null);
        client.connectMqttWithRetry();
        verify(state, never()).setConnected(true);
    }

    // ---- subscribe / unsubscribe -------------------------------------------------------------

    @Test
    void subscribeWhileDisconnectedFails() {
        useMockClient(false);

        assertThrows(ConnectorException.class, () -> client.subscribe("a/#", Qos.AT_LEAST_ONCE));
        verify(blocking, never()).toAsync();
    }

    @Test
    void subscribeUsesTopicAndQosAndAnnouncesTheSubscriptionOnceTheBrokerAcknowledged() throws Exception {
        useMockClient(true);
        MQTT5Callback callback = mock(MQTT5Callback.class);
        ReflectionTestUtils.setField(client, "mqttCallback", callback);
        CompletableFuture<Mqtt5SubAck> ack = new CompletableFuture<>();
        when(async.subscribeWith().topicFilter("a/#").qos(MqttQos.AT_LEAST_ONCE).callback(callback)
                .manualAcknowledgement(true).send()).thenReturn(ack);

        client.subscribe("a/#", Qos.AT_LEAST_ONCE);
        assertTrue(client.subscriptionEvents.isEmpty(), "nothing is announced before the SUBACK");

        Mqtt5SubAck subAck = mock(Mqtt5SubAck.class);
        when(subAck.getReasonCodes()).thenReturn(com.hivemq.client.internal.util.collections.ImmutableList.of());
        ack.complete(subAck);

        assertEquals(List.of("Subscribed:a/#"), client.subscriptionEvents);
    }

    @Test
    void failedSubscribeIsNotAnnounced() throws Exception {
        useMockClient(true);
        MQTT5Callback callback = mock(MQTT5Callback.class);
        ReflectionTestUtils.setField(client, "mqttCallback", callback);
        CompletableFuture<Mqtt5SubAck> ack = new CompletableFuture<>();
        when(async.subscribeWith().topicFilter("a").qos(MqttQos.AT_MOST_ONCE).callback(callback)
                .manualAcknowledgement(true).send()).thenReturn(ack);

        client.subscribe("a", Qos.AT_MOST_ONCE);
        ack.completeExceptionally(new RuntimeException("refused"));

        assertTrue(client.subscriptionEvents.isEmpty());
    }

    @Test
    void unsubscribeSendsTheTopicFilterAndAnnouncesAfterTheAck() throws Exception {
        useMockClient(true);
        CompletableFuture<com.hivemq.client.mqtt.mqtt5.message.unsubscribe.unsuback.Mqtt5UnsubAck> ack =
                new CompletableFuture<>();
        ArgumentCaptor<Mqtt5Unsubscribe> sent = ArgumentCaptor.forClass(Mqtt5Unsubscribe.class);
        when(async.unsubscribe(sent.capture())).thenReturn(ack);

        client.unsubscribe("a/#");
        assertEquals("a/#", sent.getValue().getTopicFilters().get(0).toString());
        assertTrue(client.subscriptionEvents.isEmpty());

        var unsubAck = mock(com.hivemq.client.mqtt.mqtt5.message.unsubscribe.unsuback.Mqtt5UnsubAck.class);
        when(unsubAck.getReasonCodes()).thenReturn(com.hivemq.client.internal.util.collections.ImmutableList.of());
        ack.complete(unsubAck);
        assertEquals(List.of("Unsubscribed:a/#"), client.subscriptionEvents);
    }

    @Test
    void unsubscribeWhileDisconnectedDoesNothing() throws Exception {
        useMockClient(false);

        client.unsubscribe("a");
        client.unsubscribeMqttTopic("a");

        verify(blocking, never()).toAsync();
        verify(blocking, never()).unsubscribe(any(Mqtt5Unsubscribe.class));
    }

    @Test
    void synchronousUnsubscribeSendsTheTopicOnlyWhenConnected() {
        useMockClient(true);

        client.unsubscribeMqttTopic("x/y");

        ArgumentCaptor<Mqtt5Unsubscribe> sent = ArgumentCaptor.forClass(Mqtt5Unsubscribe.class);
        verify(blocking).unsubscribe(sent.capture());
        assertEquals("x/y", sent.getValue().getTopicFilters().get(0).toString());
    }

    // ---- disconnect / resources --------------------------------------------------------------

    @Test
    void disconnectOnlyDisconnectsAConnectedClientAndSwallowsErrors() {
        useMockClient(false);
        client.disconnectMqttClient();
        verify(blocking, never()).disconnect();

        when(blocking.getState()).thenReturn(MqttClientState.CONNECTED);
        client.disconnectMqttClient();
        verify(blocking).disconnect();

        doThrow(new IllegalStateException("already closed")).when(blocking).disconnect();
        client.disconnectMqttClient(); // must not throw
    }

    @Test
    void connectedStateFollowsTheUnderlyingClientAndResourcesAreReleased() {
        assertFalse(client.isMqttClientConnected(), "no client built yet");
        useMockClient(true);
        assertTrue(client.isMqttClientConnected());

        client.closeMqttResources();

        assertNull(ReflectionTestUtils.getField(client, "mqttClient"));
        assertNull(ReflectionTestUtils.getField(client, "mqttCallback"));
        assertFalse(client.isMqttClientConnected());
    }

    @Test
    void globalPublishHandlerIsRegisteredForRemainingMessagesOnlyOnceTheCallbackExists() {
        useMockClient(true);
        client.registerPreConnectPublishHandler();
        verify(async, never()).publishes(any(MqttGlobalPublishFilter.class), any(), anyBoolean());

        MQTT5Callback callback = mock(MQTT5Callback.class);
        ReflectionTestUtils.setField(client, "mqttCallback", callback);
        client.registerPreConnectPublishHandler();

        verify(async).publishes(MqttGlobalPublishFilter.REMAINING, callback, true);
    }

    // ---- Sparkplug transport -----------------------------------------------------------------

    @Test
    void sparkplugCertificateIsPublishedRetainedWithAtLeastOnce() throws Exception {
        useMockClient(true);

        client.createSparkplugPublisher().publishCertificate("spBv1.0/STATE/h", "{}".getBytes(StandardCharsets.UTF_8));

        ArgumentCaptor<Mqtt5Publish> sent = ArgumentCaptor.forClass(Mqtt5Publish.class);
        verify(blocking).publish(sent.capture());
        assertEquals("spBv1.0/STATE/h", sent.getValue().getTopic().toString());
        assertTrue(sent.getValue().isRetain());
        assertEquals(MqttQos.AT_LEAST_ONCE, sent.getValue().getQos());
        assertEquals("{}", new String(sent.getValue().getPayloadAsBytes(), StandardCharsets.UTF_8));
    }

    @Test
    void sparkplugCertificateCannotBePublishedWhileDisconnectedAndBrokerErrorsAreWrapped() {
        useMockClient(false);
        assertThrows(ConnectorException.class,
                () -> client.createSparkplugPublisher().publishCertificate("t", new byte[0]));
        verify(blocking, never()).publish(any(Mqtt5Publish.class));

        when(state.isConnected()).thenReturn(true);
        when(blocking.publish(any(Mqtt5Publish.class))).thenThrow(new IllegalStateException("io"));
        ConnectorException e = assertThrows(ConnectorException.class,
                () -> client.createSparkplugPublisher().publishCertificate("t", new byte[0]));
        assertEquals("Failed to publish Sparkplug certificate", e.getMessage());
    }

    // ---- misc --------------------------------------------------------------------------------

    @Test
    void connectionTestRequiresHostAndPortBeforeTouchingTheNetwork() {
        props.remove("mqttHost");
        ConnectionTestResult noHost = client.testConnection();
        assertFalse(noHost.success());
        assertEquals("mqttHost and mqttPort are required", noHost.message());

        props.put("mqttHost", "h");
        props.remove("mqttPort");
        assertFalse(client.testConnection().success());
    }

    @Test
    void specificationDescribesAnMqttFiveConnectorThatHoldsOutboundWhileDisconnected() {
        assertEquals("MQTT 5.0", client.createConnectorSpecification().getName());
        assertEquals(ConnectorType.MQTT, client.createConnectorSpecification().getConnectorType());
        assertTrue(client.holdsOutboundWhileDisconnected());
        assertTrue(client.supportsConnectionTest());
    }
}
