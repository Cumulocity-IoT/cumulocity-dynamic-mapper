/*
 * Copyright (c) 2022-2026 Cumulocity GmbH.
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package dynamic.mapper.notification;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import com.cumulocity.rest.representation.inventory.ManagedObjectRepresentation;

import dynamic.mapper.configuration.ConnectorConfiguration;
import dynamic.mapper.core.InventoryCacheSubscriptionRequest;
import dynamic.mapper.core.InventoryCacheSubscriptionRequest.Action;
import dynamic.mapper.core.TenantInitContext;
import dynamic.mapper.notification.service.DeviceDiscoveryService;
import dynamic.mapper.notification.service.MessagingManagementService;
import dynamic.mapper.notification.service.MqttPushManager;
import dynamic.mapper.notification.service.NotificationConnectionManager;
import dynamic.mapper.notification.service.SubscriptionManager;
import dynamic.mapper.notification.service.SubscriptionQueryService;
import dynamic.mapper.notification.service.TokenManager;
import dynamic.mapper.processor.outbound.OutboundMessageDispatcher;

/**
 * The decisions {@link NotificationSubscriber} makes itself, as opposed to forwarding: teardown order and
 * resilience, orphaned-subscriber clean-up and sweeping, subscriber naming and event dispatch.
 */
class NotificationSubscriberBehaviorTest {

    private static final String TENANT = "t1";

    private final SubscriptionManager subscriptionManager = mock(SubscriptionManager.class);
    private final NotificationConnectionManager connectionManager = mock(NotificationConnectionManager.class);
    private final MqttPushManager mqttPushManager = mock(MqttPushManager.class);
    private final TokenManager tokenManager = mock(TokenManager.class);
    private final MessagingManagementService messaging = mock(MessagingManagementService.class);
    private final OutboundDispatcherRegistry dispatchers = mock(OutboundDispatcherRegistry.class);
    private final DeviceDiscoveryService discovery = mock(DeviceDiscoveryService.class);
    private final SubscriptionQueryService queryService = mock(SubscriptionQueryService.class);
    private NotificationSubscriber subscriber;

    @BeforeEach
    void setUp() {
        subscriber = new NotificationSubscriber(subscriptionManager, connectionManager, mqttPushManager,
                tokenManager, messaging, dispatchers, discovery, queryService);
        // the manager runs the sweep inside the tenant context; here that is just "run it"
        doAnswer(inv -> {
            Runnable r = inv.getArgument(1);
            r.run();
            return null;
        }).when(connectionManager).runAsTenant(eq(TENANT), any(Runnable.class));
    }

    private static ConnectorConfiguration connector(String id, boolean enabled) {
        ConnectorConfiguration c = new ConnectorConfiguration();
        c.setIdentifier(id);
        c.setEnabled(enabled);
        return c;
    }

    // ---- tenant lifecycle ----

    @Test
    void registerWithConnectionManager_handsOverThisBean() {
        subscriber.registerWithConnectionManager();

        verify(connectionManager).setClientOperations(subscriber);
    }

    @Test
    void initializeTenant_createsTheDispatcherRegistryEntry_andStopDisconnects() {
        subscriber.initializeTenant(new TenantInitContext(TENANT, null, null, null, null));
        subscriber.stopTenant(TENANT);

        verify(dispatchers).initializeTenant(TENANT);
        verify(connectionManager).disconnect(TENANT);
    }

    @Test
    void removeTenant_unsubscribesBeforeDroppingTokensAndState() {
        subscriber.removeTenant(TENANT);

        InOrder order = inOrder(dispatchers, tokenManager, connectionManager, subscriptionManager);
        order.verify(dispatchers).removeTenant(TENANT);
        order.verify(tokenManager).unsubscribeDeviceSubscriber(TENANT);
        order.verify(tokenManager).unsubscribeDeviceGroupSubscriber(TENANT);
        order.verify(connectionManager).removeTenant(TENANT);
        order.verify(tokenManager).removeTenant(TENANT);
        order.verify(subscriptionManager).removeTenant(TENANT);
    }

    @Test
    void removeTenant_failingUnsubscribeDoesNotSkipTheRemainingTeardown() {
        doThrow(new IllegalStateException("c8y down")).when(tokenManager).unsubscribeDeviceSubscriber(TENANT);
        doThrow(new IllegalStateException("c8y down")).when(tokenManager).unsubscribeDeviceGroupSubscriber(TENANT);

        subscriber.removeTenant(TENANT);

        verify(connectionManager).removeTenant(TENANT);
        verify(tokenManager).removeTenant(TENANT);
        verify(subscriptionManager).removeTenant(TENANT);
    }

    @Test
    void cleanup_stopsEveryManagerEvenWhenOneFails() {
        doThrow(new IllegalStateException("x")).when(connectionManager).cleanup();
        doThrow(new IllegalStateException("y")).when(tokenManager).cleanup();

        subscriber.cleanup();

        verify(mqttPushManager).cleanup();
    }

    // ---- events and connectors ----

    @Test
    void inventoryCacheRequests_areRoutedByAction() {
        ManagedObjectRepresentation mor = new ManagedObjectRepresentation();

        subscriber.onInventoryCacheSubscriptionRequest(new InventoryCacheSubscriptionRequest(Action.SUBSCRIBE, TENANT, mor));
        verify(subscriptionManager).subscribeMOForInventoryCacheUpdates(TENANT, mor);

        subscriber.onInventoryCacheSubscriptionRequest(new InventoryCacheSubscriptionRequest(Action.UNSUBSCRIBE, TENANT, mor));
        verify(subscriptionManager).unsubscribeMOForInventoryCacheUpdates(TENANT, mor);

        subscriber.onInventoryCacheSubscriptionRequest(new InventoryCacheSubscriptionRequest(Action.UNSUBSCRIBE_ALL, TENANT, null));
        verify(subscriptionManager).unsubscribeAllMOForInventoryCacheUpdates(TENANT);
        verify(subscriptionManager, never()).subscribeByDeviceGroup(anyString(), any());
    }

    @Test
    void addAndRemoveConnector_updateTheRegistryAndTheConnections() {
        OutboundMessageDispatcher dispatcher = mock(OutboundMessageDispatcher.class);

        subscriber.addConnector(TENANT, "c1", dispatcher);
        subscriber.removeConnector(TENANT, "c1");

        verify(dispatchers).add(TENANT, "c1", dispatcher);
        InOrder order = inOrder(dispatchers, connectionManager);
        order.verify(dispatchers).remove(TENANT, "c1");
        order.verify(connectionManager).handleConnectorRemoval(TENANT, "c1");
    }

    @Test
    void unsubscribeBySubscriberName_usesStaticAndDynamicNamesWithTheSuffix() {
        subscriber.unsubscribeDeviceSubscribersByName(TENANT, "c1", "-local");
        subscriber.unsubscribeDeviceSubscribersByName(TENANT, "c2", null);

        verify(tokenManager).unsubscribeBySubscriberName(Utils.STATIC_DEVICE_SUBSCRIPTION,
                Utils.STATIC_DEVICE_SUBSCRIBER + "c1-local");
        verify(tokenManager).unsubscribeBySubscriberName(Utils.DYNAMIC_DEVICE_SUBSCRIPTION,
                Utils.DYNAMIC_DEVICE_SUBSCRIBER + "c1-local");
        verify(tokenManager).unsubscribeBySubscriberName(Utils.STATIC_DEVICE_SUBSCRIPTION,
                Utils.STATIC_DEVICE_SUBSCRIBER + "c2");
        verify(tokenManager).unsubscribeBySubscriberName(Utils.DYNAMIC_DEVICE_SUBSCRIPTION,
                Utils.DYNAMIC_DEVICE_SUBSCRIBER + "c2");
    }

    // ---- orphan clean-up at start-up ----

    @Test
    void cleanupOrphanedSubscribers_unavailableService_touchesNothing() {
        when(subscriptionManager.isNotificationServiceAvailable(TENANT)).thenReturn(false);

        subscriber.cleanupOrphanedSubscribers(TENANT, List.of(connector("c1", true)), "");

        verify(messaging, never()).getSubscribers(anyString(), anyString());
    }

    @Test
    void cleanupOrphanedSubscribers_deletesOnlyOrphansOfThisInstance() {
        when(subscriptionManager.isNotificationServiceAvailable(TENANT)).thenReturn(true);
        String live = Utils.STATIC_DEVICE_SUBSCRIBER + "c1";
        String disabledConnector = Utils.STATIC_DEVICE_SUBSCRIBER + "c2";
        String deleted = Utils.STATIC_DEVICE_SUBSCRIBER + "gone";
        String foreign = "SomeoneElse" + "c9";
        String dynamicOrphan = Utils.DYNAMIC_DEVICE_SUBSCRIBER + "gone";
        String ownExplorer = "explorer-own";
        String foreignExplorer = "explorer-foreign";
        when(messaging.getSubscribers(TENANT, Utils.STATIC_DEVICE_SUBSCRIPTION))
                .thenReturn(List.of(live, disabledConnector, deleted, foreign));
        when(messaging.getSubscribers(TENANT, Utils.DYNAMIC_DEVICE_SUBSCRIPTION)).thenReturn(List.of(dynamicOrphan));
        when(messaging.getSubscribers(TENANT, Utils.EXPLORER_DEVICE_SUBSCRIPTION))
                .thenReturn(List.of(ownExplorer, foreignExplorer));
        when(connectionManager.isOwnExplorerSubscriberName(ownExplorer)).thenReturn(true);
        when(connectionManager.isOwnExplorerSubscriberName(foreignExplorer)).thenReturn(false);

        subscriber.cleanupOrphanedSubscribers(TENANT,
                List.of(connector("c1", true), connector("c2", false)), null);

        verify(messaging).deleteSubscriber(TENANT, Utils.STATIC_DEVICE_SUBSCRIPTION, disabledConnector);
        verify(messaging).deleteSubscriber(TENANT, Utils.STATIC_DEVICE_SUBSCRIPTION, deleted);
        verify(messaging).deleteSubscriber(TENANT, Utils.DYNAMIC_DEVICE_SUBSCRIPTION, dynamicOrphan);
        verify(messaging).deleteSubscriber(TENANT, Utils.EXPLORER_DEVICE_SUBSCRIPTION, ownExplorer);
        verify(messaging, never()).deleteSubscriber(TENANT, Utils.STATIC_DEVICE_SUBSCRIPTION, live);
        verify(messaging, never()).deleteSubscriber(TENANT, Utils.STATIC_DEVICE_SUBSCRIPTION, foreign);
        verify(messaging, never()).deleteSubscriber(TENANT, Utils.EXPLORER_DEVICE_SUBSCRIPTION, foreignExplorer);
    }

    @Test
    void cleanupOrphanedSubscribers_aFailingDeleteDoesNotStopTheRest() {
        when(subscriptionManager.isNotificationServiceAvailable(TENANT)).thenReturn(true);
        String first = Utils.STATIC_DEVICE_SUBSCRIBER + "gone1";
        String second = Utils.STATIC_DEVICE_SUBSCRIBER + "gone2";
        when(messaging.getSubscribers(TENANT, Utils.STATIC_DEVICE_SUBSCRIPTION)).thenReturn(List.of(first, second));
        when(messaging.getSubscribers(TENANT, Utils.DYNAMIC_DEVICE_SUBSCRIPTION)).thenReturn(List.of());
        when(messaging.getSubscribers(TENANT, Utils.EXPLORER_DEVICE_SUBSCRIPTION)).thenReturn(List.of("e1", "e2"));
        when(connectionManager.isOwnExplorerSubscriberName(anyString())).thenReturn(true);
        doThrow(new IllegalStateException("409")).when(messaging).deleteSubscriber(TENANT,
                Utils.STATIC_DEVICE_SUBSCRIPTION, first);
        doThrow(new IllegalStateException("409")).when(messaging).deleteSubscriber(TENANT,
                Utils.EXPLORER_DEVICE_SUBSCRIPTION, "e1");

        subscriber.cleanupOrphanedSubscribers(TENANT, null, "");

        verify(messaging).deleteSubscriber(TENANT, Utils.STATIC_DEVICE_SUBSCRIPTION, second);
        verify(messaging).deleteSubscriber(TENANT, Utils.EXPLORER_DEVICE_SUBSCRIPTION, "e2");
    }

    // ---- explorer sweep ----

    @Test
    void sweepOrphanedExplorerSubscribers_deletesOwnSubscribersWithoutAnOpenSession() {
        when(subscriptionManager.isNotificationServiceAvailable(TENANT)).thenReturn(true);
        when(connectionManager.getActiveExplorerSubscriberNames()).thenReturn(Set.of("open"));
        when(messaging.getSubscribers(TENANT, Utils.EXPLORER_DEVICE_SUBSCRIPTION))
                .thenReturn(List.of("open", "stale", "foreign"));
        when(connectionManager.isOwnExplorerSubscriberName("open")).thenReturn(true);
        when(connectionManager.isOwnExplorerSubscriberName("stale")).thenReturn(true);
        when(connectionManager.isOwnExplorerSubscriberName("foreign")).thenReturn(false);

        subscriber.sweepOrphanedExplorerSubscribers(TENANT);

        verify(messaging).deleteSubscriber(TENANT, Utils.EXPLORER_DEVICE_SUBSCRIPTION, "stale");
        verify(messaging, never()).deleteSubscriber(TENANT, Utils.EXPLORER_DEVICE_SUBSCRIPTION, "open");
        verify(messaging, never()).deleteSubscriber(TENANT, Utils.EXPLORER_DEVICE_SUBSCRIPTION, "foreign");
    }

    @Test
    void sweepOrphanedExplorerSubscribers_serviceUnavailableOrFailing_isSilent() {
        when(subscriptionManager.isNotificationServiceAvailable(TENANT)).thenReturn(false);
        subscriber.sweepOrphanedExplorerSubscribers(TENANT);
        verify(messaging, never()).getSubscribers(anyString(), anyString());

        when(subscriptionManager.isNotificationServiceAvailable(TENANT)).thenReturn(true);
        when(messaging.getSubscribers(TENANT, Utils.EXPLORER_DEVICE_SUBSCRIPTION))
                .thenThrow(new IllegalStateException("c8y down"));
        subscriber.sweepOrphanedExplorerSubscribers(TENANT);
        verify(messaging, never()).deleteSubscriber(anyString(), anyString(), anyString());

        doThrow(new IllegalStateException("no tenant context")).when(connectionManager).runAsTenant(eq("t2"),
                any(Runnable.class));
        subscriber.sweepOrphanedExplorerSubscribers("t2");
    }

    @Test
    void sweepOrphanedExplorerSubscribers_aFailingDeleteDoesNotStopTheSweep() {
        when(subscriptionManager.isNotificationServiceAvailable(TENANT)).thenReturn(true);
        when(connectionManager.getActiveExplorerSubscriberNames()).thenReturn(Set.of());
        when(messaging.getSubscribers(TENANT, Utils.EXPLORER_DEVICE_SUBSCRIPTION)).thenReturn(List.of("a", "b"));
        when(connectionManager.isOwnExplorerSubscriberName(anyString())).thenReturn(true);
        doThrow(new IllegalStateException("409")).when(messaging).deleteSubscriber(TENANT,
                Utils.EXPLORER_DEVICE_SUBSCRIPTION, "a");

        subscriber.sweepOrphanedExplorerSubscribers(TENANT);

        verify(messaging).deleteSubscriber(TENANT, Utils.EXPLORER_DEVICE_SUBSCRIPTION, "b");
    }

    // ---- values that pass through ----

    @Test
    void connectionStatusAndAvailability_comeFromTheirManagers() {
        when(connectionManager.getDeviceConnectionStatus(TENANT)).thenReturn(200);
        when(connectionManager.getManagementConnectionStatus(TENANT)).thenReturn(401);
        when(connectionManager.getCacheInventoryConnectionStatus(TENANT)).thenReturn(null);
        when(connectionManager.reconnect(TENANT)).thenReturn(false);
        when(subscriptionManager.checkNotificationServiceAvailability(TENANT))
                .thenReturn(SubscriptionManager.ServiceAvailability.UNKNOWN);

        assertEquals(200, subscriber.getDeviceConnectionStatus(TENANT));
        assertEquals(401, subscriber.getManagementConnectionStatus(TENANT));
        assertEquals(null, subscriber.getCacheInventoryConnectionStatus(TENANT));
        assertEquals(false, subscriber.notificationSubscriberReconnect(TENANT));
        assertSame(SubscriptionManager.ServiceAvailability.UNKNOWN,
                subscriber.checkNotificationServiceAvailability(TENANT));
    }

    @Test
    void initializeDeviceClient_startsTheDynamicClientBeforeTheStaticOne() {
        subscriber.initializeDeviceClient(TENANT);

        InOrder order = inOrder(connectionManager);
        order.verify(connectionManager).initializeDynamicDeviceClient(TENANT);
        order.verify(connectionManager).initializeStaticDeviceClient(TENANT);
    }
}
