/*
 * Copyright (c) 2022-2026 Cumulocity GmbH.
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package dynamic.mapper.notification;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.InOrder;
import org.mockito.Mockito;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.server.ResponseStatusException;

import com.cumulocity.microservice.context.ContextService;
import com.cumulocity.microservice.context.credentials.UserCredentials;
import com.cumulocity.rest.representation.inventory.ManagedObjectRepresentation;

import dynamic.mapper.configuration.ServiceConfiguration;
import dynamic.mapper.configuration.ServiceConfigurationService;
import dynamic.mapper.core.C8YAgent;
import dynamic.mapper.core.ServiceRegistry;
import dynamic.mapper.exception.OutboundMappingDisabledException;
import dynamic.mapper.model.API;
import dynamic.mapper.model.device.Device;

/**
 * Success paths, paging switches and error mapping of {@link NotificationSubscriptionController}.
 * The request validation (400) cases are in {@code NotificationSubscriptionControllerTest}.
 */
class NotificationSubscriptionControllerEndpointsTest {

    private static final String TENANT = "t1";

    private C8YAgent c8yAgent;
    private NotificationSubscriber subscriber;
    private NotificationSubscriptionService subscriptionService;
    private ServiceConfiguration config;
    private NotificationSubscriptionController controller;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        ContextService<UserCredentials> contextService = mock(ContextService.class);
        UserCredentials credentials = mock(UserCredentials.class);
        when(credentials.getTenant()).thenReturn(TENANT);
        when(contextService.getContext()).thenReturn(credentials);
        ServiceConfigurationService configService = mock(ServiceConfigurationService.class);
        config = mock(ServiceConfiguration.class);
        when(config.getOutboundMappingEnabled()).thenReturn(true);
        when(configService.getServiceConfiguration(TENANT)).thenReturn(config);
        c8yAgent = mock(C8YAgent.class);
        subscriber = mock(NotificationSubscriber.class);
        subscriptionService = mock(NotificationSubscriptionService.class);
        controller = new NotificationSubscriptionController(c8yAgent, contextService, mock(ServiceRegistry.class),
                subscriber, configService, subscriptionService);
    }

    private static NotificationSubscriptionRequest request(List<Device> devices, List<String> types) {
        NotificationSubscriptionRequest r = new NotificationSubscriptionRequest();
        r.setApi(API.ALL);
        r.setDevices(devices);
        r.setTypes(types);
        return r;
    }

    private static Device device(String id) {
        Device d = new Device();
        d.setId(id);
        return d;
    }

    private static int status(ResponseStatusException e) {
        return e.getStatusCode().value();
    }

    // ---- create / update device subscription ------------------------------------------------

    @Test
    void createSubscriptionDelegatesWithStaticBucketAndReturnsResponse() {
        NotificationSubscriptionRequest req = request(List.of(device("d1")), null);
        NotificationSubscriptionResponse resp = NotificationSubscriptionResponse.builder()
                .devices(List.of(device("d1"))).build();
        when(subscriptionService.createDeviceSubscription(TENANT, req, Utils.STATIC_DEVICE_SUBSCRIPTION))
                .thenReturn(resp);

        ResponseEntity<NotificationSubscriptionResponse> res = controller.createSubscription(req);

        assertEquals(HttpStatus.OK, res.getStatusCode());
        assertSame(resp, res.getBody());
    }

    @Test
    void createSubscriptionRejectsEmptyAndMissingDeviceList() {
        assertEquals(400, status(assertThrows(ResponseStatusException.class,
                () -> controller.createSubscription(request(new ArrayList<>(), null)))));
        assertEquals(400, status(assertThrows(ResponseStatusException.class,
                () -> controller.createSubscription(request(null, null)))));
        verify(subscriptionService, never()).createDeviceSubscription(anyString(), any(), anyString());
    }

    @Test
    void createSubscriptionHandlesResponseWithoutDevicesAndMapsFailureTo500() {
        NotificationSubscriptionRequest ok = request(List.of(device("d1")), null);
        when(subscriptionService.createDeviceSubscription(TENANT, ok, Utils.STATIC_DEVICE_SUBSCRIPTION))
                .thenReturn(NotificationSubscriptionResponse.builder().build());
        assertEquals(HttpStatus.OK, controller.createSubscription(ok).getStatusCode());

        NotificationSubscriptionRequest bad = request(List.of(device("d2")), null);
        when(subscriptionService.createDeviceSubscription(TENANT, bad, Utils.STATIC_DEVICE_SUBSCRIPTION))
                .thenThrow(new IllegalStateException("api down"));
        ResponseStatusException e = assertThrows(ResponseStatusException.class,
                () -> controller.createSubscription(bad));
        assertEquals(500, status(e));
        assertEquals("api down", e.getReason());
    }

    @Test
    void createSubscriptionKeepsDeliberate4xxFromService() {
        NotificationSubscriptionRequest req = request(List.of(device("d1")), null);
        when(subscriptionService.createDeviceSubscription(TENANT, req, Utils.STATIC_DEVICE_SUBSCRIPTION))
                .thenThrow(new ResponseStatusException(HttpStatus.CONFLICT, "dup"));

        assertEquals(409, status(assertThrows(ResponseStatusException.class,
                () -> controller.createSubscription(req))));
    }

    @Test
    void everyEndpointRefusesWhenOutboundMappingIsDisabled() {
        when(config.getOutboundMappingEnabled()).thenReturn(false);
        NotificationSubscriptionRequest req = request(List.of(device("d1")), List.of("t"));

        assertThrows(OutboundMappingDisabledException.class, () -> controller.createSubscription(req));
        assertThrows(OutboundMappingDisabledException.class,
                () -> controller.updateSubscription(req, Utils.STATIC_DEVICE_SUBSCRIPTION));
        assertThrows(OutboundMappingDisabledException.class,
                () -> controller.getSubscriptions(Utils.STATIC_DEVICE_SUBSCRIPTION, null, null, true, null, null, null));
        assertThrows(OutboundMappingDisabledException.class,
                () -> controller.deleteSubscription("d", Utils.STATIC_DEVICE_SUBSCRIPTION));
        assertThrows(OutboundMappingDisabledException.class, () -> controller.updateGroupSubscription(req));
        assertThrows(OutboundMappingDisabledException.class,
                () -> controller.getGroupSubscriptions(null, null, true));
        assertThrows(OutboundMappingDisabledException.class, () -> controller.deleteGroupSubscription("g"));
        assertThrows(OutboundMappingDisabledException.class, () -> controller.getTypeSubscriptions());
        assertThrows(OutboundMappingDisabledException.class, () -> controller.updateTypeSubscription(req));
        assertThrows(OutboundMappingDisabledException.class, () -> controller.resyncTypeSubscription("t"));
        assertThrows(OutboundMappingDisabledException.class, () -> controller.resyncTypeSubscriptionByParam("t"));
        verify(subscriber, never()).resyncTypeSubscription(anyString(), anyString());
        verify(subscriber, never()).updateSubscriptionByType(anyString(), any());
    }

    @Test
    void updateSubscriptionTargetsTheRequestedBucketAndMapsErrors() {
        NotificationSubscriptionRequest req = request(List.of(device("d1")), null);
        NotificationSubscriptionResponse resp = NotificationSubscriptionResponse.builder().build();
        when(subscriptionService.updateDeviceSubscription(TENANT, req, Utils.DYNAMIC_DEVICE_SUBSCRIPTION))
                .thenReturn(resp);

        assertSame(resp, controller.updateSubscription(req, Utils.DYNAMIC_DEVICE_SUBSCRIPTION).getBody());

        when(subscriptionService.updateDeviceSubscription(TENANT, req, Utils.STATIC_DEVICE_SUBSCRIPTION))
                .thenThrow(new IllegalStateException("x"));
        assertEquals(500, status(assertThrows(ResponseStatusException.class,
                () -> controller.updateSubscription(req, Utils.STATIC_DEVICE_SUBSCRIPTION))));

        NotificationSubscriptionRequest forbidden = request(List.of(device("d2")), null);
        when(subscriptionService.updateDeviceSubscription(TENANT, forbidden, Utils.STATIC_DEVICE_SUBSCRIPTION))
                .thenThrow(new ResponseStatusException(HttpStatus.FORBIDDEN, "no"));
        assertEquals(403, status(assertThrows(ResponseStatusException.class,
                () -> controller.updateSubscription(forbidden, Utils.STATIC_DEVICE_SUBSCRIPTION))));
    }

    // ---- get device subscriptions -----------------------------------------------------------

    @Test
    void getSubscriptionsWithoutPageSizeReturnsFullList() {
        NotificationSubscriptionResponse full = NotificationSubscriptionResponse.builder().build();
        when(subscriber.getSubscriptionsDevices(TENANT, null, Utils.STATIC_DEVICE_SUBSCRIPTION)).thenReturn(full);

        ResponseEntity<NotificationSubscriptionResponse> res = controller.getSubscriptions(
                Utils.STATIC_DEVICE_SUBSCRIPTION, 3, null, true, "x", null, null);

        assertSame(full, res.getBody());
        verify(subscriber, never()).getSubscriptionsDevices(anyString(), any(), anyString(), anyInt(), anyInt(),
                ArgumentMatchers.anyBoolean(), any(), any(), any());
    }

    @Test
    void getSubscriptionsWithPageSizeIsPagedAndDefaultsToFirstPage() {
        NotificationSubscriptionResponse page1 = NotificationSubscriptionResponse.builder().build();
        NotificationSubscriptionResponse page4 = NotificationSubscriptionResponse.builder().build();
        when(subscriber.getSubscriptionsDevices(TENANT, null, Utils.DYNAMIC_DEVICE_SUBSCRIPTION, 1, 20, false,
                "temp", "name", "desc")).thenReturn(page1);
        when(subscriber.getSubscriptionsDevices(TENANT, null, Utils.DYNAMIC_DEVICE_SUBSCRIPTION, 4, 20, false,
                "temp", "name", "desc")).thenReturn(page4);

        assertSame(page1, controller.getSubscriptions(Utils.DYNAMIC_DEVICE_SUBSCRIPTION, null, 20, false, "temp",
                "name", "desc").getBody());
        assertSame(page4, controller.getSubscriptions(Utils.DYNAMIC_DEVICE_SUBSCRIPTION, 4, 20, false, "temp",
                "name", "desc").getBody());
    }

    @Test
    void getSubscriptionsFailureIs500() {
        when(subscriber.getSubscriptionsDevices(TENANT, null, Utils.STATIC_DEVICE_SUBSCRIPTION))
                .thenThrow(new IllegalStateException("inventory"));

        assertEquals(500, status(assertThrows(ResponseStatusException.class, () -> controller.getSubscriptions(
                Utils.STATIC_DEVICE_SUBSCRIPTION, null, null, true, null, null, null))));
    }

    // ---- delete device subscription ---------------------------------------------------------

    @Test
    void deleteSubscriptionUnsubscribesTheLookedUpDevice() {
        ManagedObjectRepresentation mor = new ManagedObjectRepresentation();
        when(c8yAgent.getManagedObjectForId(TENANT, "d1", false)).thenReturn(mor);

        ResponseEntity<?> res = controller.deleteSubscription("d1", Utils.STATIC_DEVICE_SUBSCRIPTION);

        assertEquals(HttpStatus.OK, res.getStatusCode());
        verify(subscriber).unsubscribeDeviceAndDisconnect(TENANT, mor, Utils.STATIC_DEVICE_SUBSCRIPTION);
    }

    @Test
    void deleteSubscriptionForUnknownDeviceIs404() {
        when(c8yAgent.getManagedObjectForId(TENANT, "gone", false)).thenReturn(null);

        ResponseStatusException e = assertThrows(ResponseStatusException.class,
                () -> controller.deleteSubscription("gone", Utils.STATIC_DEVICE_SUBSCRIPTION));

        assertEquals(404, status(e));
        assertEquals("Device with id gone not found", e.getReason());
        verify(subscriber, never()).unsubscribeDeviceAndDisconnect(anyString(), any(), anyString());
    }

    @Test
    void deleteSubscriptionFailureIs500() {
        ManagedObjectRepresentation mor = new ManagedObjectRepresentation();
        when(c8yAgent.getManagedObjectForId(TENANT, "d1", false)).thenReturn(mor);
        doThrow(new IllegalStateException("ws")).when(subscriber)
                .unsubscribeDeviceAndDisconnect(TENANT, mor, Utils.STATIC_DEVICE_SUBSCRIPTION);

        assertEquals(500, status(assertThrows(ResponseStatusException.class,
                () -> controller.deleteSubscription("d1", Utils.STATIC_DEVICE_SUBSCRIPTION))));
    }

    // ---- groups -----------------------------------------------------------------------------

    @Test
    void updateGroupSubscriptionReturnsServiceResponseAndMapsFailure() {
        NotificationSubscriptionRequest req = request(List.of(device("g1")), null);
        NotificationSubscriptionResponse resp = NotificationSubscriptionResponse.builder().build();
        when(subscriptionService.updateGroupSubscription(TENANT, req)).thenReturn(resp);
        assertSame(resp, controller.updateGroupSubscription(req).getBody());

        NotificationSubscriptionRequest bad = request(List.of(device("g2")), null);
        when(subscriptionService.updateGroupSubscription(TENANT, bad)).thenThrow(new IllegalStateException("x"));
        assertEquals(500, status(assertThrows(ResponseStatusException.class,
                () -> controller.updateGroupSubscription(bad))));
    }

    @Test
    void getGroupSubscriptionsPagesOnlyWhenPageSizeGiven() {
        NotificationSubscriptionResponse full = NotificationSubscriptionResponse.builder().build();
        NotificationSubscriptionResponse paged = NotificationSubscriptionResponse.builder().build();
        when(subscriber.getSubscriptionsByDeviceGroup(TENANT)).thenReturn(full);
        when(subscriber.getSubscriptionsByDeviceGroup(TENANT, 1, 10, true)).thenReturn(paged);

        assertSame(full, controller.getGroupSubscriptions(5, null, true).getBody());
        assertSame(paged, controller.getGroupSubscriptions(null, 10, true).getBody());
    }

    @Test
    void getGroupSubscriptionsFailureIs500() {
        when(subscriber.getSubscriptionsByDeviceGroup(TENANT)).thenThrow(new IllegalStateException("x"));

        assertEquals(500, status(assertThrows(ResponseStatusException.class,
                () -> controller.getGroupSubscriptions(null, null, true))));
    }

    @Test
    void deleteGroupSubscriptionDeletesLookedUpGroupOr404() {
        ManagedObjectRepresentation mor = new ManagedObjectRepresentation();
        when(c8yAgent.getManagedObjectForId(TENANT, "g1", false)).thenReturn(mor);
        when(c8yAgent.getManagedObjectForId(TENANT, "nf", false)).thenReturn(null);

        assertEquals(HttpStatus.OK, controller.deleteGroupSubscription("g1").getStatusCode());
        verify(subscriptionService).deleteGroupSubscription(TENANT, mor);

        ResponseStatusException e = assertThrows(ResponseStatusException.class,
                () -> controller.deleteGroupSubscription("nf"));
        assertEquals(404, status(e));
        assertEquals("Device group with id nf not found", e.getReason());
    }

    @Test
    void deleteGroupSubscriptionFailureIs500() {
        ManagedObjectRepresentation mor = new ManagedObjectRepresentation();
        when(c8yAgent.getManagedObjectForId(TENANT, "g1", false)).thenReturn(mor);
        doThrow(new IllegalStateException("x")).when(subscriptionService).deleteGroupSubscription(TENANT, mor);

        assertEquals(500, status(assertThrows(ResponseStatusException.class,
                () -> controller.deleteGroupSubscription("g1"))));
    }

    // ---- types ------------------------------------------------------------------------------

    @Test
    void getTypeSubscriptionsReturnsSubscriberResultOrMaps500() {
        NotificationSubscriptionResponse resp = NotificationSubscriptionResponse.builder().build();
        when(subscriber.getSubscriptionsByDeviceType(TENANT)).thenReturn(resp);
        assertSame(resp, controller.getTypeSubscriptions().getBody());

        when(subscriber.getSubscriptionsByDeviceType(TENANT)).thenThrow(new IllegalStateException("x"));
        assertEquals(500, status(assertThrows(ResponseStatusException.class,
                () -> controller.getTypeSubscriptions())));
    }

    @Test
    void updateTypeSubscriptionInitializesManagementClientThenAppliesTypes() {
        List<String> types = List.of("typeA", "typeB");
        NotificationSubscriptionResponse resp = NotificationSubscriptionResponse.builder().types(types).build();
        when(subscriber.updateSubscriptionByType(TENANT, types)).thenReturn(resp);

        ResponseEntity<NotificationSubscriptionResponse> res = controller
                .updateTypeSubscription(request(null, types));

        assertSame(resp, res.getBody());
        InOrder order = Mockito.inOrder(subscriber);
        order.verify(subscriber).initializeManagementClient(TENANT);
        order.verify(subscriber).updateSubscriptionByType(TENANT, types);
    }

    @Test
    void updateTypeSubscriptionAllowsEmptyListToClearSelection() {
        List<String> none = new ArrayList<>();
        when(subscriber.updateSubscriptionByType(TENANT, none))
                .thenReturn(NotificationSubscriptionResponse.builder().build());

        assertEquals(HttpStatus.OK, controller.updateTypeSubscription(request(null, none)).getStatusCode());
        verify(subscriber).updateSubscriptionByType(TENANT, none);
    }

    @Test
    void updateTypeSubscriptionFailureIs500() {
        List<String> types = List.of("t");
        when(subscriber.updateSubscriptionByType(TENANT, types)).thenThrow(new IllegalStateException("x"));

        assertEquals(500, status(assertThrows(ResponseStatusException.class,
                () -> controller.updateTypeSubscription(request(null, types)))));
    }

    // ---- resync -----------------------------------------------------------------------------

    @Test
    void resyncAcceptsBothPathAndParamVariants() {
        assertEquals(HttpStatus.ACCEPTED, controller.resyncTypeSubscription("typeA").getStatusCode());
        assertEquals(HttpStatus.ACCEPTED, controller.resyncTypeSubscriptionByParam("a/b").getStatusCode());

        verify(subscriber).resyncTypeSubscription(TENANT, "typeA");
        verify(subscriber).resyncTypeSubscription(TENANT, "a/b");
    }

    @Test
    void resyncMapsIllegalArgumentTo400IllegalStateTo409AndOthersTo500() {
        doThrow(new IllegalArgumentException("not configured")).when(subscriber)
                .resyncTypeSubscription(TENANT, "bad");
        doThrow(new IllegalStateException("already running")).when(subscriber)
                .resyncTypeSubscription(TENANT, "busy");
        doThrow(new RuntimeException("io")).when(subscriber).resyncTypeSubscription(TENANT, "err");

        ResponseStatusException e400 = assertThrows(ResponseStatusException.class,
                () -> controller.resyncTypeSubscription("bad"));
        ResponseStatusException e409 = assertThrows(ResponseStatusException.class,
                () -> controller.resyncTypeSubscriptionByParam("busy"));
        ResponseStatusException e500 = assertThrows(ResponseStatusException.class,
                () -> controller.resyncTypeSubscription("err"));

        assertEquals(400, status(e400));
        assertEquals("not configured", e400.getReason());
        assertEquals(409, status(e409));
        assertEquals("already running", e409.getReason());
        assertEquals(500, status(e500));
    }
}
