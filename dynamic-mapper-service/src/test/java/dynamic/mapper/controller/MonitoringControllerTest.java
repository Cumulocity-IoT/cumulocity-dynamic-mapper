/*
 * Copyright (c) 2022-2026 Cumulocity GmbH.
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package dynamic.mapper.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import org.apache.commons.lang3.mutable.MutableInt;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import com.cumulocity.microservice.context.ContextService;
import com.cumulocity.microservice.context.credentials.UserCredentials;

import dynamic.mapper.configuration.ConnectorConfiguration;
import dynamic.mapper.configuration.ConnectorConfigurationService;
import dynamic.mapper.connector.core.client.AConnectorClient;
import dynamic.mapper.connector.core.client.ConnectionStateManager;
import dynamic.mapper.connector.core.registry.ConnectorRegistry;
import dynamic.mapper.connector.core.registry.ConnectorRegistryException;
import dynamic.mapper.mapping.MappingService;
import dynamic.mapper.model.MappingTreeNode;
import dynamic.mapper.model.status.ConnectorStatus;
import dynamic.mapper.model.status.ConnectorStatusEvent;
import dynamic.mapper.model.status.MappingStatus;

class MonitoringControllerTest {

    private ConnectorRegistry registry;
    private MappingService mappingService;
    private ConnectorConfigurationService configService;
    private MonitoringController controller;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        ContextService<UserCredentials> contextService = mock(ContextService.class);
        UserCredentials credentials = mock(UserCredentials.class);
        when(credentials.getTenant()).thenReturn("tenantA");
        when(contextService.getContext()).thenReturn(credentials);
        registry = mock(ConnectorRegistry.class);
        mappingService = mock(MappingService.class);
        configService = mock(ConnectorConfigurationService.class);
        controller = new MonitoringController(registry, mappingService, configService, contextService);
    }

    private static AConnectorClient clientWith(String identifier, ConnectorStatusEvent status) {
        AConnectorClient client = mock(AConnectorClient.class);
        ConnectionStateManager csm = mock(ConnectionStateManager.class);
        AtomicReference<ConnectorStatusEvent> ref = new AtomicReference<>(status);
        when(csm.getConnectorStatus()).thenReturn(ref);
        when(client.getConnectionStateManager()).thenReturn(csm);
        when(client.getConnectorIdentifier()).thenReturn(identifier);
        return client;
    }

    private static ConnectorConfiguration config(String id, String name) {
        ConnectorConfiguration c = new ConnectorConfiguration();
        c.setIdentifier(id);
        c.setName(name);
        return c;
    }

    @Test
    void connectorStatusOfActiveClientIsItsLiveStatus() throws Exception {
        ConnectorStatusEvent live = new ConnectorStatusEvent(ConnectorStatus.CONNECTED);
        AConnectorClient client = clientWith("c1", live);
        when(registry.getClientForTenant("tenantA", "c1")).thenReturn(client);

        ResponseEntity<ConnectorStatusEvent> res = controller.getConnectorStatus("c1");

        assertEquals(HttpStatus.OK, res.getStatusCode());
        assertSame(live, res.getBody());
    }

    @Test
    void connectorStatusWithoutClientFallsBackToRememberedRegistryStatus() throws Exception {
        ConnectorStatusEvent remembered = new ConnectorStatusEvent(ConnectorStatus.DISCONNECTED);
        when(registry.getClientForTenant("tenantA", "c1")).thenReturn(null);
        when(registry.getConnectorStatusMap("tenantA")).thenReturn(Map.of("c1", remembered));

        ResponseEntity<ConnectorStatusEvent> res = controller.getConnectorStatus("c1");

        assertEquals(HttpStatus.OK, res.getStatusCode());
        assertSame(remembered, res.getBody());
    }

    @Test
    void connectorStatusWithoutClientOrRememberedStatusIsUnknownFromConfiguration() throws Exception {
        when(registry.getClientForTenant("tenantA", "c1")).thenReturn(null);
        when(registry.getConnectorStatusMap("tenantA")).thenReturn(null);
        when(configService.getConnectorConfiguration("c1", "tenantA")).thenReturn(config("c1", "My MQTT"));

        ResponseEntity<ConnectorStatusEvent> res = controller.getConnectorStatus("c1");

        assertEquals(HttpStatus.OK, res.getStatusCode());
        assertEquals(ConnectorStatus.UNKNOWN, res.getBody().getStatus());
        assertEquals("My MQTT", res.getBody().getConnectorName());
        assertEquals("c1", res.getBody().getConnectorIdentifier());
    }

    @Test
    void connectorStatusIgnoresRegistryEntryOfOtherConnector() throws Exception {
        when(registry.getClientForTenant("tenantA", "c1")).thenReturn(null);
        when(registry.getConnectorStatusMap("tenantA"))
                .thenReturn(Map.of("other", new ConnectorStatusEvent(ConnectorStatus.CONNECTED)));
        when(configService.getConnectorConfiguration("c1", "tenantA")).thenReturn(null);

        ResponseEntity<ConnectorStatusEvent> res = controller.getConnectorStatus("c1");

        assertEquals(HttpStatus.NOT_FOUND, res.getStatusCode());
        assertEquals(null, res.getBody());
    }

    @Test
    void connectorStatusWrapsRegistryException() throws Exception {
        when(registry.getClientForTenant("tenantA", "c1")).thenThrow(new ConnectorRegistryException("nope"));

        RuntimeException e = assertThrows(RuntimeException.class, () -> controller.getConnectorStatus("c1"));

        assertEquals(ConnectorRegistryException.class, e.getCause().getClass());
    }

    @Test
    void connectorsStatusLayersConfiguredThenRememberedThenLive() throws Exception {
        when(configService.getConnectorConfigurations("tenantA")).thenReturn(List.of(
                config("a", "A"), config("b", "B"), config("c", "C")));
        ConnectorStatusEvent rememberedB = new ConnectorStatusEvent(ConnectorStatus.DISCONNECTED);
        ConnectorStatusEvent rememberedC = new ConnectorStatusEvent(ConnectorStatus.FAILED);
        when(registry.getConnectorStatusMap("tenantA")).thenReturn(Map.of("b", rememberedB, "c", rememberedC));
        ConnectorStatusEvent liveC = new ConnectorStatusEvent(ConnectorStatus.CONNECTED);
        AConnectorClient clientC = clientWith("c", liveC);
        when(registry.getClientsForTenant("tenantA")).thenReturn(Map.of("c", clientC));

        Map<String, ConnectorStatusEvent> result = controller.getConnectorsStatus().getBody();

        assertEquals(3, result.size());
        assertEquals(ConnectorStatus.UNKNOWN, result.get("a").getStatus());
        assertEquals("A", result.get("a").getConnectorName());
        assertSame(rememberedB, result.get("b"));
        assertSame(liveC, result.get("c"));
    }

    @Test
    void connectorsStatusHandlesNullRegistryAndClientMaps() throws Exception {
        when(configService.getConnectorConfigurations("tenantA")).thenReturn(List.of(config("a", "A")));
        when(registry.getConnectorStatusMap("tenantA")).thenReturn(null);
        when(registry.getClientsForTenant("tenantA")).thenReturn(null);

        Map<String, ConnectorStatusEvent> result = controller.getConnectorsStatus().getBody();

        assertEquals(1, result.size());
        assertEquals(ConnectorStatus.UNKNOWN, result.get("a").getStatus());
    }

    @Test
    void connectorsStatusWrapsRegistryException() throws Exception {
        when(configService.getConnectorConfigurations("tenantA")).thenReturn(List.of());
        when(registry.getConnectorStatusMap("tenantA")).thenReturn(Map.of());
        when(registry.getClientsForTenant("tenantA")).thenThrow(new ConnectorRegistryException("x"));

        RuntimeException e = assertThrows(RuntimeException.class, () -> controller.getConnectorsStatus());

        assertEquals(ConnectorRegistryException.class, e.getCause().getClass());
    }

    @Test
    void mappingStatusIsReadForCallersTenant() {
        List<MappingStatus> statuses = List.of(MappingStatus.createUnspecified());
        when(mappingService.getMappingStatus("tenantA")).thenReturn(statuses);
        when(mappingService.getMappingStatus("tenantB")).thenReturn(List.of());

        ResponseEntity<List<MappingStatus>> res = controller.getMappingStatus();

        assertEquals(HttpStatus.OK, res.getStatusCode());
        assertSame(statuses, res.getBody());
    }

    @Test
    void inboundTreeIsResolvedForCallersTenant() {
        MappingTreeNode tree = MappingTreeNode.builder().build();
        when(mappingService.getResolverMappingInbound("tenantA")).thenReturn(tree);

        ResponseEntity<MappingTreeNode> res = controller.getInboundMappingTree();

        assertEquals(HttpStatus.OK, res.getStatusCode());
        assertSame(tree, res.getBody());
    }

    @Test
    void activeSubscriptionsConvertCountersToIntegers() throws Exception {
        AConnectorClient client = mock(AConnectorClient.class);
        Map<String, MutableInt> counts = new HashMap<>();
        counts.put("topic/a", new MutableInt(2));
        counts.put("topic/b", new MutableInt(5));
        when(client.getCountSubscriptionsPerTopicInbound()).thenReturn(counts);
        when(registry.getClientForTenant("tenantA", "c1")).thenReturn(client);

        ResponseEntity<Map<String, Integer>> res = controller.getActiveSubscriptions("c1");

        assertEquals(Map.of("topic/a", 2, "topic/b", 5), res.getBody());
    }

    @Test
    void activeSubscriptionsWrapsRegistryException() throws Exception {
        when(registry.getClientForTenant("tenantA", "c1")).thenThrow(new ConnectorRegistryException("x"));

        RuntimeException e = assertThrows(RuntimeException.class, () -> controller.getActiveSubscriptions("c1"));

        assertEquals(ConnectorRegistryException.class, e.getCause().getClass());
    }
}
