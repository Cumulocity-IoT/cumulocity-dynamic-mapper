/*
 * Copyright (c) 2022-2026 Cumulocity GmbH.
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package dynamic.mapper.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mockito;

import com.fasterxml.jackson.core.JsonProcessingException;

import dynamic.mapper.configuration.ConnectorConfiguration;
import dynamic.mapper.configuration.ConnectorConfigurationService;
import dynamic.mapper.configuration.ServiceConfiguration;
import dynamic.mapper.configuration.ServiceConfigurationService;
import dynamic.mapper.connector.core.client.ConnectorException;
import dynamic.mapper.connector.core.ConnectorSpecification;
import dynamic.mapper.connector.core.client.AConnectorClient;
import dynamic.mapper.connector.core.client.ConnectionTestResult;
import dynamic.mapper.connector.core.client.ConnectorType;
import dynamic.mapper.connector.core.registry.ConnectorRegistry;
import dynamic.mapper.connector.core.registry.ConnectorRegistryException;
import dynamic.mapper.core.ConnectorLifecycleService.ConnectorOperationException;
import dynamic.mapper.core.ConnectorLifecycleService.Reason;
import dynamic.mapper.mapping.deployment.DeploymentMapService;
import dynamic.mapper.model.Direction;
import dynamic.mapper.notification.NotificationSubscriber;
import dynamic.mapper.notification.service.SubscriptionManager;
import dynamic.mapper.processor.inbound.InboundMessageRouter;
import dynamic.mapper.processor.outbound.OutboundMessageRouter;

/**
 * Connector start-up, enable/disable, configuration saving, connection test and service-configuration
 * reactions of {@link ConnectorLifecycleService}. Complements {@link ConnectorLifecycleServiceTest}, which
 * covers delete and disconnect.
 */
class ConnectorLifecycleServiceBehaviorTest {

    private static final String TENANT = "t1";
    private static final String ID = "c1";

    private final ConnectorRegistry registry = mock(ConnectorRegistry.class);
    private final ConnectorClientFactory factory = mock(ConnectorClientFactory.class);
    private final ConnectorConfigurationService connectorConfigs = mock(ConnectorConfigurationService.class);
    private final ServiceConfigurationService serviceConfigs = mock(ServiceConfigurationService.class);
    private final DeploymentMapService deploymentMapService = mock(DeploymentMapService.class);
    private final ServiceRegistry serviceRegistry = mock(ServiceRegistry.class);
    private final NotificationSubscriber notifications = mock(NotificationSubscriber.class);
    private ServiceConfiguration serviceConfig;
    private ConnectorLifecycleService service;

    @BeforeEach
    void setUp() {
        serviceConfig = new ServiceConfiguration();
        serviceConfig.setOutboundMappingEnabled(true);
        when(serviceConfigs.getServiceConfiguration(TENANT)).thenReturn(serviceConfig);
        service = new ConnectorLifecycleService(registry, factory, serviceRegistry, connectorConfigs,
                serviceConfigs, deploymentMapService, notifications, mock(InboundMessageRouter.class),
                mock(OutboundMessageRouter.class), "extra-sub");
    }

    private ConnectorConfiguration config(ConnectorType type, boolean enabled) {
        ConnectorConfiguration c = new ConnectorConfiguration();
        c.setIdentifier(ID);
        c.setName("Connector 1");
        c.setConnectorType(type);
        c.setEnabled(enabled);
        return c;
    }

    private AConnectorClient client(boolean outbound, CompletableFuture<Void> connect) {
        AConnectorClient client = mock(AConnectorClient.class);
        when(client.getConnectorIdentifier()).thenReturn(ID);
        when(client.getTenant()).thenReturn(TENANT);
        when(client.supportedDirections())
                .thenReturn(outbound ? List.of(Direction.INBOUND, Direction.OUTBOUND) : List.of(Direction.INBOUND));
        when(client.reconnect()).thenReturn(connect);
        return client;
    }

    // ---- start-up ----

    @Test
    void cleanupStaleConnectorReferences_keepsOnlyIdentifiersOfExistingConnectors() {
        ConnectorConfiguration a = config(ConnectorType.MQTT, true);
        a.setIdentifier("a");
        ConnectorConfiguration b = config(ConnectorType.KAFKA, true);
        b.setIdentifier("b");
        when(connectorConfigs.getConnectorConfigurations(TENANT)).thenReturn(List.of(a, b));

        service.cleanupStaleConnectorReferences(TENANT);

        verify(notifications).cleanupOrphanedSubscribers(TENANT, List.of(a, b), "extra-sub");
        verify(deploymentMapService).cleanupStaleConnectors(TENANT, Set.of("a", "b"));
    }

    @Test
    void initializeConnectorByConfiguration_disabledConnector_isNeitherCreatedNorRegistered() throws Exception {
        Future<?> f = service.initializeConnectorByConfiguration(config(ConnectorType.MQTT, false), serviceConfig,
                TENANT);

        assertNull(f);
        verify(factory, never()).createConnectorClient(any(), anyString(), anyString());
        verify(registry, never()).registerClient(anyString(), any());
    }

    @Test
    void initializeConnectorByConfiguration_factoryFailure_becomesARegistryException() throws Exception {
        when(factory.createConnectorClient(any(), anyString(), eq(TENANT)))
                .thenThrow(new ConnectorException("no such broker"));

        ConnectorRegistryException e = assertThrows(ConnectorRegistryException.class,
                () -> service.initializeConnectorByConfiguration(config(ConnectorType.MQTT, true), serviceConfig,
                        TENANT));

        assertTrue(e.getMessage().contains("no such broker"));
        verify(registry, never()).registerClient(anyString(), any());
    }

    @Test
    void initializeConnectorByConfiguration_unavailableType_isSkipped() throws Exception {
        when(factory.createConnectorClient(any(), anyString(), eq(TENANT))).thenReturn(null);

        assertNull(service.initializeConnectorByConfiguration(config(ConnectorType.MQTT, true), serviceConfig,
                TENANT));
        verify(registry, never()).registerClient(anyString(), any());
    }

    @Test
    void initializeConnectorByConfiguration_registersWiresDispatchersAndReturnsTheConnectFuture() throws Exception {
        CompletableFuture<Void> connect = new CompletableFuture<>();
        AConnectorClient client = client(true, connect);
        when(factory.createConnectorClient(any(), eq("extra-sub"), eq(TENANT))).thenReturn(client);

        Future<?> f = service.initializeConnectorByConfiguration(config(ConnectorType.MQTT, true), serviceConfig,
                TENANT);

        assertSame(connect, f);
        verify(registry).registerClient(TENANT, client);
        verify(client).setDispatcher(any());
        verify(client).submitHousekeeping();
        verify(notifications).addConnector(eq(TENANT), eq(ID), any());
    }

    @Test
    void initializeConnectorByConfiguration_noOutboundDispatcher_whenOutboundDisabledOrUnsupported() throws Exception {
        AConnectorClient inboundOnly = client(false, new CompletableFuture<>());
        when(factory.createConnectorClient(any(), anyString(), eq(TENANT))).thenReturn(inboundOnly);
        service.initializeConnectorByConfiguration(config(ConnectorType.MQTT, true), serviceConfig, TENANT);

        serviceConfig.setOutboundMappingEnabled(false);
        AConnectorClient bidirectional = client(true, new CompletableFuture<>());
        when(factory.createConnectorClient(any(), anyString(), eq(TENANT))).thenReturn(bidirectional);
        service.initializeConnectorByConfiguration(config(ConnectorType.MQTT, true), serviceConfig, TENANT);

        verify(notifications, never()).addConnector(anyString(), anyString(), any());
    }

    @Test
    void initializeConnectors_registersSpecsStartsConnectorsAndCreatesDefaultHttpAndTestConnectors() throws Exception {
        ConnectorConfiguration mqtt = config(ConnectorType.MQTT, true);
        when(connectorConfigs.getConnectorConfigurations(TENANT)).thenReturn(List.of(mqtt));
        CompletableFuture<Void> connect = CompletableFuture.completedFuture(null);
        when(factory.createConnectorClient(any(), anyString(), eq(TENANT)))
                .thenAnswer(inv -> client(false, connect));

        List<Future<?>> tasks = service.initializeConnectors(TENANT, serviceConfig);

        verify(registry).registerConnectors();
        assertEquals(1, tasks.size(), "only the configured connector contributes a pending connection");
        ArgumentCaptor<ConnectorConfiguration> saved = ArgumentCaptor.forClass(ConnectorConfiguration.class);
        verify(connectorConfigs, times(2)).saveConnectorConfiguration(saved.capture());
        assertEquals(List.of(ConnectorType.HTTP, ConnectorType.TEST),
                saved.getAllValues().stream().map(ConnectorConfiguration::getConnectorType).toList());
        assertTrue(saved.getAllValues().stream().allMatch(ConnectorConfiguration::getEnabled));
    }

    @Test
    void initializeConnectors_existingHttpConnector_isNotRecreated() throws Exception {
        ConnectorConfiguration http = config(ConnectorType.HTTP, true);
        when(connectorConfigs.getConnectorConfigurations(TENANT)).thenReturn(List.of(http));
        when(factory.createConnectorClient(any(), anyString(), eq(TENANT)))
                .thenAnswer(inv -> client(false, CompletableFuture.completedFuture(null)));

        service.initializeConnectors(TENANT, serviceConfig);

        ArgumentCaptor<ConnectorConfiguration> saved = ArgumentCaptor.forClass(ConnectorConfiguration.class);
        verify(connectorConfigs, times(1)).saveConnectorConfiguration(saved.capture());
        assertEquals(ConnectorType.TEST, saved.getValue().getConnectorType());
    }

    @Test
    void initializeConnectors_setupFailure_yieldsNullInsteadOfThrowing() throws Exception {
        doThrow(new ConnectorRegistryException("boom")).when(registry).registerConnectors();

        assertNull(service.initializeConnectors(TENANT, serviceConfig));
        verify(connectorConfigs, never()).saveConnectorConfiguration(any());
    }

    @Test
    void initializeConnectors_defaultConnectorSaveFailure_isReportedAsNullResult() throws Exception {
        when(connectorConfigs.getConnectorConfigurations(TENANT)).thenReturn(List.of());
        doThrow(new JsonProcessingException("cannot save") { }).when(connectorConfigs)
                .saveConnectorConfiguration(any());

        assertNull(service.initializeConnectors(TENANT, serviceConfig));
    }

    @Test
    void awaitConnections_waitsForEveryTaskAndSurvivesFailedOnes() {
        CompletableFuture<Void> failing = new CompletableFuture<>();
        failing.completeExceptionally(new IllegalStateException("refused"));
        CompletableFuture<Void> ok = CompletableFuture.completedFuture(null);

        service.awaitConnections(TENANT, new ArrayList<>(List.of(failing, ok)));
        service.awaitConnections(TENANT, null);

        assertTrue(ok.isDone());
    }

    // ---- connect ----

    @Test
    void connect_unknownConnector_isNotFound() throws Exception {
        ConnectorOperationException e = assertThrows(ConnectorOperationException.class,
                () -> service.connect(TENANT, ID));

        assertEquals(Reason.NOT_FOUND, e.getReason());
        verify(connectorConfigs, never()).saveConnectorConfiguration(any());
    }

    @Test
    void connect_persistsEnabledBeforeConnectingAndReconnectsAnAlreadyRegisteredClient() throws Exception {
        ConnectorConfiguration stored = config(ConnectorType.MQTT, false);
        when(connectorConfigs.getConnectorConfiguration(ID, TENANT)).thenReturn(stored);
        AConnectorClient existing = client(true, CompletableFuture.completedFuture(null));
        when(registry.getClientForTenant(TENANT, ID)).thenReturn(existing);

        service.connect(TENANT, ID);

        assertTrue(stored.getEnabled());
        InOrder order = Mockito.inOrder(connectorConfigs, existing, notifications);
        order.verify(connectorConfigs).saveConnectorConfiguration(stored);
        order.verify(existing).reconnect();
        order.verify(notifications).notificationSubscriberReconnect(TENANT);
        verify(factory, never()).createConnectorClient(any(), anyString(), anyString());
    }

    @Test
    void connect_newClient_isCreatedAndInboundOnlyDoesNotTouchNotifications() throws Exception {
        ConnectorConfiguration stored = config(ConnectorType.MQTT, false);
        when(connectorConfigs.getConnectorConfiguration(ID, TENANT)).thenReturn(stored);
        AConnectorClient created = client(false, CompletableFuture.completedFuture(null));
        when(factory.createConnectorClient(any(), anyString(), eq(TENANT))).thenReturn(created);
        when(registry.getClientForTenant(TENANT, ID)).thenReturn(null, created);

        service.connect(TENANT, ID);

        verify(registry).registerClient(TENANT, created);
        verify(notifications, never()).notificationSubscriberReconnect(anyString());
    }

    @Test
    void connect_connectionFailure_isReportedAsFailed() throws Exception {
        ConnectorConfiguration stored = config(ConnectorType.MQTT, false);
        when(connectorConfigs.getConnectorConfiguration(ID, TENANT)).thenReturn(stored);
        CompletableFuture<Void> failed = new CompletableFuture<>();
        failed.completeExceptionally(new IllegalStateException("bad credentials"));
        AConnectorClient broken = client(true, failed);
        when(registry.getClientForTenant(TENANT, ID)).thenReturn(broken);

        ConnectorOperationException e = assertThrows(ConnectorOperationException.class,
                () -> service.connect(TENANT, ID));

        assertEquals(Reason.FAILED, e.getReason());
        assertTrue(e.getMessage().contains("bad credentials"));
        verify(notifications, never()).notificationSubscriberReconnect(anyString());
    }

    @Test
    void connect_interrupted_keepsTheFlagAndStillReconnectsNotifications() throws Exception {
        ConnectorConfiguration stored = config(ConnectorType.MQTT, false);
        when(connectorConfigs.getConnectorConfiguration(ID, TENANT)).thenReturn(stored);
        AConnectorClient existing = client(true, new CompletableFuture<>());
        when(registry.getClientForTenant(TENANT, ID)).thenReturn(existing);
        Thread.currentThread().interrupt();
        try {
            service.connect(TENANT, ID);
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }

        verify(notifications).notificationSubscriberReconnect(TENANT);
    }

    @Test
    void connect_unexpectedFailure_isWrappedAsFailed() {
        when(connectorConfigs.getConnectorConfiguration(ID, TENANT)).thenThrow(new IllegalStateException("db"));

        ConnectorOperationException e = assertThrows(ConnectorOperationException.class,
                () -> service.connect(TENANT, ID));

        assertEquals(Reason.FAILED, e.getReason());
        assertEquals("db", e.getMessage());
    }

    @Test
    void disconnect_unknownConnector_isNotFound() {
        ConnectorOperationException e = assertThrows(ConnectorOperationException.class,
                () -> service.disconnect(TENANT, ID));

        assertEquals(Reason.NOT_FOUND, e.getReason());
    }

    // ---- configuration saving ----

    private void registerSpec() {
        ConnectorSpecification s = spec();
        when(registry.getConnectorSpecification(ConnectorType.MQTT)).thenReturn(s);
    }

    private ConnectorSpecification spec() {
        ConnectorSpecification spec = mock(ConnectorSpecification.class);
        when(spec.isPropertySensitive("password")).thenReturn(true);
        when(spec.removeInactiveProperties(any())).thenAnswer(inv -> {
            Map<String, Object> props = inv.getArgument(0);
            return props.remove("stale") != null ? List.of("stale") : List.of();
        });
        return spec;
    }

    @Test
    void createConnectorConfiguration_refusesHttpConnectors() throws Exception {
        ConnectorOperationException e = assertThrows(ConnectorOperationException.class,
                () -> service.createConnectorConfiguration(TENANT, config(ConnectorType.HTTP, true)));

        assertEquals(Reason.NOT_ALLOWED, e.getReason());
        verify(connectorConfigs, never()).saveConnectorConfiguration(any());
    }

    @Test
    void createConnectorConfiguration_dropsMaskedSecretsAndInactiveProperties() throws Exception {
        ConnectorConfiguration c = config(ConnectorType.MQTT, true);
        c.getProperties().put("password", "****");
        c.getProperties().put("stale", "x");
        c.getProperties().put("host", "h");
        registerSpec();

        service.createConnectorConfiguration(TENANT, c);

        ArgumentCaptor<ConnectorConfiguration> saved = ArgumentCaptor.forClass(ConnectorConfiguration.class);
        verify(connectorConfigs).saveConnectorConfiguration(saved.capture());
        assertEquals(Map.of("host", "h"), saved.getValue().getProperties());
    }

    @Test
    void createConnectorConfiguration_saveFailure_isReportedAsFailed() throws Exception {
        registerSpec();
        doThrow(new JsonProcessingException("disk") { }).when(connectorConfigs).saveConnectorConfiguration(any());

        ConnectorOperationException e = assertThrows(ConnectorOperationException.class,
                () -> service.createConnectorConfiguration(TENANT, config(ConnectorType.MQTT, true)));

        assertEquals(Reason.FAILED, e.getReason());
    }

    @Test
    void updateConnectorConfiguration_forcesTheIdentifierAndKeepsTheStoredSecretForAMask() throws Exception {
        ConnectorConfiguration stored = config(ConnectorType.MQTT, true);
        stored.getProperties().put("password", "s3cret");
        when(connectorConfigs.getConnectorConfiguration(ID, TENANT)).thenReturn(stored);
        registerSpec();
        ConnectorConfiguration update = config(ConnectorType.MQTT, true);
        update.setIdentifier("something-else");
        update.getProperties().put("password", "****");

        ConnectorConfiguration result = service.updateConnectorConfiguration(TENANT, ID, update);

        assertEquals(ID, result.getIdentifier());
        assertEquals("s3cret", result.getProperties().get("password"));
        verify(connectorConfigs).saveConnectorConfiguration(update);
    }

    @Test
    void updateConnectorConfiguration_withoutSpecification_savesAsIs() throws Exception {
        ConnectorConfiguration update = config(ConnectorType.MQTT, true);
        update.getProperties().put("stale", "x");

        service.updateConnectorConfiguration(TENANT, ID, update);

        assertEquals("x", update.getProperties().get("stale"));
        verify(connectorConfigs).saveConnectorConfiguration(update);
    }

    @Test
    void updateConnectorConfiguration_failure_isReportedAsFailed() throws Exception {
        when(connectorConfigs.getConnectorConfiguration(ID, TENANT)).thenThrow(new IllegalStateException("db"));

        ConnectorOperationException e = assertThrows(ConnectorOperationException.class,
                () -> service.updateConnectorConfiguration(TENANT, ID, config(ConnectorType.MQTT, true)));

        assertEquals(Reason.FAILED, e.getReason());
    }

    // ---- connection test ----

    @Test
    void testConnection_unsupportedConnectorType_isRefused() {
        ConnectorOperationException e = assertThrows(ConnectorOperationException.class,
                () -> service.testConnection(TENANT, config(ConnectorType.MQTT, true)));

        assertEquals(Reason.NOT_ALLOWED, e.getReason());
    }

    @Test
    void testConnection_runsTheProbeAndDiscardsIt() throws Exception {
        ConnectorSpecification spec = spec();
        when(registry.getConnectorSpecification(ConnectorType.MQTT)).thenReturn(spec);
        AConnectorClient probe = mock(AConnectorClient.class);
        when(probe.supportsConnectionTest()).thenReturn(true);
        when(probe.getConnectorSpecification()).thenReturn(spec);
        when(probe.testConnection()).thenReturn(ConnectionTestResult.ok("connected", 200));
        when(factory.createConnectorClient(any(), eq(""), eq(TENANT))).thenReturn(probe);
        ConnectorConfiguration c = config(ConnectorType.MQTT, true);
        c.setIdentifier(null);

        ConnectionTestResult result = service.testConnection(TENANT, c);

        assertTrue(result.success());
        assertEquals("connected", result.message());
        verify(probe).discardProbe();
        verify(connectorConfigs, never()).saveConnectorConfiguration(any());
        verify(registry, never()).registerClient(anyString(), any());
    }

    @Test
    void testConnection_clientWithoutTestSupport_reportsItWithoutRunningAProbe() throws Exception {
        registerSpec();
        AConnectorClient probe = mock(AConnectorClient.class);
        when(probe.supportsConnectionTest()).thenReturn(false);
        when(factory.createConnectorClient(any(), eq(""), eq(TENANT))).thenReturn(probe);

        ConnectionTestResult result = service.testConnection(TENANT, config(ConnectorType.MQTT, true));

        assertFalse(result.success());
        assertTrue(result.message().contains("not supported"));
        verify(probe, never()).testConnection();
        verify(probe).discardProbe();
    }

    @Test
    void testConnection_failureWhileProbing_isReportedNotThrown() throws Exception {
        registerSpec();
        when(factory.createConnectorClient(any(), eq(""), eq(TENANT))).thenThrow(new ConnectorException("no route"));

        ConnectionTestResult result = service.testConnection(TENANT, config(ConnectorType.MQTT, true));

        assertFalse(result.success());
        assertEquals("Test failed: no route", result.message());
    }

    // ---- resource teardown helpers ----

    @Test
    void deleteConnectorResources_withoutAClient_isANoOp() throws Exception {
        service.deleteConnectorResources(TENANT, ID);

        verify(registry).getClientForTenant(TENANT, ID);
    }

    @Test
    void shutdownAndRemoveConnector_onlyTouchesNotificationsWhenOutboundIsEnabled() throws Exception {
        service.shutdownAndRemoveConnector(TENANT, ID);
        verify(notifications).unsubscribeDeviceSubscriberByConnector(TENANT, ID);
        verify(notifications).removeConnector(TENANT, ID);

        serviceConfig.setOutboundMappingEnabled(false);
        Mockito.clearInvocations(notifications);
        service.shutdownAndRemoveConnector(TENANT, ID);
        service.disableConnector(TENANT, ID);
        verify(notifications, never()).removeConnector(anyString(), anyString());
        verify(registry, times(1)).unregisterClient(TENANT, ID);
    }

    @Test
    void unsubscribeConnectorNotifications_failure_isSwallowed() {
        doThrow(new IllegalStateException("c8y")).when(notifications).unsubscribeDeviceSubscriberByConnector(TENANT, ID);

        service.unsubscribeConnectorNotifications(TENANT, ID);

        verify(notifications, never()).unsubscribeDeviceSubscribersByName(anyString(), anyString(), anyString());
    }

    // ---- service configuration ----

    private ServiceConfiguration withOutbound(boolean enabled) {
        ServiceConfiguration c = new ServiceConfiguration();
        c.setOutboundMappingEnabled(enabled);
        return c;
    }

    @Test
    void updateServiceConfiguration_switchingOutboundOffWhileConnected_disconnectsNotifications() throws Exception {
        ServiceConfiguration updated = withOutbound(false);
        when(serviceRegistry.getServiceConfiguration(TENANT)).thenReturn(withOutbound(true));
        when(serviceConfigs.applyPartialUpdate(eq(TENANT), any())).thenReturn(updated);
        when(notifications.getDeviceConnectionStatus(TENANT)).thenReturn(200);

        service.updateServiceConfiguration(TENANT, Map.of("outboundMappingEnabled", false));

        verify(notifications).disconnect(TENANT);
        verify(serviceRegistry).addServiceConfiguration(TENANT, updated);
    }

    @Test
    void updateServiceConfiguration_switchingOutboundOn_reinitialisesConnectorsAndNotificationClients() throws Exception {
        ServiceConfiguration updated = withOutbound(true);
        when(serviceRegistry.getServiceConfiguration(TENANT)).thenReturn(withOutbound(false));
        when(serviceConfigs.applyPartialUpdate(eq(TENANT), any())).thenReturn(updated);
        when(notifications.getDeviceConnectionStatus(TENANT)).thenReturn(null);
        ConnectorConfiguration mqtt = config(ConnectorType.MQTT, true);
        when(connectorConfigs.getConnectorConfigurations(TENANT)).thenReturn(List.of(mqtt));
        AConnectorClient created = client(false, CompletableFuture.completedFuture(null));
        when(factory.createConnectorClient(any(), anyString(), eq(TENANT))).thenReturn(created);

        service.updateServiceConfiguration(TENANT, Map.of("outboundMappingEnabled", true));

        verify(registry).registerClient(TENANT, created);
        verify(notifications).initializeDeviceClient(TENANT);
        verify(notifications).initializeManagementClient(TENANT);
        verify(serviceRegistry).addServiceConfiguration(TENANT, updated);
    }

    @Test
    void updateServiceConfiguration_unrelatedChange_leavesNotificationsAlone() throws Exception {
        ServiceConfiguration updated = withOutbound(true);
        when(serviceRegistry.getServiceConfiguration(TENANT)).thenReturn(withOutbound(true));
        when(serviceConfigs.applyPartialUpdate(eq(TENANT), any())).thenReturn(updated);
        when(notifications.getDeviceConnectionStatus(TENANT)).thenReturn(200);

        service.updateServiceConfiguration(TENANT, Map.of("logPayload", true));

        verify(notifications, never()).disconnect(anyString());
        verify(notifications, never()).initializeDeviceClient(anyString());
        verify(serviceRegistry).addServiceConfiguration(TENANT, updated);
    }

    @Test
    void updateServiceConfiguration_failure_isReportedAndTheNewConfigurationIsNotPublished() throws Exception {
        when(serviceRegistry.getServiceConfiguration(TENANT)).thenReturn(withOutbound(true));
        when(serviceConfigs.applyPartialUpdate(eq(TENANT), any())).thenThrow(new IllegalStateException("invalid"));

        ConnectorOperationException e = assertThrows(ConnectorOperationException.class,
                () -> service.updateServiceConfiguration(TENANT, Map.of("x", 1)));

        assertEquals(Reason.FAILED, e.getReason());
        verify(serviceRegistry, never()).addServiceConfiguration(anyString(), any());
    }

    @Test
    void initializeOutboundResources_available_reconnectsAndStartsTokenRefresh_disabledDoesNothing() {
        when(notifications.checkNotificationServiceAvailability(TENANT))
                .thenReturn(SubscriptionManager.ServiceAvailability.AVAILABLE);

        service.initializeOutboundResources(TENANT, withOutbound(false));
        verify(notifications, never()).notificationSubscriberReconnect(anyString());

        service.initializeOutboundResources(TENANT, withOutbound(true));
        verify(notifications).notificationSubscriberReconnect(TENANT);
        verify(notifications).startTokenRefresh(TENANT);
    }

    @Test
    void initializeOutboundResources_unavailableAndSaveFails_stillDisablesInMemory() throws Exception {
        ServiceConfiguration c = withOutbound(true);
        when(notifications.checkNotificationServiceAvailability(TENANT))
                .thenReturn(SubscriptionManager.ServiceAvailability.UNAVAILABLE);
        doThrow(new JsonProcessingException("disk") { }).when(serviceConfigs).saveServiceConfiguration(eq(TENANT), any());

        service.initializeOutboundResources(TENANT, c);

        assertFalse(c.getOutboundMappingEnabled());
        verify(notifications, never()).startTokenRefresh(anyString());
    }
}
