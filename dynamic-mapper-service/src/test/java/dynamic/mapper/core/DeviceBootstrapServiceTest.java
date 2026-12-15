/*
 * Copyright (c) 2022-2026 Cumulocity GmbH.
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package dynamic.mapper.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.test.util.ReflectionTestUtils;

import com.cumulocity.microservice.subscription.service.MicroserviceSubscriptionsService;
import com.cumulocity.model.Agent;
import com.cumulocity.model.ID;
import com.cumulocity.model.idtype.GId;
import com.cumulocity.rest.representation.identity.ExternalIDRepresentation;

import com.cumulocity.rest.representation.inventory.ManagedObjectRepresentation;
import com.cumulocity.sdk.client.SDKException;
import com.cumulocity.sdk.client.inventory.InventoryFilter;
import com.cumulocity.sdk.client.inventory.ManagedObjectCollection;
import com.cumulocity.sdk.client.inventory.PagedManagedObjectCollectionRepresentation;

import dynamic.mapper.core.facade.IdentityFacade;
import dynamic.mapper.core.facade.InventoryFacade;
import dynamic.mapper.model.MapperServiceRepresentation;
import dynamic.mapper.model.device.DeviceToClientMapRepresentation;

class DeviceBootstrapServiceTest {

    private static final String TENANT = "t1";

    private InventoryFacade inventory;
    private IdentityFacade identity;
    private MicroserviceSubscriptionsService subscriptions;
    private IdentityResolver resolver;
    private DeviceBootstrapService service;

    @BeforeEach
    void setUp() {
        inventory = mock(InventoryFacade.class);
        identity = mock(IdentityFacade.class);
        subscriptions = mock(MicroserviceSubscriptionsService.class);
        resolver = mock(IdentityResolver.class);
        when(subscriptions.callForTenant(any(), any(Callable.class))).thenAnswer(inv -> {
            return ((Callable<?>) inv.getArgument(1)).call();
        });
        Mockito.doAnswer(inv -> {
            ((Runnable) inv.getArgument(1)).run();
            return null;
        }).when(subscriptions).runForTenant(any(), any(Runnable.class));
        service = new DeviceBootstrapService(inventory, identity, subscriptions);
        ReflectionTestUtils.setField(service, "version", "9.8.7");
    }

    private static ManagedObjectRepresentation mo(String id) {
        ManagedObjectRepresentation m = new ManagedObjectRepresentation();
        m.setId(GId.asGId(id));
        return m;
    }

    private static ExternalIDRepresentation externalIdOf(ManagedObjectRepresentation mo) {
        ExternalIDRepresentation e = new ExternalIDRepresentation();
        e.setManagedObject(mo);
        e.setExternalId("x");
        return e;
    }

    // ---------- agent ----------

    @Test
    void existingAgentIsLoadedAndNothingIsCreated() {
        ManagedObjectRepresentation stub = mo("100");
        ManagedObjectRepresentation loaded = mo("100");
        loaded.setName("loaded");
        when(resolver.resolveExternalId2GlobalId(eq(TENANT), eq(new ID(null, MapperServiceRepresentation.AGENT_ID)),
                eq(false))).thenReturn(externalIdOf(stub));
        when(inventory.get(GId.asGId("100"), false)).thenReturn(loaded);

        assertSame(loaded, service.initializeMapperServiceRepresentation(TENANT, resolver));

        verify(inventory, never()).create(any(), anyBoolean());
        verify(identity, never()).create(any(), any(), anyBoolean());
    }

    @Test
    void missingAgentIsCreatedAsAnAgentWithVersionAndRegisteredUnderItsExternalId() {
        when(resolver.resolveExternalId2GlobalId(any(), any(), anyBoolean())).thenReturn(null);
        ManagedObjectRepresentation created = mo("200");
        ArgumentCaptor<ManagedObjectRepresentation> sent = ArgumentCaptor.forClass(ManagedObjectRepresentation.class);
        when(inventory.create(sent.capture(), eq(false))).thenReturn(created);
        when(identity.create(any(), any(), eq(false))).thenReturn(externalIdOf(created));

        ManagedObjectRepresentation result = service.initializeMapperServiceRepresentation(TENANT, resolver);

        assertSame(created, result);
        ManagedObjectRepresentation body = sent.getValue();
        assertEquals(MapperServiceRepresentation.AGENT_NAME, body.getName());
        assertEquals(MapperServiceRepresentation.AGENT_TYPE, body.getType());
        assertNotNull(body.get(Agent.class), "must carry the c8y_IsAgent marker");
        Map<String, String> agent = (Map<String, String>) body.get("c8y_Agent");
        assertEquals("9.8.7", agent.get("version"));
        assertEquals("Dynamic Mapper", agent.get("name"));
        assertEquals(new ArrayList<>(), body.getProperty(MapperServiceRepresentation.MAPPING_FRAGMENT));
        verify(identity).create(created, new ID("c8y_Serial", MapperServiceRepresentation.AGENT_ID), false);
    }

    // ---------- device to client map ----------

    @Test
    void existingDeviceToClientMapIsLoaded() {
        ManagedObjectRepresentation loaded = mo("300");
        when(resolver.resolveExternalId2GlobalId(eq(TENANT),
                eq(new ID(null, DeviceToClientMapRepresentation.DEVICE_TO_CLIENT_MAP_ID)), eq(false)))
                .thenReturn(externalIdOf(mo("300")));
        when(inventory.get(GId.asGId("300"), false)).thenReturn(loaded);

        assertSame(loaded, service.initializeDeviceToClientMapRepresentation(TENANT, resolver));

        verify(inventory, never()).create(any(), anyBoolean());
    }

    @Test
    void missingDeviceToClientMapIsCreatedEmptyAndRegisteredUnderItsExternalId() {
        when(resolver.resolveExternalId2GlobalId(any(), any(), anyBoolean())).thenReturn(null);
        ManagedObjectRepresentation created = mo("400");
        ArgumentCaptor<ManagedObjectRepresentation> sent = ArgumentCaptor.forClass(ManagedObjectRepresentation.class);
        when(inventory.create(sent.capture(), eq(false))).thenReturn(created);
        when(identity.create(any(), any(), eq(false))).thenReturn(externalIdOf(created));

        assertSame(created, service.initializeDeviceToClientMapRepresentation(TENANT, resolver));

        ManagedObjectRepresentation body = sent.getValue();
        assertEquals(DeviceToClientMapRepresentation.DEVICE_TO_CLIENT_MAP_NAME, body.getName());
        assertEquals(DeviceToClientMapRepresentation.DEVICE_TO_CLIENT_MAP_TYPE, body.getType());
        assertEquals(Map.of(), body.getProperty(DeviceToClientMapRepresentation.DEVICE_TO_CLIENT_MAP_FRAGMENT));
        verify(identity).create(created,
                new ID("c8y_Serial", DeviceToClientMapRepresentation.DEVICE_TO_CLIENT_MAP_ID), false);
    }

    // ---------- lookup by id ----------

    @Test
    void managedObjectIsReadWithinTheTenantAndParentsAreOptIn() {
        ManagedObjectRepresentation m = mo("5");
        when(inventory.get(GId.asGId("5"), false, false)).thenReturn(m);
        when(inventory.get(GId.asGId("5"), false, true)).thenReturn(mo("5-with-parents"));

        assertSame(m, service.getManagedObjectForId(TENANT, "5", false));
        assertEquals("5-with-parents", service.getManagedObjectForId(TENANT, "5", false, true).getId().getValue());
        verify(subscriptions, Mockito.times(2)).callForTenant(eq(TENANT), any(Callable.class));
    }

    @Test
    void unknownDeviceYieldsNullInsteadOfAnException() {
        when(inventory.get(any(GId.class), anyBoolean(), anyBoolean())).thenThrow(new SDKException(404, "nope"));

        assertNull(service.getManagedObjectForId(TENANT, "404", false));
    }

    // ---------- by type ----------

    private void inventoryScanReturns(ManagedObjectRepresentation... mos) {
        ManagedObjectCollection collection = mock(ManagedObjectCollection.class);
        PagedManagedObjectCollectionRepresentation page = mock(PagedManagedObjectCollectionRepresentation.class);
        when(collection.get()).thenReturn(page);
        when(page.allPages()).thenReturn(List.of(mos));
        when(inventory.getManagedObjectsByFilter(any(InventoryFilter.class), anyBoolean())).thenReturn(collection);
    }

    @Test
    void managedObjectsByTypeCollectsAllPagesUsingATypeFilter() {
        ManagedObjectRepresentation a = mo("1");
        ManagedObjectRepresentation b = mo("2");
        inventoryScanReturns(a, b);

        List<ManagedObjectRepresentation> result = service.getManagedObjectsByType(TENANT, "my_type", false);

        assertEquals(List.of(a, b), result);
        ArgumentCaptor<InventoryFilter> filter = ArgumentCaptor.forClass(InventoryFilter.class);
        verify(inventory).getManagedObjectsByFilter(filter.capture(), eq(false));
        assertEquals("my_type", filter.getValue().getType());
    }

    @Test
    void managedObjectsByTypeReturnsAnEmptyListWhenTheQueryFails() {
        when(inventory.getManagedObjectsByFilter(any(), anyBoolean())).thenThrow(new SDKException(500, "boom"));

        assertEquals(List.of(), service.getManagedObjectsByType(TENANT, "t", false));
    }

    @Test
    void forEachManagedObjectByTypeStreamsEveryDeviceToTheConsumer() {
        ManagedObjectRepresentation a = mo("1");
        ManagedObjectRepresentation b = mo("2");
        inventoryScanReturns(a, b);
        List<ManagedObjectRepresentation> seen = new ArrayList<>();

        service.forEachManagedObjectByType(TENANT, "t", false, seen::add);

        assertEquals(List.of(a, b), seen);
        verify(subscriptions).runForTenant(eq(TENANT), any(Runnable.class));
    }

    @Test
    void forEachManagedObjectByTypeSurfacesAScanFailureAfterTheDevicesAlreadyProcessed() {
        ManagedObjectCollection collection = mock(ManagedObjectCollection.class);
        PagedManagedObjectCollectionRepresentation page = mock(PagedManagedObjectCollectionRepresentation.class);
        when(collection.get()).thenReturn(page);
        ManagedObjectRepresentation first = mo("1");
        SDKException pageFailure = new SDKException(503, "page 2 failed");
        when(page.allPages()).thenReturn(() -> new Iterator<>() {
            private int i;

            @Override
            public boolean hasNext() {
                return true;
            }

            @Override
            public ManagedObjectRepresentation next() {
                if (i++ == 0) {
                    return first;
                }
                throw pageFailure;
            }
        });
        when(inventory.getManagedObjectsByFilter(any(), anyBoolean())).thenReturn(collection);
        List<ManagedObjectRepresentation> seen = new ArrayList<>();

        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> service.forEachManagedObjectByType(TENANT, "my_type", false, seen::add));

        assertEquals(List.of(first), seen);
        assertTrue(e.getMessage().contains("my_type"), e.getMessage());
        assertSame(pageFailure, e.getCause());
    }
}
