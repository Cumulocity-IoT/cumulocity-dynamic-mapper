/*
 * Copyright (c) 2022-2026 Cumulocity GmbH.
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package dynamic.mapper.notification.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.java_websocket.WebSocket;
import org.java_websocket.drafts.Draft;
import org.java_websocket.enums.ReadyState;
import org.java_websocket.exceptions.InvalidDataException;
import org.java_websocket.framing.CloseFrame;
import org.java_websocket.handshake.ClientHandshake;
import org.java_websocket.handshake.ServerHandshakeBuilder;
import org.java_websocket.server.WebSocketServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import com.cumulocity.microservice.subscription.service.MicroserviceSubscriptionsService;
import com.cumulocity.model.idtype.GId;
import com.cumulocity.rest.representation.identity.ExternalIDRepresentation;
import com.cumulocity.rest.representation.inventory.ManagedObjectRepresentation;
import com.cumulocity.rest.representation.reliable.notification.NotificationSubscriptionRepresentation;

import dynamic.mapper.configuration.ConnectorConfiguration;
import dynamic.mapper.connector.core.client.AConnectorClient;
import dynamic.mapper.connector.core.client.ConnectorType;
import dynamic.mapper.core.C8YAgent;
import dynamic.mapper.core.ConnectorStatusEventService;
import dynamic.mapper.core.ServiceRegistry;
import dynamic.mapper.model.status.ConnectorStatus;
import dynamic.mapper.notification.NotificationClientOperations;
import dynamic.mapper.notification.OutboundDispatcherRegistry;
import dynamic.mapper.notification.Utils;
import dynamic.mapper.notification.websocket.CustomWebSocketClient;
import dynamic.mapper.processor.outbound.OutboundMessageDispatcher;
import dynamic.mapper.util.TestWait;

/**
 * Behavior of {@link NotificationConnectionManager} against a real local WebSocket server: which token is
 * presented, what happens when it is rejected, which clients are opened, kept, replaced and closed per tenant.
 * Reconnect delays are not driven (the conflict retry sleeps for real and has no seam), the reconnect cycle is
 * invoked directly instead.
 */
@ExtendWith(MockitoExtension.class)
class NotificationConnectionManagerBehaviorTest {

    private static final String TENANT = "t1";
    private static final String OTHER_TENANT = "t2";

    /** Accepts or rejects the handshake by the token in the URL and records every token presented. */
    private static final class WsServer extends WebSocketServer {
        final List<String> requested = new CopyOnWriteArrayList<>();
        final Set<String> rejectedTokens = ConcurrentHashMap.newKeySet();
        final CountDownLatch started = new CountDownLatch(1);

        WsServer() {
            super(new InetSocketAddress("127.0.0.1", 0));
            setReuseAddr(true);
        }

        @Override
        public ServerHandshakeBuilder onWebsocketHandshakeReceivedAsServer(WebSocket conn, Draft draft,
                ClientHandshake request) throws InvalidDataException {
            String resource = request.getResourceDescriptor();
            String token = resource.substring(resource.indexOf("token=") + "token=".length());
            requested.add(token);
            if (rejectedTokens.contains(token)) {
                throw new InvalidDataException(CloseFrame.POLICY_VALIDATION, "rejected");
            }
            return super.onWebsocketHandshakeReceivedAsServer(conn, draft, request);
        }

        @Override
        public void onOpen(WebSocket conn, ClientHandshake handshake) {
        }

        @Override
        public void onClose(WebSocket conn, int code, String reason, boolean remote) {
        }

        @Override
        public void onMessage(WebSocket conn, String message) {
        }

        @Override
        public void onError(WebSocket conn, Exception ex) {
        }

        @Override
        public void onStart() {
            started.countDown();
        }
    }

    @Mock
    private MicroserviceSubscriptionsService subscriptionsService;
    @Mock
    private TokenManager tokenManager;
    @Mock
    private MqttPushManager mqttPushManager;
    @Mock
    private OutboundDispatcherRegistry dispatcherRegistry;
    @Mock
    private SubscriptionQueryService queryService;
    @Mock
    private ServiceRegistry serviceRegistry;
    @Mock
    private C8YAgent c8yAgent;
    @Mock
    private ConnectorStatusEventService statusEvents;
    @Mock
    private NotificationClientOperations clientOperations;

    private WsServer server;
    private NotificationConnectionManager manager;

    @BeforeEach
    void setUp() throws Exception {
        server = new WsServer();
        server.start();
        assertTrue(server.started.await(10, TimeUnit.SECONDS), "WebSocket server did not start");
        manager = new NotificationConnectionManager(subscriptionsService, tokenManager, mqttPushManager,
                dispatcherRegistry, queryService, serviceRegistry, statusEvents);
        manager.setClientOperations(clientOperations);
        ReflectionTestUtils.setField(manager, "baseUrl", "http://127.0.0.1:" + server.getPort());
        ReflectionTestUtils.setField(manager, "additionalSubscriptionIdTest", "");
        lenient().when(serviceRegistry.getC8yAgent()).thenReturn(c8yAgent);
    }

    @AfterEach
    void tearDown() throws Exception {
        // closes the clients, stops the reconnect scheduler, and (via removeTenant) the group cache thread
        manager.cleanup();
        manager.removeTenant(TENANT);
        manager.removeTenant(OTHER_TENANT);
        for (Object explorer : new ArrayList<>(explorerClients().values())) {
            ((CustomWebSocketClient) explorer).close();
        }
        explorerClients().clear();
        server.stop(2000);
    }

    // ---------------------------------------------------------------- helpers

    private OutboundMessageDispatcher dispatcher(String id, boolean enabled, ConnectorType type, boolean holds,
            boolean connected) {
        AConnectorClient connector = mock(AConnectorClient.class);
        lenient().when(connector.getConnectorIdentifier()).thenReturn(id);
        lenient().when(connector.getConnectorName()).thenReturn("name-" + id);
        lenient().when(connector.getConnectorType()).thenReturn(type);
        lenient().when(connector.holdsOutboundWhileDisconnected()).thenReturn(holds);
        lenient().when(connector.isConnected()).thenReturn(connected);
        ConnectorConfiguration configuration = mock(ConnectorConfiguration.class);
        lenient().when(configuration.getEnabled()).thenReturn(enabled);
        lenient().when(connector.getConnectorConfiguration()).thenReturn(configuration);
        OutboundMessageDispatcher dispatcher = mock(OutboundMessageDispatcher.class);
        lenient().when(dispatcher.getConnectorClient()).thenReturn(connector);
        return dispatcher;
    }

    private void registry(String tenant, OutboundMessageDispatcher... dispatchers) {
        Map<String, OutboundMessageDispatcher> map = new LinkedHashMap<>();
        for (OutboundMessageDispatcher d : dispatchers) {
            map.put(d.getConnectorClient().getConnectorIdentifier(), d);
        }
        when(dispatcherRegistry.getAll(tenant)).thenReturn(map);
    }

    private OutboundMessageDispatcher plainDispatcher(String id) {
        return dispatcher(id, true, ConnectorType.MQTT, false, true);
    }

    private static NotificationSubscriptionRepresentation subscriptionOf(String deviceId) {
        ManagedObjectRepresentation source = new ManagedObjectRepresentation();
        source.setId(GId.asGId(deviceId));
        NotificationSubscriptionRepresentation sub = new NotificationSubscriptionRepresentation();
        sub.setSource(source);
        return sub;
    }

    /** A token per subscription name: "tok-" + subscription. */
    private void tokensNamedAfterSubscription() {
        when(tokenManager.createToken(anyString(), anyString()))
                .thenAnswer(inv -> "tok-" + inv.<String>getArgument(0));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Map<String, CustomWebSocketClient>> deviceClients(String field) {
        return (Map<String, Map<String, CustomWebSocketClient>>) ReflectionTestUtils.getField(manager, field);
    }

    /** What initializeDeviceClient does before it opens anything (the maps are also created on demand). */
    private void seedDeviceMaps(String... tenants) {
        for (String tenant : tenants) {
            deviceClients("staticDeviceClients").computeIfAbsent(tenant, t -> new ConcurrentHashMap<>());
            deviceClients("dynamicDeviceClients").computeIfAbsent(tenant, t -> new ConcurrentHashMap<>());
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, CustomWebSocketClient> explorerClients() {
        return (Map<String, CustomWebSocketClient>) ReflectionTestUtils.getField(manager, "explorerDeviceClients");
    }

    @SuppressWarnings("unchecked")
    private Map<String, CustomWebSocketClient> singleClients(String field) {
        return (Map<String, CustomWebSocketClient>) ReflectionTestUtils.getField(manager, field);
    }

    @SuppressWarnings("unchecked")
    private Set<String> stringSet(String field) {
        return (Set<String>) ReflectionTestUtils.getField(manager, field);
    }

    private CustomWebSocketClient closedClient() {
        return mock(CustomWebSocketClient.class); // isOpen() is false by default
    }

    private void runCycleOnTenant(String tenant) {
        Mockito.doAnswer(inv -> {
            inv.<Runnable>getArgument(0).run();
            return null;
        }).when(subscriptionsService).runForEachTenant(any(Runnable.class));
        when(subscriptionsService.getTenant()).thenReturn(tenant);
        ReflectionTestUtils.invokeMethod(manager, "reconnectAllTenants");
    }

    // ---------------------------------------------------------------- device WebSockets: tokens

    @Test
    void aStaticDeviceSubscriptionOpensItsWebSocketWithAFreshTokenThatIsStored() {
        registry(TENANT, plainDispatcher("connA"));
        when(queryService.getNotificationSubscriptionForDevices(TENANT, null, Utils.STATIC_DEVICE_SUBSCRIPTION))
                .thenReturn(CompletableFuture.completedFuture(List.of(subscriptionOf("42"))));
        when(tokenManager.createToken(Utils.STATIC_DEVICE_SUBSCRIPTION,
                Utils.STATIC_DEVICE_SUBSCRIBER + "connA")).thenReturn("tok-fresh");
        ExternalIDRepresentation external = new ExternalIDRepresentation();
        external.setExternalId("dev-1");
        when(c8yAgent.resolveGlobalId2ExternalId(TENANT, GId.asGId("42"), null, false)).thenReturn(external);

        manager.initializeStaticDeviceClient(TENANT);

        assertEquals(List.of("tok-fresh"), server.requested);
        assertTrue(deviceClients("staticDeviceClients").get(TENANT).get("connA").isOpen());
        assertTrue(stringSet("failedDeviceConnects").isEmpty());
        verify(tokenManager).storeDeviceToken(TENANT, "connA_static", "tok-fresh");
        verify(mqttPushManager).activatePushConnectivity(TENANT, "dev-1");
    }

    @Test
    void aStoredTokenIsReusedWithoutCreatingANewOne() {
        registry(TENANT, plainDispatcher("connA"));
        when(queryService.getNotificationSubscriptionForDevices(TENANT, null, Utils.DYNAMIC_DEVICE_SUBSCRIPTION))
                .thenReturn(CompletableFuture.completedFuture(List.of(subscriptionOf("42"))));
        when(tokenManager.getDeviceToken(TENANT, "connA_dynamic")).thenReturn("tok-stored");

        manager.initializeDynamicDeviceClient(TENANT);

        assertEquals(List.of("tok-stored"), server.requested);
        assertTrue(deviceClients("dynamicDeviceClients").get(TENANT).get("connA").isOpen());
        verify(tokenManager, never()).createToken(anyString(), anyString());
    }

    @Test
    void aRejectedStoredTokenIsDroppedAndReplacedByAFreshOne() {
        registry(TENANT, plainDispatcher("connA"));
        when(queryService.getNotificationSubscriptionForDevices(TENANT, null, Utils.STATIC_DEVICE_SUBSCRIPTION))
                .thenReturn(CompletableFuture.completedFuture(List.of(subscriptionOf("42"))));
        when(tokenManager.getDeviceToken(TENANT, "connA_static")).thenReturn("tok-stale");
        when(tokenManager.createToken(eq(Utils.STATIC_DEVICE_SUBSCRIPTION), anyString())).thenReturn("tok-new");
        server.rejectedTokens.add("tok-stale");

        manager.initializeStaticDeviceClient(TENANT);

        assertEquals(List.of("tok-stale", "tok-new"), server.requested);
        assertTrue(deviceClients("staticDeviceClients").get(TENANT).get("connA").isOpen());
        InOrder order = Mockito.inOrder(tokenManager);
        order.verify(tokenManager).storeDeviceToken(TENANT, "connA_static", null);
        order.verify(tokenManager).storeDeviceToken(TENANT, "connA_static", "tok-new");
    }

    @Test
    void aConnectThatFailsIsRememberedAndRetriedByTheReconnectCycleUntilItWorks() {
        registry(TENANT, plainDispatcher("connA"));
        when(queryService.getNotificationSubscriptionForDevices(TENANT, null, Utils.STATIC_DEVICE_SUBSCRIPTION))
                .thenReturn(CompletableFuture.completedFuture(List.of(subscriptionOf("42"))));
        when(tokenManager.createToken(eq(Utils.STATIC_DEVICE_SUBSCRIPTION), anyString()))
                .thenReturn("tok-bad", "tok-good");
        server.rejectedTokens.add("tok-bad");

        manager.initializeStaticDeviceClient(TENANT);

        assertEquals(Set.of("t1|connA|static"), stringSet("failedDeviceConnects"));
        assertTrue(deviceClients("staticDeviceClients").get(TENANT).isEmpty());

        manager.retryFailedDeviceConnects(TENANT);

        assertTrue(stringSet("failedDeviceConnects").isEmpty());
        assertTrue(deviceClients("staticDeviceClients").get(TENANT).get("connA").isOpen());
        assertEquals(List.of("tok-bad", "tok-good"), server.requested);
    }

    @Test
    void noSubscriptionsMeansNoWebSocketAndNoToken() {
        when(queryService.getNotificationSubscriptionForDevices(TENANT, null, Utils.STATIC_DEVICE_SUBSCRIPTION))
                .thenReturn(CompletableFuture.completedFuture(List.of()));

        manager.initializeStaticDeviceClient(TENANT);

        assertTrue(server.requested.isEmpty());
        assertTrue(deviceClients("staticDeviceClients").get(TENANT).isEmpty());
    }

    @Test
    void anInterruptedSubscriptionQueryRestoresTheInterruptFlagAndOpensNothing() throws Exception {
        @SuppressWarnings("unchecked")
        CompletableFuture<List<NotificationSubscriptionRepresentation>> future = mock(CompletableFuture.class);
        when(future.get(30, TimeUnit.SECONDS)).thenThrow(new InterruptedException("stop"));
        when(queryService.getNotificationSubscriptionForDevices(TENANT, null, Utils.STATIC_DEVICE_SUBSCRIPTION))
                .thenReturn(future);

        manager.initializeStaticDeviceClient(TENANT);

        assertTrue(Thread.interrupted(), "the interrupt flag must be set again");
        assertTrue(server.requested.isEmpty());
    }

    @Test
    void aTimedOutSubscriptionQueryLeavesNoClient() throws Exception {
        @SuppressWarnings("unchecked")
        Future<List<NotificationSubscriptionRepresentation>> future = mock(CompletableFuture.class);
        when(future.get(30, TimeUnit.SECONDS)).thenThrow(new TimeoutException("slow"));
        when(queryService.getNotificationSubscriptionForDevices(TENANT, null, Utils.DYNAMIC_DEVICE_SUBSCRIPTION))
                .thenReturn((CompletableFuture<List<NotificationSubscriptionRepresentation>>) future);

        manager.initializeDynamicDeviceClient(TENANT);

        assertTrue(deviceClients("dynamicDeviceClients").get(TENANT).isEmpty());
        assertTrue(server.requested.isEmpty());
    }

    @Test
    void connectionsAreOpenedForBothKindsAndOnlyOnceWhileTheyStayOpen() {
        seedDeviceMaps(TENANT);
        registry(TENANT, plainDispatcher("connA"));
        tokensNamedAfterSubscription();

        manager.initializeConnectionsIfNeeded(TENANT);
        manager.initializeConnectionsIfNeeded(TENANT);

        assertEquals(Set.of("tok-" + Utils.STATIC_DEVICE_SUBSCRIPTION, "tok-" + Utils.DYNAMIC_DEVICE_SUBSCRIPTION),
                Set.copyOf(server.requested));
        assertEquals(2, server.requested.size(), "the second call must not reconnect open clients");
    }

    @Test
    void initializingConnectionsForATenantWithoutClientMapsTracksTheOpenClients() {
        // initializeConnectionsIfNeeded can run before initializeDeviceClient ever created the per-tenant maps:
        // the opened clients must still be tracked, and the connect must not be reported as failed.
        registry(TENANT, plainDispatcher("connA"));
        tokensNamedAfterSubscription();

        manager.initializeConnectionsIfNeeded(TENANT);

        assertEquals(Set.of(), stringSet("failedDeviceConnects"));
        assertEquals(Set.of("connA"), deviceClients("staticDeviceClients").get(TENANT).keySet());
        assertEquals(Set.of("connA"), deviceClients("dynamicDeviceClients").get(TENANT).keySet());
        assertTrue(deviceClients("staticDeviceClients").get(TENANT).get("connA").isOpen());
        assertEquals(2, server.requested.size());

        // and a second call finds the tracked open clients instead of reconnecting
        manager.initializeConnectionsIfNeeded(TENANT);
        assertEquals(2, server.requested.size(), "open clients are reused");
    }

    @Test
    void disabledTestAndBrokenDispatchersGetNoWebSocket() {
        seedDeviceMaps(TENANT);
        registry(TENANT,
                dispatcher("disabled", false, ConnectorType.MQTT, false, true),
                dispatcher("test", true, ConnectorType.TEST, false, true),
                plainDispatcher("real"));
        tokensNamedAfterSubscription();

        manager.initializeConnectionsIfNeeded(TENANT);

        assertEquals(Set.of("real"), deviceClients("staticDeviceClients").get(TENANT).keySet());
        assertEquals(Set.of("real"), deviceClients("dynamicDeviceClients").get(TENANT).keySet());
    }

    @Test
    void aConnectorWhoseBrokerIsDownIsPausedInsteadOfConsuming() {
        registry(TENANT, dispatcher("connA", true, ConnectorType.MQTT, true, false));

        manager.initializeConnectionsIfNeeded(TENANT);

        assertEquals(Set.of("t1|connA"), stringSet("pausedConnectors"));
        assertTrue(server.requested.isEmpty());
        verify(tokenManager, never()).createToken(anyString(), anyString());
    }

    @Test
    void noDispatchersMeansNothingIsOpened() {
        when(dispatcherRegistry.getAll(TENANT)).thenReturn(Map.of());

        manager.initializeConnectionsIfNeeded(TENANT);

        assertTrue(server.requested.isEmpty());
    }

    @Test
    void aFirstSubscriptionOpensTheDeviceWebSocketsFromScratch() {
        seedDeviceMaps(TENANT);
        registry(TENANT, plainDispatcher("connA"));
        tokensNamedAfterSubscription();

        manager.reconnectStaticDeviceClientsForNewSubscription(TENANT);

        assertEquals(List.of("tok-" + Utils.STATIC_DEVICE_SUBSCRIPTION), server.requested);
        assertTrue(deviceClients("staticDeviceClients").get(TENANT).get("connA").isOpen());
        assertNull(deviceClients("dynamicDeviceClients").get(TENANT).get("connA"), "only the static kind was asked for");
    }

    @Test
    void aBrokerThatIsUpAgainResumesItsDeviceWebSocketsOnlyWhenItsLifecycleIsDone() {
        seedDeviceMaps(TENANT);
        OutboundMessageDispatcher dispatcher = dispatcher("connA", true, ConnectorType.MQTT, true, true);
        AConnectorClient connector = dispatcher.getConnectorClient();
        registry(TENANT, dispatcher);
        tokensNamedAfterSubscription();
        stringSet("pausedConnectors").add("t1|connA");

        when(connector.isLifecycleInProgress()).thenReturn(true);
        manager.syncConnectorAvailability(TENANT);
        assertEquals(Set.of("t1|connA"), stringSet("pausedConnectors"), "still deploying: stays paused");
        assertTrue(server.requested.isEmpty());

        when(connector.isLifecycleInProgress()).thenReturn(false);
        manager.syncConnectorAvailability(TENANT);

        assertTrue(stringSet("pausedConnectors").isEmpty());
        assertEquals(2, server.requested.size(), "static and dynamic WebSocket opened again");
        assertTrue(deviceClients("staticDeviceClients").get(TENANT).get("connA").isOpen());
        assertTrue(deviceClients("dynamicDeviceClients").get(TENANT).get("connA").isOpen());
    }

    @Test
    void disconnectingOneTenantLeavesTheClientsOfAnotherTenantOpen() {
        seedDeviceMaps(TENANT, OTHER_TENANT);
        registry(TENANT, plainDispatcher("connA"));
        registry(OTHER_TENANT, plainDispatcher("connB"));
        tokensNamedAfterSubscription();
        manager.initializeConnectionsIfNeeded(TENANT);
        manager.initializeConnectionsIfNeeded(OTHER_TENANT);
        CustomWebSocketClient first = deviceClients("staticDeviceClients").get(TENANT).get("connA");
        CustomWebSocketClient second = deviceClients("staticDeviceClients").get(OTHER_TENANT).get("connB");

        manager.disconnect(TENANT);

        TestWait.until(first::isClosed, "tenant 1 socket closed");
        assertTrue(deviceClients("staticDeviceClients").get(TENANT).isEmpty());
        assertTrue(second.isOpen());
        assertEquals(Set.of("connB"), deviceClients("staticDeviceClients").get(OTHER_TENANT).keySet());
        verify(statusEvents).sendNotificationLifecycle(TENANT, ConnectorStatus.DISCONNECTED, null);
        verify(statusEvents, never()).sendNotificationLifecycle(OTHER_TENANT, ConnectorStatus.DISCONNECTED, null);
    }

    // ---------------------------------------------------------------- management and cache inventory

    @Test
    void theManagementAndTheCacheInventoryWebSocketsAreOpenedAndReportOpen() {
        NotificationSubscriptionRepresentation group = subscriptionOf("7");
        when(queryService.getNotificationSubscriptionForDeviceGroup(TENANT, null, null))
                .thenReturn(CompletableFuture.completedFuture(List.of(group)));
        when(c8yAgent.getManagedObjectForId(TENANT, "7", false)).thenReturn(new ManagedObjectRepresentation());
        tokensNamedAfterSubscription();

        manager.initializeManagementClient(TENANT);

        assertEquals(Set.of("tok-" + Utils.MANAGEMENT_SUBSCRIPTION, "tok-" + Utils.CACHE_INVENTORY_SUBSCRIPTION),
                Set.copyOf(server.requested));
        assertTrue(singleClients("managementClients").get(TENANT).isOpen());
        assertTrue(singleClients("cacheInventoryClients").get(TENANT).isOpen());
        TestWait.until(() -> Mockito.mockingDetails(clientOperations).getInvocations().size() >= 2,
                "both callbacks reported open");
        verify(clientOperations).setManagementConnectionStatus(TENANT, 200);
        verify(clientOperations).setCacheInventoryConnectionStatus(TENANT, 200);
        verify(tokenManager).storeManagementToken(eq(TENANT), eq("tok-" + Utils.MANAGEMENT_SUBSCRIPTION));
        verify(tokenManager).storeCacheInventoryToken(eq(TENANT), eq("tok-" + Utils.CACHE_INVENTORY_SUBSCRIPTION));
    }

    @Test
    void whenBothManagementClientsAreOpenInitializingAgainDoesNothing() {
        when(queryService.getNotificationSubscriptionForDeviceGroup(TENANT, null, null))
                .thenReturn(CompletableFuture.completedFuture(List.of()));
        tokensNamedAfterSubscription();
        manager.initializeManagementClient(TENANT);
        CustomWebSocketClient management = singleClients("managementClients").get(TENANT);
        int connections = server.requested.size();

        manager.initializeManagementClient(TENANT);

        assertEquals(connections, server.requested.size());
        assertSame(management, singleClients("managementClients").get(TENANT));
    }

    @Test
    void rejectedStoredManagementAndCacheTokensAreReplacedByFreshOnes() {
        when(queryService.getNotificationSubscriptionForDeviceGroup(TENANT, null, null))
                .thenReturn(CompletableFuture.completedFuture(List.of()));
        when(tokenManager.getManagementToken(TENANT)).thenReturn("m-stale");
        when(tokenManager.getCacheInventoryToken(TENANT)).thenReturn("c-stale");
        when(tokenManager.createToken(eq(Utils.MANAGEMENT_SUBSCRIPTION), anyString())).thenReturn("m-new");
        when(tokenManager.createToken(eq(Utils.CACHE_INVENTORY_SUBSCRIPTION), anyString())).thenReturn("c-new");
        server.rejectedTokens.addAll(Set.of("m-stale", "c-stale"));

        manager.initializeManagementClient(TENANT);

        assertEquals(Set.of("m-stale", "c-stale", "m-new", "c-new"), Set.copyOf(server.requested));
        assertTrue(singleClients("managementClients").get(TENANT).isOpen());
        assertTrue(singleClients("cacheInventoryClients").get(TENANT).isOpen());
        verify(tokenManager).storeManagementToken(TENANT, null);
        verify(tokenManager).storeManagementToken(TENANT, "m-new");
        verify(tokenManager).storeCacheInventoryToken(TENANT, null);
        verify(tokenManager).storeCacheInventoryToken(TENANT, "c-new");
    }

    @Test
    void anInterruptedManagementInitDropsItsCallbacksAndKeepsTheInterruptFlag() throws Exception {
        @SuppressWarnings("unchecked")
        CompletableFuture<List<NotificationSubscriptionRepresentation>> future = mock(CompletableFuture.class);
        when(future.get(30, TimeUnit.SECONDS)).thenThrow(new InterruptedException("stop"));
        when(queryService.getNotificationSubscriptionForDeviceGroup(TENANT, null, null)).thenReturn(future);

        manager.initializeManagementClient(TENANT);

        assertTrue(Thread.interrupted());
        assertTrue(((Map<?, ?>) ReflectionTestUtils.getField(manager, "managementCallbacks")).isEmpty());
        assertTrue(((Map<?, ?>) ReflectionTestUtils.getField(manager, "cacheInventoryCallbacks")).isEmpty());
        assertTrue(singleClients("managementClients").isEmpty());
    }

    // ---------------------------------------------------------------- reconnect cycle

    @Test
    void aSuccessfulCycleReportsConnected() {
        runCycleOnTenant(TENANT);

        verify(statusEvents).sendNotificationLifecycle(TENANT, ConnectorStatus.CONNECTED, null);
    }

    @Test
    void aCycleThatFailsReportsFailedWithTheMessageAndDoesNotThrow() {
        stringSet("failedDeviceConnects").add("t1|connA|static");
        when(queryService.getNotificationSubscriptionForDevices(TENANT, null, Utils.STATIC_DEVICE_SUBSCRIPTION))
                .thenThrow(new IllegalStateException("registry gone"));

        runCycleOnTenant(TENANT);

        verify(statusEvents).sendNotificationLifecycle(TENANT, ConnectorStatus.FAILED, "registry gone");
        verify(statusEvents, never()).sendNotificationLifecycle(TENANT, ConnectorStatus.CONNECTED, null);
    }

    @Test
    void aClosedManagementClientIsReconnectedInPlace() {
        CustomWebSocketClient management = closedClient();
        when(management.getReadyState()).thenReturn(ReadyState.CLOSED);
        singleClients("managementClients").put(TENANT, management);

        runCycleOnTenant(TENANT);

        verify(management).reconnect();
        assertSame(management, singleClients("managementClients").get(TENANT));
    }

    @Test
    void aManagementClientWithAnExpiredTokenIsReplacedByANewConnection() {
        CustomWebSocketClient management = closedClient();
        when(management.getReadyState()).thenReturn(ReadyState.CLOSED);
        singleClients("managementClients").put(TENANT, management);
        manager.setManagementConnectionStatus(TENANT, 401);
        when(queryService.getNotificationSubscriptionForDeviceGroup(TENANT, null, null))
                .thenReturn(CompletableFuture.completedFuture(List.of()));
        tokensNamedAfterSubscription();

        runCycleOnTenant(TENANT);

        verify(management, never()).reconnect();
        assertNotSame(management, singleClients("managementClients").get(TENANT));
        assertTrue(singleClients("managementClients").get(TENANT).isOpen());
    }

    @Test
    void aClosedCacheInventoryClientIsReconnectedInPlaceAndANeverConnectedOneIsReinitialized() {
        CustomWebSocketClient cache = closedClient();
        when(cache.getReadyState()).thenReturn(ReadyState.CLOSED);
        singleClients("cacheInventoryClients").put(TENANT, cache);

        runCycleOnTenant(TENANT);

        verify(cache).reconnect();

        CustomWebSocketClient neverConnected = closedClient();
        when(neverConnected.getReadyState()).thenReturn(ReadyState.NOT_YET_CONNECTED);
        singleClients("cacheInventoryClients").put(TENANT, neverConnected);
        when(queryService.getNotificationSubscriptionForDeviceGroup(TENANT, null, null))
                .thenReturn(CompletableFuture.completedFuture(List.of()));
        tokensNamedAfterSubscription();

        runCycleOnTenant(TENANT);

        verify(neverConnected, never()).reconnect();
        assertTrue(singleClients("cacheInventoryClients").get(TENANT).isOpen());
    }

    // ---------------------------------------------------------------- explorer sessions

    private static final String SESSION = "0123abcd-4567-89ef-0123-456789abcdef";
    private static final String SESSION_NAME = Utils.EXPLORER_DEVICE_SUBSCRIBER + "0123abcd456789ef0123456789abcdef";

    private void callForTenantRunsTheCallable() {
        lenient().when(subscriptionsService.callForTenant(eq(TENANT), any(Callable.class))).thenAnswer(inv -> {
            return inv.<Callable<?>>getArgument(1).call();
        });
    }

    @Test
    void anExplorerSessionOpensItsOwnWebSocketAndIsClosedAndUnsubscribedAgain() {
        registry(TENANT, plainDispatcher("connA"));
        callForTenantRunsTheCallable();
        when(tokenManager.createToken(Utils.EXPLORER_DEVICE_SUBSCRIPTION, SESSION_NAME)).thenReturn("tok-exp");
        when(tokenManager.unsubscribeBySubscriberName(Utils.EXPLORER_DEVICE_SUBSCRIPTION, SESSION_NAME))
                .thenReturn(true);
        List<String> issues = new ArrayList<>();

        String result = manager.initializeExplorerDeviceClient(TENANT, SESSION, issues::add);

        assertNull(result);
        assertEquals(List.of("tok-exp"), server.requested);
        assertEquals(Arrays.asList((String) null), issues, "an open socket reports no issue");
        CustomWebSocketClient client = explorerClients().get(SESSION);
        assertTrue(client.isOpen());
        assertEquals(Set.of(SESSION_NAME), manager.getActiveExplorerSubscriberNames());
        assertTrue(manager.isOwnExplorerSubscriberName(SESSION_NAME));

        manager.closeExplorerDeviceClient(SESSION);

        TestWait.until(client::isClosed, "explorer socket closed");
        assertTrue(explorerClients().isEmpty());
        assertTrue(manager.getActiveExplorerSubscriberNames().isEmpty());
        verify(tokenManager).unsubscribeBySubscriberName(Utils.EXPLORER_DEVICE_SUBSCRIPTION, SESSION_NAME);
    }

    @Test
    void anExplorerSessionPrefersANonTestDispatcher() {
        OutboundMessageDispatcher test = dispatcher("test", true, ConnectorType.TEST, false, true);
        OutboundMessageDispatcher real = plainDispatcher("real");
        registry(TENANT, test, real);
        callForTenantRunsTheCallable();
        when(tokenManager.createToken(anyString(), anyString())).thenReturn("tok-exp");

        assertNull(manager.initializeExplorerDeviceClient(TENANT, SESSION, issue -> { }));

        verify(real.getConnectorClient()).getConnectorName();
        verify(test.getConnectorClient(), never()).getConnectorName();
    }

    @Test
    void anExplorerSessionFallsBackToATestDispatcherWhenItIsTheOnlyOne() {
        OutboundMessageDispatcher test = dispatcher("test", true, ConnectorType.TEST, false, true);
        registry(TENANT, test);
        callForTenantRunsTheCallable();
        when(tokenManager.createToken(anyString(), anyString())).thenReturn("tok-exp");

        assertNull(manager.initializeExplorerDeviceClient(TENANT, SESSION, issue -> { }));

        assertTrue(explorerClients().get(SESSION).isOpen());
    }

    @Test
    void anExplorerSessionWithoutAnyConnectorIsToldWhy() {
        when(dispatcherRegistry.getAll(TENANT)).thenReturn(Map.of());

        String result = manager.initializeExplorerDeviceClient(TENANT, SESSION, issue -> { });

        assertEquals("No outbound connector is available, so notifications cannot be received.", result);
        assertTrue(manager.getActiveExplorerSubscriberNames().isEmpty());
    }

    @Test
    void anExplorerSessionWithOnlyDisabledConnectorsIsToldWhy() {
        registry(TENANT, dispatcher("off", false, ConnectorType.MQTT, false, true));

        String result = manager.initializeExplorerDeviceClient(TENANT, SESSION, issue -> { });

        assertEquals("No valid outbound connector is available, so notifications cannot be received.", result);
    }

    @Test
    void anExplorerSessionWhoseTokenIsRejectedReportsAReasonAndKeepsTheSubscriberForCleanup() {
        registry(TENANT, plainDispatcher("connA"));
        callForTenantRunsTheCallable();
        when(tokenManager.createToken(anyString(), anyString())).thenReturn("tok-no");
        server.rejectedTokens.add("tok-no");

        String result = manager.initializeExplorerDeviceClient(TENANT, SESSION, issue -> { });

        assertTrue(result.startsWith("The Notification 2.0 WebSocket could not be opened: "), result);
        assertTrue(explorerClients().isEmpty());
        // the subscriber exists on the platform from the token on: it must stay known so it can be deleted
        assertEquals(Set.of(SESSION_NAME), manager.getActiveExplorerSubscriberNames());
    }

    @Test
    void anExplorerSessionWhoseTokenCannotBeCreatedReportsTheMessage() {
        registry(TENANT, plainDispatcher("connA"));
        callForTenantRunsTheCallable();
        when(tokenManager.createToken(anyString(), anyString())).thenThrow(new IllegalStateException("no quota"));

        String result = manager.initializeExplorerDeviceClient(TENANT, SESSION, issue -> { });

        assertEquals("The Notification 2.0 WebSocket could not be opened: no quota", result);
    }

    @Test
    void openingTheSameExplorerSessionAgainClosesTheOldSocket() {
        registry(TENANT, plainDispatcher("connA"));
        callForTenantRunsTheCallable();
        when(tokenManager.createToken(anyString(), anyString())).thenReturn("tok-exp");
        manager.initializeExplorerDeviceClient(TENANT, SESSION, issue -> { });
        CustomWebSocketClient first = explorerClients().get(SESSION);

        assertNull(manager.initializeExplorerDeviceClient(TENANT, SESSION, issue -> { }));

        CustomWebSocketClient second = explorerClients().get(SESSION);
        assertNotSame(first, second);
        TestWait.until(first::isClosed, "the replaced socket is closed");
        assertTrue(second.isOpen());
    }

    @Test
    void aFailedUnsubscribeOfAnExplorerSessionStillForgetsTheSession() {
        registry(TENANT, plainDispatcher("connA"));
        callForTenantRunsTheCallable();
        when(tokenManager.createToken(anyString(), anyString())).thenReturn("tok-exp");
        when(tokenManager.unsubscribeBySubscriberName(anyString(), anyString()))
                .thenThrow(new IllegalStateException("platform down"));
        manager.initializeExplorerDeviceClient(TENANT, SESSION, issue -> { });

        manager.closeExplorerDeviceClient(SESSION);

        assertTrue(explorerClients().isEmpty());
        assertTrue(manager.getActiveExplorerSubscriberNames().isEmpty());
    }

    @Test
    void closingAnUnknownExplorerSessionDoesNothing() {
        manager.closeExplorerDeviceClient("unknown");

        Mockito.verifyNoInteractions(tokenManager);
    }

    @Test
    void onlyExplorerSubscribersOfThisInstanceAreRecognized() {
        String base = Utils.EXPLORER_DEVICE_SUBSCRIBER;
        String hex = "0123abcd456789ef0123456789abcdef";
        assertTrue(manager.isOwnExplorerSubscriberName(base + hex));
        assertFalse(manager.isOwnExplorerSubscriberName(base + hex + "-local"), "another instance's suffix");
        assertFalse(manager.isOwnExplorerSubscriberName(base + "short"));
        assertFalse(manager.isOwnExplorerSubscriberName("Other" + hex + "xxxxxxxxxxxxxxxxxxxxxx"));
        assertFalse(manager.isOwnExplorerSubscriberName(null));

        ReflectionTestUtils.setField(manager, "additionalSubscriptionIdTest", "-local");
        assertTrue(manager.isOwnExplorerSubscriberName(base + hex + "-local"));
        assertFalse(manager.isOwnExplorerSubscriberName(base + hex), "this instance has a suffix");
    }

    @Test
    void theCycleReconnectsOnlyClosedExplorerSocketsOfItsOwnTenant() {
        CustomWebSocketClient lost = closedClient();
        when(lost.getReadyState()).thenReturn(ReadyState.CLOSED);
        CustomWebSocketClient neverConnected = closedClient();
        when(neverConnected.getReadyState()).thenReturn(ReadyState.NOT_YET_CONNECTED);
        CustomWebSocketClient otherTenant = closedClient();
        CustomWebSocketClient open = mock(CustomWebSocketClient.class);
        when(open.isOpen()).thenReturn(true);
        explorerClients().put("lost", lost);
        explorerClients().put("never", neverConnected);
        explorerClients().put("other", otherTenant);
        explorerClients().put("open", open);
        @SuppressWarnings("unchecked")
        Map<String, String[]> meta = (Map<String, String[]>) ReflectionTestUtils.getField(manager,
                "explorerDeviceSessionMeta");
        meta.put("lost", new String[] { TENANT, "a" });
        meta.put("never", new String[] { TENANT, "b" });
        meta.put("other", new String[] { OTHER_TENANT, "c" });
        meta.put("open", new String[] { TENANT, "d" });

        runCycleOnTenant(TENANT);

        verify(lost).reconnect();
        verify(neverConnected, never()).reconnect();
        verify(otherTenant, never()).reconnect();
        verify(open, never()).reconnect();
        explorerClients().clear();
    }

    // ---------------------------------------------------------------- reconnect, disconnect, removal, cleanup

    private void reconnectRunsInTenantContext() {
        Mockito.doAnswer(inv -> {
            inv.<Runnable>getArgument(1).run();
            return null;
        }).when(subscriptionsService).runForTenant(eq(TENANT), any(Runnable.class));
    }

    @Test
    void reconnectClosesTheOldClientsAndInitializesAgain() {
        reconnectRunsInTenantContext();
        CustomWebSocketClient old = mock(CustomWebSocketClient.class);
        singleClients("managementClients").put(TENANT, old);
        when(queryService.getNotificationSubscriptionForDevices(eq(TENANT), any(), anyString()))
                .thenReturn(CompletableFuture.completedFuture(List.of()));
        when(queryService.getNotificationSubscriptionForDeviceGroup(TENANT, null, null))
                .thenReturn(CompletableFuture.completedFuture(List.of()));
        tokensNamedAfterSubscription();

        assertTrue(manager.reconnect(TENANT));

        verify(old).close();
        assertNotSame(old, singleClients("managementClients").get(TENANT));
        assertTrue(singleClients("managementClients").get(TENANT).isOpen());
        verify(mqttPushManager).disconnectAll(TENANT);
    }

    @Test
    void reconnectReportsFailureWhenAnInitializationThrows() {
        reconnectRunsInTenantContext();
        when(queryService.getNotificationSubscriptionForDevices(eq(TENANT), any(), anyString()))
                .thenThrow(new IllegalStateException("boom"));

        assertFalse(manager.reconnect(TENANT));
    }

    @Test
    void reconnectAndDisconnectWithoutATenantDoNothing() {
        assertFalse(manager.reconnect(null));
        manager.disconnect(null);
        manager.disconnectDeviceSubscribers(null);

        Mockito.verifyNoInteractions(statusEvents, mqttPushManager, subscriptionsService);
    }

    @Test
    void disconnectFinishesEvenWhenClosingAClientOrSendingTheStatusFails() {
        CustomWebSocketClient management = mock(CustomWebSocketClient.class);
        doThrow(new IllegalStateException("close failed")).when(management).close();
        CustomWebSocketClient cache = mock(CustomWebSocketClient.class);
        doThrow(new IllegalStateException("close failed")).when(cache).close();
        CustomWebSocketClient device = mock(CustomWebSocketClient.class);
        when(device.isOpen()).thenReturn(true);
        doThrow(new IllegalStateException("close failed")).when(device).close();
        singleClients("managementClients").put(TENANT, management);
        singleClients("cacheInventoryClients").put(TENANT, cache);
        deviceClients("staticDeviceClients").put(TENANT, new ConcurrentHashMap<>(Map.of("connA", device)));
        manager.setDeviceConnectionStatus(TENANT, "connA", 200);
        doThrow(new IllegalStateException("no event")).when(statusEvents).sendNotificationLifecycle(TENANT,
                ConnectorStatus.DISCONNECTED, null);

        manager.disconnect(TENANT);

        assertTrue(singleClients("managementClients").isEmpty());
        assertTrue(singleClients("cacheInventoryClients").isEmpty());
        assertTrue(deviceClients("staticDeviceClients").get(TENANT).isEmpty());
        assertNull(manager.getDeviceConnectionStatus(TENANT), "the status of the closed sockets is gone");
        verify(mqttPushManager).disconnectAll(TENANT);
    }

    @Test
    void removingTheLastConnectorDisconnectsTheTenantButAnotherConnectorKeepsIt() {
        CustomWebSocketClient management = mock(CustomWebSocketClient.class);
        singleClients("managementClients").put(TENANT, management);
        OutboundMessageDispatcher remaining = plainDispatcher("other");
        when(dispatcherRegistry.getAll(TENANT)).thenReturn(Map.of("other", remaining));

        manager.handleConnectorRemoval(TENANT, "gone");

        verify(management, never()).close();

        when(dispatcherRegistry.getAll(TENANT)).thenReturn(Map.of());

        manager.handleConnectorRemoval(TENANT, "other");

        verify(management).close();
        assertTrue(singleClients("managementClients").isEmpty());
    }

    @Test
    void removingAConnectorWithoutTenantOrIdIsIgnored() {
        manager.handleConnectorRemoval(null, "x");
        manager.handleConnectorRemoval(TENANT, null);

        Mockito.verifyNoInteractions(dispatcherRegistry);
    }

    @Test
    void cleanupClosesEveryTenantsClientsAndForgetsAllStatus() {
        CustomWebSocketClient staticClient = mock(CustomWebSocketClient.class);
        when(staticClient.isOpen()).thenReturn(true);
        CustomWebSocketClient management = mock(CustomWebSocketClient.class);
        CustomWebSocketClient otherTenantCache = mock(CustomWebSocketClient.class);
        deviceClients("staticDeviceClients").put(TENANT, new ConcurrentHashMap<>(Map.of("connA", staticClient)));
        singleClients("managementClients").put(TENANT, management);
        singleClients("cacheInventoryClients").put(OTHER_TENANT, otherTenantCache);
        manager.setDeviceConnectionStatus(TENANT, 200);
        manager.setManagementConnectionStatus(TENANT, 200);
        manager.setCacheInventoryConnectionStatus(OTHER_TENANT, 200);

        manager.cleanup();

        verify(staticClient).close();
        verify(management).close();
        verify(otherTenantCache).close();
        assertTrue(deviceClients("staticDeviceClients").isEmpty());
        assertNull(manager.getDeviceConnectionStatus(TENANT));
        assertNull(manager.getManagementConnectionStatus(TENANT));
        assertNull(manager.getCacheInventoryConnectionStatus(OTHER_TENANT));
        verify(mqttPushManager, times(1)).disconnectAll(TENANT);
        verify(mqttPushManager, times(1)).disconnectAll(OTHER_TENANT);
    }

    // ---------------------------------------------------------------- status codes

    @Test
    void statusCodesAreKeptPerTenantAndNullClearsThem() {
        manager.setManagementConnectionStatus(TENANT, 200);
        manager.setManagementConnectionStatus(OTHER_TENANT, 401);
        manager.setCacheInventoryConnectionStatus(TENANT, 500);

        assertEquals(200, manager.getManagementConnectionStatus(TENANT));
        assertEquals(401, manager.getManagementConnectionStatus(OTHER_TENANT));
        assertEquals(500, manager.getCacheInventoryConnectionStatus(TENANT));
        assertNull(manager.getCacheInventoryConnectionStatus(OTHER_TENANT));

        manager.setManagementConnectionStatus(TENANT, null);
        manager.setCacheInventoryConnectionStatus(TENANT, null);
        manager.setManagementConnectionStatus(null, 200);

        assertNull(manager.getManagementConnectionStatus(TENANT));
        assertNull(manager.getCacheInventoryConnectionStatus(TENANT));
        assertNull(manager.getManagementConnectionStatus(null));
        assertNull(manager.getDeviceConnectionStatus(null));
    }

    @Test
    void theTenantWideDeviceStatusIsTheLastValueWhenNoConnectorIsGiven() {
        manager.setDeviceConnectionStatus(TENANT, 200);
        manager.setDeviceConnectionStatus(TENANT, (String) null, 401);
        assertEquals(401, manager.getDeviceConnectionStatus(TENANT));

        manager.setDeviceConnectionStatus(null, "connA", 200);
        manager.setDeviceConnectionStatus(TENANT, (Integer) null);

        assertNull(manager.getDeviceConnectionStatus(TENANT));
    }

    @Test
    void theSummaryStatusOfATenantIgnoresTheConnectorsOfOtherTenants() {
        manager.setDeviceConnectionStatus(OTHER_TENANT, "connX", 401);
        manager.setDeviceConnectionStatus(TENANT, "connA", 200);

        assertEquals(200, manager.getDeviceConnectionStatus(TENANT));
        assertEquals(401, manager.getDeviceConnectionStatus(OTHER_TENANT));
    }

    @Test
    void groupCacheCallsWithoutAManagementCallbackAreIgnored() {
        manager.addGroupToCache(TENANT, new ManagedObjectRepresentation());
        manager.removeGroupFromCache(TENANT, new ManagedObjectRepresentation());

        assertTrue(((Map<?, ?>) ReflectionTestUtils.getField(manager, "managementCallbacks")).isEmpty());
    }
}
