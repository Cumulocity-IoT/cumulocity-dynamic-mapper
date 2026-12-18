/*
 * Copyright (c) 2022-2026 Cumulocity GmbH.
 *
 * SPDX-License-Identifier: Apache-2.0
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 *
 *  @authors Christof Strack, Stefan Witschel
 *
 */

package dynamic.mapper.notification;

import dynamic.mapper.core.InventoryCacheSubscriptionRequest;
import dynamic.mapper.core.TenantScoped;
import com.cumulocity.rest.representation.inventory.ManagedObjectRepresentation;
import com.cumulocity.rest.representation.reliable.notification.NotificationSubscriptionRepresentation;

import dynamic.mapper.configuration.ConnectorConfiguration;
import dynamic.mapper.model.API;
import dynamic.mapper.model.device.Device;
import dynamic.mapper.notification.service.DeviceDiscoveryService;
import dynamic.mapper.notification.service.MessagingManagementService;
import dynamic.mapper.notification.service.MqttPushManager;
import dynamic.mapper.notification.service.NotificationConnectionManager;
import dynamic.mapper.notification.service.SubscriptionManager;
import dynamic.mapper.notification.service.SubscriptionQueryService;
import dynamic.mapper.notification.service.TokenManager;
import dynamic.mapper.processor.outbound.OutboundMessageDispatcher;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Future;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import org.springframework.core.annotation.Order;

import dynamic.mapper.core.TenantInitContext;

/**
 * Facade/Orchestrator for notification subscription management.
 * Delegates to specialized service components.
 */
@Slf4j
@Component
@RequiredArgsConstructor
@Order(TenantScoped.ORDER_NOTIFICATIONS)
public class NotificationSubscriber implements TenantScoped, NotificationClientOperations {

    private final SubscriptionManager subscriptionManager;
    private final NotificationConnectionManager connectionManager;
    private final MqttPushManager mqttPushManager;
    private final TokenManager tokenManager;
    private final MessagingManagementService messagingManagementService;
    private final OutboundDispatcherRegistry dispatcherRegistry;
    private final DeviceDiscoveryService deviceDiscoveryService;

    @Getter
    private final SubscriptionQueryService queryService;

    /**
     * Hands this bean to the connection manager, which creates the WebSocket clients that call back into it.
     * Done here, not through constructor injection, because that would be a dependency cycle.
     */
    @PostConstruct
    void registerWithConnectionManager() {
        connectionManager.setClientOperations(this);
    }

    // === Lifecycle Methods ===

    public void initializeDeviceClient(String tenant) {
        connectionManager.initializeDynamicDeviceClient(tenant);
        connectionManager.initializeStaticDeviceClient(tenant);
    }

    public void initializeManagementClient(String tenant) {
        connectionManager.initializeManagementClient(tenant);
    }

    /**
     * @return true if reconnection completed successfully, false if it failed (already logged).
     */
    public boolean notificationSubscriberReconnect(String tenant) {
        return connectionManager.reconnect(tenant);
    }

    public boolean isNotificationServiceAvailable(String tenant) {
        return subscriptionManager.isNotificationServiceAvailable(tenant);
    }

    public SubscriptionManager.ServiceAvailability checkNotificationServiceAvailability(String tenant) {
        return subscriptionManager.checkNotificationServiceAvailability(tenant);
    }

    /**
     * Disconnect all connections for a tenant
     */
    public void disconnect(String tenant) {
        connectionManager.disconnect(tenant);
    }

    /** Nothing to create: connections and tokens are set up when connectors and subscriptions start. */
    @Override
    public void initializeTenant(TenantInitContext ctx) {
        dispatcherRegistry.initializeTenant(ctx.tenant());
    }

    @Override
    public void stopTenant(String tenant) {
        disconnect(tenant);
    }

    /**
     * Unsubscribes the tenant's Notification 2.0 tokens on the platform, then drops all per-tenant state.
     * Runs after {@link #stopTenant}. Not used for reconnects, see {@link #disconnect(String)}.
     */
    @Override
    public void removeTenant(String tenant) {
        dispatcherRegistry.removeTenant(tenant);
        try {
            unsubscribeDeviceSubscriber(tenant);
        } catch (Exception e) {
            log.error("{} - Error unsubscribing device subscriber: {}", tenant, e.getMessage(), e);
        }
        try {
            unsubscribeDeviceGroupSubscriber(tenant); // reads the management token: before removeTenant of tokens
        } catch (Exception e) {
            log.error("{} - Error unsubscribing device group subscriber: {}", tenant, e.getMessage(), e);
        }
        connectionManager.removeTenant(tenant);
        tokenManager.removeTenant(tenant);
        subscriptionManager.removeTenant(tenant);
    }

    // === Device Subscription Methods ===

    public Future<NotificationSubscriptionRepresentation> subscribeDeviceAndConnect(
            String tenant, ManagedObjectRepresentation mor, API api, String subscriptionName) {
        return subscriptionManager.subscribeDeviceAndConnect(tenant, mor, api, subscriptionName);
    }

    public Future<NotificationSubscriptionRepresentation> subscribeDeviceAndConnect(
            String tenant, ManagedObjectRepresentation mor, API api, String subscriptionName,
            Set<String> knownDynamicDeviceIds) {
        return subscriptionManager.subscribeDeviceAndConnect(tenant, mor, api, subscriptionName,
                knownDynamicDeviceIds);
    }

    public Set<String> fetchDeviceIdsForSubscription(String tenant, String subscriptionName) {
        return subscriptionManager.fetchDeviceIdsForSubscription(tenant, subscriptionName);
    }

    public Future<NotificationSubscriptionRepresentation> subscribeByDeviceGroup(
            String tenant, ManagedObjectRepresentation mor) {
        return subscriptionManager.subscribeByDeviceGroup(tenant, mor);
    }

    /** Carries out the inventory-cache subscription changes that {@code CacheManager} and the enrichment service request. */
    @EventListener
    public void onInventoryCacheSubscriptionRequest(InventoryCacheSubscriptionRequest request) {
        switch (request.action()) {
            case SUBSCRIBE -> subscribeMOForInventoryCacheUpdates(request.tenant(), request.mor());
            case UNSUBSCRIBE -> unsubscribeMOForInventoryCacheUpdates(request.tenant(), request.mor());
            case UNSUBSCRIBE_ALL -> unsubscribeAllMOForInventoryCacheUpdates(request.tenant());
        }
    }

    public Future<NotificationSubscriptionRepresentation> subscribeMOForInventoryCacheUpdates(
            String tenant, ManagedObjectRepresentation mor) {
        return subscriptionManager.subscribeMOForInventoryCacheUpdates(tenant, mor);
    }

    public boolean unsubscribeMOForInventoryCacheUpdates(String tenant, ManagedObjectRepresentation mor) {
        return subscriptionManager.unsubscribeMOForInventoryCacheUpdates(tenant, mor);
    }

    public void unsubscribeAllMOForInventoryCacheUpdates(String tenant) {
        subscriptionManager.unsubscribeAllMOForInventoryCacheUpdates(tenant);
    }

    public void unsubscribeDeviceAndDisconnect(String tenant, ManagedObjectRepresentation mor, String subscription) {
        subscriptionManager.unsubscribeDeviceAndDisconnect(tenant, mor, subscription);
    }

    /**
     * @return {@code null} when the session's WebSocket is open, otherwise why it is not (the session then
     *         receives no events)
     */
    public String initializeExplorerDeviceClient(String tenant, String sessionId,
            Consumer<String> connectionIssue) {
        return connectionManager.initializeExplorerDeviceClient(tenant, sessionId, connectionIssue);
    }

    /**
     * Deletes explorer subscribers that belong to no open explorer session. Explorer sessions live in
     * memory only, so a subscriber outlives its session when closing it failed, the connect failed, or the
     * service restarted. Run when a session ends.
     */
    public void sweepOrphanedExplorerSubscribers(String tenant) {
        try {
            connectionManager.runAsTenant(tenant, () -> sweepOrphanedExplorerSubscribersInTenant(tenant));
        } catch (Exception e) {
            log.warn("{} - Explorer subscriber sweep failed: {}", tenant, e.getMessage());
        }
    }

    private void sweepOrphanedExplorerSubscribersInTenant(String tenant) {
        try {
            if (!isNotificationServiceAvailable(tenant)) {
                return;
            }
            Set<String> active = connectionManager.getActiveExplorerSubscriberNames();
            for (String subscriber : messagingManagementService.getSubscribers(tenant,
                    Utils.EXPLORER_DEVICE_SUBSCRIPTION)) {
                if (connectionManager.isOwnExplorerSubscriberName(subscriber) && !active.contains(subscriber)) {
                    try {
                        messagingManagementService.deleteSubscriber(tenant, Utils.EXPLORER_DEVICE_SUBSCRIPTION,
                                subscriber);
                    } catch (Exception e) {
                        log.warn("{} - Could not delete orphaned explorer subscriber '{}': {}", tenant, subscriber,
                                e.getMessage());
                    }
                }
            }
        } catch (Exception e) {
            log.warn("{} - Explorer subscriber sweep failed: {}", tenant, e.getMessage());
        }
    }

    public void closeExplorerDeviceClient(String sessionId) {
        connectionManager.closeExplorerDeviceClient(sessionId);
    }

    public void unsubscribeByDeviceGroup(String tenant, ManagedObjectRepresentation mor) {
        subscriptionManager.unsubscribeByDeviceGroup(tenant, mor);
    }

    public int deleteSubscriptionsForDevice(String tenant, String deviceId, String subscriptionName) {
        return subscriptionManager.deleteSubscriptionsForDevice(tenant, deviceId, subscriptionName);
    }

    public void unsubscribeAllDevices(String tenant) {
        subscriptionManager.unsubscribeAllDevices(tenant);
    }

    // === Token/Subscriber Management Methods ===

    /**
     * Unsubscribe device subscriber tokens
     */
    public void unsubscribeDeviceSubscriber(String tenant) {
        tokenManager.unsubscribeDeviceSubscriber(tenant);
    }

    /**
     * Unsubscribe device group subscriber tokens
     */
    public void unsubscribeDeviceGroupSubscriber(String tenant) {
        tokenManager.unsubscribeDeviceGroupSubscriber(tenant);
    }

    /**
     * Unsubscribe a specific connector
     */
    public void unsubscribeDeviceSubscriberByConnector(String tenant, String connectorIdentifier) {
        tokenManager.unsubscribeDeviceSubscriberByConnector(tenant, connectorIdentifier);
    }

    /**
     * Unsubscribe the static and dynamic device subscribers of a connector by name. Needed when no
     * token is stored (e.g. after a service restart), where the token-based variant does nothing.
     */
    public void unsubscribeDeviceSubscribersByName(String tenant, String connectorIdentifier, String suffix) {
        String s = suffix != null ? suffix : "";
        tokenManager.unsubscribeBySubscriberName(Utils.STATIC_DEVICE_SUBSCRIPTION,
                Utils.STATIC_DEVICE_SUBSCRIBER + connectorIdentifier + s);
        tokenManager.unsubscribeBySubscriberName(Utils.DYNAMIC_DEVICE_SUBSCRIPTION,
                Utils.DYNAMIC_DEVICE_SUBSCRIBER + connectorIdentifier + s);
    }

    // === Type Subscription Methods ===

    public NotificationSubscriptionResponse updateSubscriptionByType(String tenant, List<String> types) {
        return subscriptionManager.updateSubscriptionByType(tenant, types);
    }

    public void resyncTypeSubscription(String tenant, String type) {
        subscriptionManager.resyncTypeSubscription(tenant, type);
    }

    // === Query Methods ===

    public NotificationSubscriptionResponse getSubscriptionsDevices(String tenant, String deviceId,
            String deviceSubscription) {
        NotificationSubscriptionResponse response = queryService
                .getSubscriptionsDevices(tenant, deviceId, deviceSubscription);
        if (deviceId == null && Utils.STATIC_DEVICE_SUBSCRIPTION.equals(deviceSubscription)) {
            // The complete static selection includes the devices held back by a dynamic subscription
            List<Device> devices = new ArrayList<>(
                    response.getDevices() == null ? List.<Device>of() : response.getDevices());
            for (Device held : subscriptionManager.shadowedStaticDevices(tenant)) {
                if (!devices.contains(held)) {
                    devices.add(held);
                }
            }
            response.setDevices(devices);
        }
        return response;
    }

    public NotificationSubscriptionResponse getSubscriptionsDevices(String tenant, String deviceId,
            String deviceSubscription, int currentPage, int pageSize, boolean withTotalPages) {
        return queryService.getSubscriptionsDevices(tenant, deviceId, deviceSubscription,
                currentPage, pageSize, withTotalPages);
    }

    public NotificationSubscriptionResponse getSubscriptionsDevices(String tenant, String deviceId,
            String deviceSubscription, int currentPage, int pageSize, boolean withTotalPages, String search) {
        return queryService.getSubscriptionsDevices(tenant, deviceId, deviceSubscription,
                currentPage, pageSize, withTotalPages, search);
    }

    public NotificationSubscriptionResponse getSubscriptionsDevices(String tenant, String deviceId,
            String deviceSubscription, int currentPage, int pageSize, boolean withTotalPages, String search,
            String sortBy, String sortDir) {
        return queryService.getSubscriptionsDevices(tenant, deviceId, deviceSubscription,
                currentPage, pageSize, withTotalPages, search, sortBy, sortDir);
    }

    public NotificationSubscriptionResponse getSubscriptionsByDeviceGroup(String tenant) {
        return queryService.getSubscriptionsByDeviceGroup(tenant);
    }

    public NotificationSubscriptionResponse getSubscriptionsByDeviceGroup(String tenant,
            int currentPage, int pageSize, boolean withTotalPages) {
        return queryService.getSubscriptionsByDeviceGroup(tenant, currentPage, pageSize, withTotalPages);
    }

    public NotificationSubscriptionResponse getSubscriptionsByDeviceType(String tenant) {
        return queryService.getSubscriptionsByDeviceType(tenant);
    }

    // === Push Connectivity Methods ===

    public void activatePushConnectivityStatus(String tenant, String deviceId) {
        mqttPushManager.activatePushConnectivity(tenant, deviceId);
    }

    public void deactivatePushConnectivityStatus(String tenant, String deviceId) {
        mqttPushManager.deactivatePushConnectivity(tenant, deviceId);
    }

    // === Connection Status Methods ===

    public void setDeviceConnectionStatus(String tenant, Integer status) {
        connectionManager.setDeviceConnectionStatus(tenant, status);
    }

    public void setDeviceConnectionStatus(String tenant, String connectorId, Integer status) {
        connectionManager.setDeviceConnectionStatus(tenant, connectorId, status);
    }

    public Integer getDeviceConnectionStatus(String tenant) {
        return connectionManager.getDeviceConnectionStatus(tenant);
    }

    public void setManagementConnectionStatus(String tenant, Integer status) {
        connectionManager.setManagementConnectionStatus(tenant, status);
    }

    public Integer getManagementConnectionStatus(String tenant) {
        return connectionManager.getManagementConnectionStatus(tenant);
    }

    public void setCacheInventoryConnectionStatus(String tenant, Integer status) {
        connectionManager.setCacheInventoryConnectionStatus(tenant, status);
    }

    public Integer getCacheInventoryConnectionStatus(String tenant) {
        return connectionManager.getCacheInventoryConnectionStatus(tenant);
    }

    public void startTokenRefresh(String tenant) {
        tokenManager.startTokenRefreshScheduler(tenant);
    }

    // === Startup Cleanup ===

    /**
     * Unsubscribe orphaned Notifications 2.0 subscribers at startup.
     * Queries existing subscribers from the Cumulocity messaging-management API for
     * each of the known subscriptions, then deletes any subscriber whose name does
     * not match a current valid pattern (known connector ID + current suffix).
     * Explorer subscribers are keyed by a per-session UUID that cannot survive a
     * restart, so every explorer subscriber found is treated as orphaned.
     */
    public void cleanupOrphanedSubscribers(String tenant, List<ConnectorConfiguration> allConfigs,
            String currentSuffix) {
        if (!isNotificationServiceAvailable(tenant)) {
            log.debug("{} - Notification service not available, skipping orphaned subscriber cleanup", tenant);
            return;
        }

        log.info("{} - Starting orphaned subscriber cleanup", tenant);

        String suffix = currentSuffix != null ? currentSuffix : "";

        // Only enabled connectors keep device subscribers; a disabled connector cannot consume, so its
        // subscriber would only accumulate a backlog. Re-enabling creates a new one.
        Set<String> currentConnectorIds = allConfigs != null
                ? allConfigs.stream().filter(c -> Boolean.TRUE.equals(c.getEnabled()))
                        .map(ConnectorConfiguration::getIdentifier).collect(Collectors.toSet())
                : Set.of();

        int cleaned = 0;

        // Tenant-level subscribers (management, cache inventory) are not cleaned up: the only name that
        // can be an orphan there is one with a different suffix, which belongs to another instance on
        // the same tenant (e.g. a local backend next to the deployed service) and is live.

        // Per-connector subscriptions: valid subscriber = base + connectorId + suffix
        cleaned += cleanupDeviceSubscribers(tenant, Utils.STATIC_DEVICE_SUBSCRIPTION,
                Utils.STATIC_DEVICE_SUBSCRIBER, currentConnectorIds, suffix);
        cleaned += cleanupDeviceSubscribers(tenant, Utils.DYNAMIC_DEVICE_SUBSCRIPTION,
                Utils.DYNAMIC_DEVICE_SUBSCRIBER, currentConnectorIds, suffix);

        // Explorer subscriptions: keyed by a fresh session id per UI session, which
        // cannot survive a service restart, so any subscriber found at startup is orphaned.
        // Only this instance's own: another instance on the same tenant (e.g. a local backend) has live
        // sessions under a different suffix.
        cleaned += cleanupAllSubscribers(tenant, Utils.EXPLORER_DEVICE_SUBSCRIPTION,
                connectionManager::isOwnExplorerSubscriberName);

        log.info("{} - Orphaned subscriber cleanup completed, {} subscriber(s) cleaned", tenant, cleaned);
    }

    private int cleanupAllSubscribers(String tenant, String subscriptionName,
            Predicate<String> isOwn) {
        int cleaned = 0;
        for (String subscriber : messagingManagementService.getSubscribers(tenant, subscriptionName)) {
            if (!isOwn.test(subscriber)) {
                continue;
            }
            log.info("{} - Deleting orphaned Explorer subscriber '{}' from '{}'", tenant, subscriber, subscriptionName);
            try {
                messagingManagementService.deleteSubscriber(tenant, subscriptionName, subscriber);
                cleaned++;
            } catch (Exception e) {
                log.warn("{} - Could not delete subscriber '{}' from subscription '{}': {}",
                        tenant, subscriber, subscriptionName, e.getMessage());
            }
        }
        return cleaned;
    }

    /**
     * Whether a device subscriber (name without its base) is an orphan of this instance. Valid is
     * {@code connectorId + suffix} of a current connector. A name of a current connector with a different
     * suffix belongs to another instance on the same tenant: with a suffix of our own, names that do not
     * end with it are skipped; without one, names that start with a current connector id are skipped.
     */
    static boolean isOrphanedDeviceSubscriber(String rest, Set<String> currentConnectorIds, String suffix) {
        String s = suffix != null ? suffix : "";
        if (currentConnectorIds.stream().anyMatch(id -> rest.equals(id + s))) {
            return false;
        }
        if (!s.isEmpty()) {
            return rest.endsWith(s);
        }
        return currentConnectorIds.stream().noneMatch(rest::startsWith);
    }

    private int cleanupDeviceSubscribers(String tenant, String subscriptionName,
            String subscriberBase, Set<String> currentConnectorIds, String currentSuffix) {
        int cleaned = 0;
        for (String subscriber : messagingManagementService.getSubscribers(tenant, subscriptionName)) {
            if (!subscriber.startsWith(subscriberBase)) {
                continue;
            }
            String rest = subscriber.substring(subscriberBase.length());
            if (isOrphanedDeviceSubscriber(rest, currentConnectorIds, currentSuffix)) {
                log.info("{} - Deleting orphaned Device subscriber '{}' from '{}'", tenant, subscriber, subscriptionName);
                try {
                    messagingManagementService.deleteSubscriber(tenant, subscriptionName, subscriber);
                    cleaned++;
                } catch (Exception e) {
                    log.warn("{} - Could not delete subscriber '{}' from subscription '{}': {}",
                            tenant, subscriber, subscriptionName, e.getMessage());
                }
            }
        }
        return cleaned;
    }

    // === Connector Management Methods ===

    /**
     * Remove a connector and handle cleanup
     */
    public void removeConnector(String tenant, String connectorIdentifier) {
        log.info("{} - Removing connector {}", tenant, connectorIdentifier);
        
        // Remove subscriber from registry
        dispatcherRegistry.remove(tenant, connectorIdentifier);
        
        // Handle connection cleanup
        connectionManager.handleConnectorRemoval(tenant, connectorIdentifier);
        
        log.info("{} - Successfully removed connector {}", tenant, connectorIdentifier);
    }

    /**
     * Add a connector
     */
    public void addConnector(String tenant, String connectorIdentifier, OutboundMessageDispatcher dispatcherOutbound) {
        log.info("{} - Adding connector {}", tenant, connectorIdentifier);
        
        // Add subscriber to registry
        dispatcherRegistry.add(tenant, connectorIdentifier, dispatcherOutbound);
        
        log.info("{} - Successfully added connector {}", tenant, connectorIdentifier);
    }

    // === Device Discovery Methods ===

    public List<Device> findAllRelatedDevicesByMO(String tenant, ManagedObjectRepresentation mor,
            List<Device> devices, boolean isChildDevice) {
        return deviceDiscoveryService.findAllRelatedDevicesByMO(tenant, mor, devices, isChildDevice);
    }

    // === Cleanup ===

    @PreDestroy
    public void cleanup() {
        log.info("Cleaning up NotificationSubscriber");
        
        try {
            connectionManager.cleanup();
        } catch (Exception e) {
            log.error("Error cleaning up ConnectionManager: {}", e.getMessage(), e);
        }
        
        try {
            tokenManager.cleanup();
        } catch (Exception e) {
            log.error("Error cleaning up TokenManager: {}", e.getMessage(), e);
        }
        
        try {
            mqttPushManager.cleanup();
        } catch (Exception e) {
            log.error("Error cleaning up MqttPushManager: {}", e.getMessage(), e);
        }
        
        log.info("NotificationSubscriber cleanup completed");
    }
}