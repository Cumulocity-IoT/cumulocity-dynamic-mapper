/*
 * Copyright (c) 2022-2026 Cumulocity GmbH.
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package dynamic.mapper.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.server.ResponseStatusException;

import com.cumulocity.microservice.context.ContextService;
import com.cumulocity.microservice.context.credentials.UserCredentials;

import dynamic.mapper.configuration.ServiceConfiguration;
import dynamic.mapper.configuration.ServiceConfigurationService;
import dynamic.mapper.core.DeviceToClientRegistry;
import dynamic.mapper.exception.DeviceNotFoundException;
import dynamic.mapper.exception.OutboundMappingDisabledException;
import dynamic.mapper.model.device.MapEntry;

class ClientRelationControllerTest {

    private DeviceToClientRegistry registry;
    private ServiceConfigurationService configService;
    private ServiceConfiguration config;
    private ClientRelationController controller;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        ContextService<UserCredentials> contextService = mock(ContextService.class);
        UserCredentials credentials = mock(UserCredentials.class);
        when(credentials.getTenant()).thenReturn("tenantA");
        when(contextService.getContext()).thenReturn(credentials);
        registry = mock(DeviceToClientRegistry.class);
        configService = mock(ServiceConfigurationService.class);
        config = mock(ServiceConfiguration.class);
        when(config.getOutboundMappingEnabled()).thenReturn(true);
        when(configService.getServiceConfiguration("tenantA")).thenReturn(config);
        controller = new ClientRelationController(contextService, registry, configService);
    }

    private static void assertStatus(HttpStatus expected, ResponseStatusException e) {
        assertEquals(expected.value(), e.getStatusCode().value());
    }

    @Test
    void addOrUpdateStoresRelationsForCallersTenantAndEchoesBody() {
        List<String> devices = List.of("d1", "d2");

        ResponseEntity<Map<String, Object>> res = controller.addOrUpdateClientRelations("c1", devices);

        assertEquals(HttpStatus.OK, res.getStatusCode());
        assertEquals("c1", res.getBody().get("clientId"));
        assertEquals(devices, res.getBody().get("deviceIds"));
        verify(registry).addOrUpdateClientRelations("tenantA", "c1", devices);
    }

    @Test
    void addOrUpdateMapsDeviceNotFoundTo404() {
        doThrow(new DeviceNotFoundException("device x missing"))
                .when(registry).addOrUpdateClientRelations(anyString(), anyString(), any());

        ResponseStatusException e = assertThrows(ResponseStatusException.class,
                () -> controller.addOrUpdateClientRelations("c1", List.of("x")));

        assertStatus(HttpStatus.NOT_FOUND, e);
        assertEquals("device x missing", e.getReason());
    }

    @Test
    void addOrUpdateMapsUnexpectedFailureTo500() {
        doThrow(new IllegalStateException("boom"))
                .when(registry).addOrUpdateClientRelations(anyString(), anyString(), any());

        ResponseStatusException e = assertThrows(ResponseStatusException.class,
                () -> controller.addOrUpdateClientRelations("c1", List.of("x")));

        assertStatus(HttpStatus.INTERNAL_SERVER_ERROR, e);
        assertEquals("boom", e.getReason());
    }

    @Test
    void addOrUpdatePassesResponseStatusExceptionThroughUnchanged() {
        ResponseStatusException original = new ResponseStatusException(HttpStatus.CONFLICT, "conflict");
        doThrow(original).when(registry).addOrUpdateClientRelations(anyString(), anyString(), any());

        ResponseStatusException e = assertThrows(ResponseStatusException.class,
                () -> controller.addOrUpdateClientRelations("c1", List.of("x")));

        assertSame(original, e);
    }

    @Test
    void everyEndpointRefusesWhenOutboundMappingIsDisabled() {
        when(config.getOutboundMappingEnabled()).thenReturn(false);

        assertThrows(OutboundMappingDisabledException.class,
                () -> controller.addOrUpdateClientRelations("c", List.of("d")));
        assertThrows(OutboundMappingDisabledException.class, () -> controller.getAllClientRelations());
        assertThrows(OutboundMappingDisabledException.class, () -> controller.getDevicesForClient("c"));
        assertThrows(OutboundMappingDisabledException.class, () -> controller.removeRelationForDevice("d"));
        assertThrows(OutboundMappingDisabledException.class, () -> controller.removeAllRelationsForClient("c"));
        assertThrows(OutboundMappingDisabledException.class, () -> controller.getClientForDevice("d"));
        assertThrows(OutboundMappingDisabledException.class, () -> controller.getAllClients());
        assertThrows(OutboundMappingDisabledException.class, () -> controller.clearAllClientRelations());
        verify(registry, never()).clearCacheDeviceToClient(anyString());
        verify(registry, never()).addOrUpdateClientRelations(anyString(), anyString(), any());
    }

    @Test
    void getAllClientRelationsConvertsMapToEntriesAndCounts() {
        Map<String, String> relations = new LinkedHashMap<>();
        relations.put("d1", "c1");
        relations.put("d2", "c2");
        when(registry.getAllClientRelations("tenantA")).thenReturn(relations);

        ResponseEntity<Map<String, Object>> res = controller.getAllClientRelations();

        assertEquals(2, res.getBody().get("totalRelations"));
        @SuppressWarnings("unchecked")
        List<MapEntry> entries = (List<MapEntry>) res.getBody().get("relations");
        assertEquals("d1", entries.get(0).getId());
        assertEquals("c1", entries.get(0).getClient());
        assertEquals("d2", entries.get(1).getId());
        assertEquals("c2", entries.get(1).getClient());
    }

    @Test
    void getAllClientRelationsMapsFailureTo500() {
        when(registry.getAllClientRelations("tenantA")).thenThrow(new IllegalStateException("cache down"));

        ResponseStatusException e = assertThrows(ResponseStatusException.class,
                () -> controller.getAllClientRelations());

        assertStatus(HttpStatus.INTERNAL_SERVER_ERROR, e);
        assertEquals("cache down", e.getReason());
    }

    @Test
    void getDevicesForClientReturnsDevicesAndCount() {
        when(registry.getDevicesForClient("tenantA", "c1")).thenReturn(List.of("d1", "d2", "d3"));

        Map<String, Object> body = controller.getDevicesForClient("c1").getBody();

        assertEquals("c1", body.get("clientId"));
        assertEquals(3, body.get("deviceCount"));
        assertEquals(List.of("d1", "d2", "d3"), body.get("devices"));
    }

    @Test
    void getDevicesForClientIs404WhenClientHasNoDevices() {
        when(registry.getDevicesForClient("tenantA", "c1")).thenReturn(List.of());

        ResponseStatusException e = assertThrows(ResponseStatusException.class,
                () -> controller.getDevicesForClient("c1"));

        assertStatus(HttpStatus.NOT_FOUND, e);
        assertTrue(e.getReason().contains("c1"));
    }

    @Test
    void getDevicesForClientMapsFailureTo500() {
        when(registry.getDevicesForClient("tenantA", "c1")).thenThrow(new IllegalStateException("x"));

        ResponseStatusException e = assertThrows(ResponseStatusException.class,
                () -> controller.getDevicesForClient("c1"));

        assertStatus(HttpStatus.INTERNAL_SERVER_ERROR, e);
    }

    @Test
    void removeRelationForDeviceReportsPreviousClient() {
        when(registry.resolveDeviceToClient("tenantA", "d1")).thenReturn("c9");

        Map<String, String> body = controller.removeRelationForDevice("d1").getBody();

        assertEquals("d1", body.get("deviceId"));
        assertEquals("c9", body.get("previousClientId"));
        assertEquals("removed", body.get("status"));
        verify(registry).removeClientRelation("tenantA", "d1");
    }

    @Test
    void removeRelationForDeviceIs404WithoutExistingMappingAndRemovesNothing() {
        when(registry.resolveDeviceToClient("tenantA", "d1")).thenReturn(null);

        ResponseStatusException e = assertThrows(ResponseStatusException.class,
                () -> controller.removeRelationForDevice("d1"));

        assertStatus(HttpStatus.NOT_FOUND, e);
        verify(registry, never()).removeClientRelation(anyString(), anyString());
    }

    @Test
    void removeRelationForDeviceMapsDeviceNotFoundAnd500() {
        when(registry.resolveDeviceToClient("tenantA", "d1")).thenReturn("c1");
        doThrow(new DeviceNotFoundException("gone")).when(registry).removeClientRelation("tenantA", "d1");
        ResponseStatusException notFound = assertThrows(ResponseStatusException.class,
                () -> controller.removeRelationForDevice("d1"));
        assertStatus(HttpStatus.NOT_FOUND, notFound);
        assertEquals("gone", notFound.getReason());

        doThrow(new IllegalStateException("io")).when(registry).removeClientRelation("tenantA", "d1");
        ResponseStatusException failure = assertThrows(ResponseStatusException.class,
                () -> controller.removeRelationForDevice("d1"));
        assertStatus(HttpStatus.INTERNAL_SERVER_ERROR, failure);
    }

    @Test
    void removeAllRelationsForClientReturnsRemovedDevices() {
        when(registry.getDevicesForClient("tenantA", "c1")).thenReturn(List.of("d1", "d2"));

        Map<String, Object> body = controller.removeAllRelationsForClient("c1").getBody();

        assertEquals(2, body.get("removedDeviceCount"));
        assertEquals(List.of("d1", "d2"), body.get("removedDevices"));
        assertEquals("removed", body.get("status"));
        verify(registry).removeClientById("tenantA", "c1");
    }

    @Test
    void removeAllRelationsForClientIs404WhenNoneAndMapsFailureTo500() {
        when(registry.getDevicesForClient("tenantA", "c1")).thenReturn(List.of());
        ResponseStatusException notFound = assertThrows(ResponseStatusException.class,
                () -> controller.removeAllRelationsForClient("c1"));
        assertStatus(HttpStatus.NOT_FOUND, notFound);
        verify(registry, never()).removeClientById(anyString(), anyString());

        when(registry.getDevicesForClient("tenantA", "c2")).thenReturn(List.of("d"));
        doThrow(new IllegalStateException("bad")).when(registry).removeClientById("tenantA", "c2");
        ResponseStatusException failure = assertThrows(ResponseStatusException.class,
                () -> controller.removeAllRelationsForClient("c2"));
        assertStatus(HttpStatus.INTERNAL_SERVER_ERROR, failure);
    }

    @Test
    void getClientForDeviceResolvesClient() {
        when(registry.resolveDeviceToClient("tenantA", "d1")).thenReturn("c1");

        Map<String, String> body = controller.getClientForDevice("d1").getBody();

        assertEquals(Map.of("deviceId", "d1", "clientId", "c1"), body);
    }

    @Test
    void getClientForDeviceErrorMapping() {
        when(registry.resolveDeviceToClient("tenantA", "none")).thenReturn(null);
        assertStatus(HttpStatus.NOT_FOUND, assertThrows(ResponseStatusException.class,
                () -> controller.getClientForDevice("none")));

        when(registry.resolveDeviceToClient("tenantA", "nf")).thenThrow(new DeviceNotFoundException("nf"));
        assertStatus(HttpStatus.NOT_FOUND, assertThrows(ResponseStatusException.class,
                () -> controller.getClientForDevice("nf")));

        when(registry.resolveDeviceToClient("tenantA", "err")).thenThrow(new IllegalStateException("e"));
        assertStatus(HttpStatus.INTERNAL_SERVER_ERROR, assertThrows(ResponseStatusException.class,
                () -> controller.getClientForDevice("err")));
    }

    @Test
    void getAllClientsReturnsCountAndList() {
        when(registry.getAllClients("tenantA")).thenReturn(List.of("c1", "c2"));

        Map<String, Object> body = controller.getAllClients().getBody();

        assertEquals(2, body.get("clientCount"));
        assertEquals(List.of("c1", "c2"), body.get("clients"));
    }

    @Test
    void getAllClientsMapsFailureTo500() {
        when(registry.getAllClients("tenantA")).thenThrow(new IllegalStateException("e"));
        assertStatus(HttpStatus.INTERNAL_SERVER_ERROR,
                assertThrows(ResponseStatusException.class, () -> controller.getAllClients()));
    }

    @Test
    void clearAllClientRelationsReportsCountAndClearsOwnTenantOnly() {
        when(registry.getAllClientRelations("tenantA")).thenReturn(Map.of("d1", "c1", "d2", "c1"));

        Map<String, Object> body = controller.clearAllClientRelations().getBody();

        assertEquals(2, body.get("removedMappings"));
        verify(registry).clearCacheDeviceToClient("tenantA");
        verify(registry, never()).clearCacheDeviceToClient("tenantB");
    }

    @Test
    void clearAllClientRelationsMapsFailureTo500() {
        when(registry.getAllClientRelations("tenantA")).thenThrow(new IllegalStateException("e"));
        assertStatus(HttpStatus.INTERNAL_SERVER_ERROR,
                assertThrows(ResponseStatusException.class, () -> controller.clearAllClientRelations()));
    }
}
