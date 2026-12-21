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
 *  @authors Christof Strack
 *
 */

package dynamic.mapper.explorer;

import dynamic.mapper.connector.core.callback.ConnectorMessage;
import dynamic.mapper.connector.core.client.AConnectorClient;
import dynamic.mapper.connector.core.registry.ConnectorRegistry;
import dynamic.mapper.connector.core.registry.ConnectorRegistryException;
import dynamic.mapper.core.C8YAgent;
import dynamic.mapper.core.ServiceRegistry;
import dynamic.mapper.model.API;
import dynamic.mapper.model.device.Device;
import dynamic.mapper.notification.NotificationSubscriber;
import dynamic.mapper.notification.Utils;
import dynamic.mapper.notification.service.DeviceDiscoveryService;
import dynamic.mapper.processor.util.PayloadClassifier;
import com.cumulocity.rest.representation.inventory.ManagedObjectRepresentation;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import org.springframework.context.event.EventListener;
import com.cumulocity.microservice.subscription.model.MicroserviceSubscriptionRemovedEvent;

/**
 * Manages Message Explorer sessions.
 *
 * <p>Each session registers a listener on the targeted inbound {@link AConnectorClient}.
 * On every inbound message the listener appends an {@link ExplorerMessage} to the session's
 * bounded deque (capped at {@code maxMessages}).
 *
 * <p>A {@link Scheduled} watchdog expires sessions that have not been polled within
 * {@code SESSION_TTL_MS}. The TTL is intentionally generous so that sessions survive a
 * reasonable polling gap (default: 2 × 30 s = 60 s).
 */
@Slf4j
@Service
public class ExplorerService {

    /**
     * Session TTL in milliseconds: a session is automatically removed if the UI has not
     * polled within this window. Default = 2 × WATCHDOG_INTERVAL_MS.
     */
    static final long SESSION_TTL_MS = 600_000L;       // 10 minutes — matches the drawer default

    /** How often the TTL watchdog runs. */
    static final long WATCHDOG_INTERVAL_MS = 30_000L;  // 30 seconds

    static final int DEFAULT_MAX_MESSAGES = 50;

    private final ConnectorRegistry connectorRegistry;
    private final ServiceRegistry serviceRegistry;
    private final NotificationSubscriber notificationSubscriber;
    private final C8YAgent c8yAgent;
    private final DeviceDiscoveryService deviceDiscoveryService;

    public ExplorerService(ConnectorRegistry connectorRegistry,
                            ServiceRegistry serviceRegistry,
                            NotificationSubscriber notificationSubscriber,
                            C8YAgent c8yAgent,
                            DeviceDiscoveryService deviceDiscoveryService) {
        this.connectorRegistry = connectorRegistry;
        this.serviceRegistry = serviceRegistry;
        this.notificationSubscriber = notificationSubscriber;
        this.c8yAgent = c8yAgent;
        this.deviceDiscoveryService = deviceDiscoveryService;
    }

    /**
     * sessions: tenant → (sessionId → ExplorerSession)
     * explorerListeners: sessionId → Consumer registered on the AConnectorClient
     */
    private final ConcurrentHashMap<String, ConcurrentHashMap<String, ExplorerSession>> sessions
            = new ConcurrentHashMap<>();

    private final ConcurrentHashMap<String, Consumer<ConnectorMessage>> listenerRegistry
            = new ConcurrentHashMap<>();

    /**
     * Short-lived deduplication cache for OUTBOUND messages.
     * Each Notification 2.0 event is delivered once per connector, so N connectors
     * would produce N identical explorer entries. We suppress duplicates seen within
     * OUTBOUND_DEDUP_WINDOW_MS milliseconds using a key of (tenant, topic, payloadHash).
     */
    private final ConcurrentHashMap<String, Long> outboundDedupCache = new ConcurrentHashMap<>();
    static final long OUTBOUND_DEDUP_WINDOW_MS = 3_000L;

    /**
     * Short-lived deduplication cache for INBOUND messages.
     * Overlapping MQTT subscriptions (e.g. mapping on "a/b" + explorer on "a/#") cause the
     * broker to deliver the same message once per matching subscription. We suppress duplicates
     * seen within INBOUND_DEDUP_WINDOW_MS using a key of (sessionId, topic, payloadHash).
     */
    private final ConcurrentHashMap<String, Long> inboundDedupCache = new ConcurrentHashMap<>();
    static final long INBOUND_DEDUP_WINDOW_MS = 500L;

    // -------------------------------------------------------------------------
    // Public API
    // -------------------------------------------------------------------------

    /**
     * Start a new explorer session for the given connector + topic.
     *
     * <p>For <b>INBOUND</b>: listens on the specific connector and subscribes the topic on the broker.
     * <p>For <b>OUTBOUND</b>: {@code connectorIdentifier} is ignored — the listener is registered on
     * <em>all</em> connectors for the tenant so every outbound publish is captured regardless of
     * which connector sends it. The session stores connectorIdentifier as {@code "*"} and
     * connectorName as {@code "(all)"}.
     *
     * @param tenant              tenant identifier
     * @param connectorIdentifier identifier of the inbound connector (INBOUND only; ignored for OUTBOUND)
     * @param topic               topic filter (MQTT wildcards supported)
     * @param maxMessages         maximum messages to buffer (1–500); defaults to 50
     * @param direction           "INBOUND" or "OUTBOUND"
     * @param sourceId            C8Y managed object ID (device or group) to filter (OUTBOUND only; required — without a source ID no Notification 2.0 subscription is created and no events will be captured)
     * @param deviceType          C8Y device type filter (OUTBOUND only; optional). Only messages from devices whose type matches are forwarded.
     * @return the new session id
     * @throws ConnectorRegistryException if the connector is not registered for the tenant (INBOUND only)
     */
    public String startSession(String tenant, String userId, String connectorIdentifier, String topic, int maxMessages,
            String direction, String sourceId, String deviceType, Integer sessionTTLMinutes)
            throws ConnectorRegistryException {

        int cappedMax = Math.max(1, Math.min(500, maxMessages > 0 ? maxMessages : DEFAULT_MAX_MESSAGES));
        String dir = (direction != null && direction.equalsIgnoreCase("OUTBOUND")) ? "OUTBOUND" : "INBOUND";
        long sessionTTLMs = (sessionTTLMinutes != null && sessionTTLMinutes > 0)
                ? sessionTTLMinutes * 60_000L
                : SESSION_TTL_MS;

        String sessionId = UUID.randomUUID().toString();

        ExplorerSession session;
        Consumer<ConnectorMessage> listener;

        if ("OUTBOUND".equals(dir)) {
            // Outbound: intercept published messages on ALL connectors for this tenant
            String resolvedSourceId = (sourceId != null && !sourceId.isBlank()) ? sourceId.trim() : null;
            String resolvedDeviceType = (deviceType != null && !deviceType.isBlank()) ? deviceType.trim() : null;
            String connName = resolvedSourceId != null ? "source:" + resolvedSourceId
                    : (resolvedDeviceType != null ? "type:" + resolvedDeviceType : "(all)");

            session = ExplorerSession.builder()
                    .sessionId(sessionId)
                    .userId(userId)
                    .connectorIdentifier("*")
                    .connectorName(connName)
                    .topic(topic)
                    .tenant(tenant)
                    .maxMessages(cappedMax)
                    .direction(dir)
                    .sourceId(resolvedSourceId)
                    .deviceType(resolvedDeviceType)
                    .lastPolledAt(System.currentTimeMillis())
                    .sessionTTLMs(sessionTTLMs)
                    .messages(new ConcurrentLinkedDeque<>())
                    .build();

            listener = buildListener(session, topic);

            // Stop any existing sessions for the same device to prevent ghost subscribers.
            // This is the primary guard for the case where the browser reloads without calling
            // DELETE /session/{id} (e.g. page refresh, tab close, or ngOnDestroy fire-and-forget).
            ConcurrentHashMap<String, ExplorerSession> tenantSessions =
                    sessions.computeIfAbsent(tenant, t -> new ConcurrentHashMap<>());
            List<String> stale = tenantSessions.entrySet().stream()
                    .filter(e -> "OUTBOUND".equals(e.getValue().getDirection())
                            && Objects.equals(resolvedSourceId, e.getValue().getSourceId())
                            && Objects.equals(userId, e.getValue().getUserId()))
                    .map(Map.Entry::getKey)
                    .collect(Collectors.toList());
            for (String staleId : stale) {
                ExplorerSession staleSession = tenantSessions.remove(staleId);
                if (staleSession != null) {
                    unregisterListener(tenant, staleId, staleSession);
                    log.info("{} - Stopped stale outbound explorer session before creating new one: sessionId={}",
                            tenant, staleId);
                }
            }

            tenantSessions.put(sessionId, session);
            listenerRegistry.put(sessionId, listener);

            Map<String, AConnectorClient> clients = connectorRegistry.getClientsForTenant(tenant);
            for (AConnectorClient client : clients.values()) {
                client.addOutboundExplorerListener(listener);
            }

            // If a specific device is requested, create a dedicated Notification 2.0 subscription
            // independent of STATIC/DYNAMIC subscriptions, so notifications arrive even when
            // no outbound mapping exists for that device.
            Map<String, Future<?>> pending = new LinkedHashMap<>();
            if (resolvedSourceId != null) {
                ManagedObjectRepresentation mor = c8yAgent.getManagedObjectForId(tenant, resolvedSourceId, false);
                if (mor != null) {
                    // The selected source may be a plain device or a device group. Notification 2.0
                    // subscriptions and the per-message source filter both operate on individual
                    // device IDs, so a group must be expanded to its member devices here — subscribing
                    // to the group MO itself receives no device events at all.
                    List<Device> resolvedDevices = deviceDiscoveryService.findAllRelatedDevicesByMO(
                            tenant, mor, null, false);
                    if (resolvedDevices.isEmpty()) {
                        // MO didn't look like a device or group (missing c8y_IsDevice/c8y_IsDeviceGroup
                        // fragment) — fall back to subscribing to it directly.
                        pending.put(resolvedSourceId, notificationSubscriber.subscribeDeviceAndConnect(tenant, mor,
                                API.ALL, Utils.EXPLORER_DEVICE_SUBSCRIPTION));
                        session.addSubscribedDeviceId(resolvedSourceId);
                    } else {
                        for (Device device : resolvedDevices) {
                            ManagedObjectRepresentation deviceMor = device.getId().equals(resolvedSourceId)
                                    ? mor
                                    : c8yAgent.getManagedObjectForId(tenant, device.getId(), false);
                            if (deviceMor != null) {
                                pending.put(device.getId(), notificationSubscriber.subscribeDeviceAndConnect(
                                        tenant, deviceMor, API.ALL, Utils.EXPLORER_DEVICE_SUBSCRIPTION));
                                session.addSubscribedDeviceId(device.getId());
                            }
                        }
                    }
                    // Also open a subscriber WebSocket for this session so events actually arrive,
                    // but only once the subscriptions exist: they are created asynchronously.
                    String subscribeFailure = awaitExplorerSubscriptions(tenant, pending);
                    String wsFailure = notificationSubscriber
                            .initializeExplorerDeviceClient(tenant, sessionId, session::setSubscriptionWarning);
                    recordWebSocketOutcome(tenant, session, wsFailure != null ? wsFailure : subscribeFailure);
                    log.info("{} - Explorer subscription created for source {} ({} device(s))",
                            tenant, resolvedSourceId, session.getSubscribedDeviceCount());
                } else {
                    log.warn("{} - Source {} not found; explorer will rely on existing subscriptions",
                            tenant, resolvedSourceId);
                }
            } else if (resolvedDeviceType != null) {
                // Subscribe all existing devices of the given type using the same pattern as
                // UpdateSubscriptionDeviceTypeTask — one N2.0 subscription per device, all
                // delivered on a single EXPLORER_DEVICE_SUBSCRIPTION WebSocket.
                List<ManagedObjectRepresentation> deviceMors =
                        c8yAgent.getManagedObjectsByType(tenant, resolvedDeviceType, false);
                for (ManagedObjectRepresentation deviceMor : deviceMors) {
                    String devId = deviceMor.getId().getValue();
                    pending.put(devId, notificationSubscriber.subscribeDeviceAndConnect(tenant, deviceMor,
                            API.ALL, Utils.EXPLORER_DEVICE_SUBSCRIPTION));
                    session.addSubscribedDeviceId(devId);
                }
                if (session.hasSubscribedDevices()) {
                    String subscribeFailure = awaitExplorerSubscriptions(tenant, pending);
                    String wsFailure = notificationSubscriber
                            .initializeExplorerDeviceClient(tenant, sessionId, session::setSubscriptionWarning);
                    recordWebSocketOutcome(tenant, session, wsFailure != null ? wsFailure : subscribeFailure);
                    log.info("{} - Explorer subscribed {} devices of type {} for session {}",
                            tenant, session.getSubscribedDeviceCount(), resolvedDeviceType, sessionId);
                } else {
                    log.info("{} - No devices found for type {} at session start; relying on per-message filter",
                            tenant, resolvedDeviceType);
                }
            }

            log.info("{} - Outbound explorer session started: sessionId={}, source={}, deviceType={}, connectors={}",
                    tenant, sessionId,
                    resolvedSourceId != null ? resolvedSourceId : "(all)",
                    resolvedDeviceType != null ? resolvedDeviceType : "(any)",
                    clients.size());
        } else {
            AConnectorClient client = connectorRegistry.getClientForTenant(tenant, connectorIdentifier);

            session = ExplorerSession.builder()
                    .sessionId(sessionId)
                    .userId(userId)
                    .connectorIdentifier(connectorIdentifier)
                    .connectorName(client.getConnectorName())
                    .connectorType(client.getConnectorType() == null ? null : client.getConnectorType().name())
                    .topic(topic)
                    .tenant(tenant)
                    .maxMessages(cappedMax)
                    .direction(dir)
                    .lastPolledAt(System.currentTimeMillis())
                    .sessionTTLMs(sessionTTLMs)
                    .messages(new ConcurrentLinkedDeque<>())
                    .build();

            listener = buildListener(session, topic);

            // Stop any existing sessions for the same connector + topic to prevent ghost listeners.
            ConcurrentHashMap<String, ExplorerSession> tenantSessionsInbound =
                    sessions.computeIfAbsent(tenant, t -> new ConcurrentHashMap<>());
            List<String> staleInbound = tenantSessionsInbound.entrySet().stream()
                    .filter(e -> "INBOUND".equals(e.getValue().getDirection())
                            && connectorIdentifier.equals(e.getValue().getConnectorIdentifier())
                            && topic.equals(e.getValue().getTopic())
                            && Objects.equals(userId, e.getValue().getUserId()))
                    .map(Map.Entry::getKey)
                    .collect(Collectors.toList());
            for (String staleId : staleInbound) {
                ExplorerSession staleSession = tenantSessionsInbound.remove(staleId);
                if (staleSession != null) {
                    unregisterListener(tenant, staleId, staleSession);
                    log.info("{} - Stopped stale inbound explorer session before creating new one: sessionId={}",
                            tenant, staleId);
                }
            }

            tenantSessionsInbound.put(sessionId, session);
            listenerRegistry.put(sessionId, listener);

            client.addExplorerListener(listener);
            // Subscribe to the topic on the broker so messages actually arrive
            // (no-op for connectors that don't require explicit subscriptions, e.g. HTTP)
            String subscriptionWarning = client.subscribeExplorerTopic(topic);
            session.setSubscriptionWarning(subscriptionWarning);
            if (subscriptionWarning != null) {
                log.warn("{} - Inbound explorer session started with a subscription warning: sessionId={}, connector={}, topic={}, warning={}",
                        tenant, sessionId, connectorIdentifier, topic, subscriptionWarning);
            } else {
                log.info("{} - Inbound explorer session started: sessionId={}, connector={}, topic={}",
                        tenant, sessionId, connectorIdentifier, topic);
            }
        }

        return sessionId;
    }

    private static final long EXPLORER_SUBSCRIBE_AWAIT_SECONDS = 15;

    /**
     * Waits for the asynchronous Notification 2.0 subscriptions of an explorer session. The WebSocket must
     * not open before they exist, and a failed creation would otherwise leave a session that looks healthy
     * but never receives anything. A {@code null} result is a skip (already covered), not a failure.
     *
     * @return a description of what went wrong, or {@code null}
     */
    private String awaitExplorerSubscriptions(String tenant, Map<String, Future<?>> pending) {
        List<String> failed = new ArrayList<>();
        boolean timedOut = false;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(EXPLORER_SUBSCRIBE_AWAIT_SECONDS);
        for (Map.Entry<String, Future<?>> entry : pending.entrySet()) {
            if (entry.getValue() == null) {
                continue;
            }
            try {
                entry.getValue().get(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            } catch (TimeoutException e) {
                timedOut = true;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                timedOut = true;
                break;
            } catch (Exception e) {
                log.warn("{} - Explorer subscription for device {} failed: {}", tenant, entry.getKey(), e.getMessage());
                failed.add(entry.getKey());
            }
        }
        if (!failed.isEmpty()) {
            return "The Notification 2.0 subscription could not be created for device(s) " + String.join(", ", failed)
                    + ", so no messages are received for them.";
        }
        return timedOut ? "Creating the Notification 2.0 subscription is taking longer than expected; messages may be missing at first." : null;
    }

    /** Keeps why an outbound session's WebSocket did not open, so the UI shows it instead of an idle session. */
    private void recordWebSocketOutcome(String tenant, ExplorerSession session, String failure) {
        session.setSubscriptionWarning(failure);
        if (failure != null) {
            log.warn("{} - Outbound explorer session {} has no Notification 2.0 WebSocket: {}", tenant,
                    session.getSessionId(), failure);
        }
    }

    /**
     * @return the subscription warning recorded for a session (inbound: the broker subscribe attempt failed;
     *         outbound: the Notification 2.0 WebSocket could not be opened or was lost
 session's broker subscribe
     *         ), or {@code null} if the session doesn't exist or nothing is wrong.
     */
    public String getSubscriptionWarning(String tenant, String sessionId) {
        Map<String, ExplorerSession> tenantSessions = sessions.get(tenant);
        if (tenantSessions == null) return null;
        ExplorerSession session = tenantSessions.get(sessionId);
        return session != null ? session.getSubscriptionWarning() : null;
    }

    /**
     * Stop and remove an explorer session, unregistering its listener from the connector.
     *
     * @param tenant    tenant identifier
     * @param sessionId session to stop
     */
    public void stopSession(String tenant, String sessionId) {
        Map<String, ExplorerSession> tenantSessions = sessions.get(tenant);
        if (tenantSessions == null) return;

        ExplorerSession session = tenantSessions.remove(sessionId);
        if (session == null) return;

        unregisterListener(tenant, sessionId, session);
        log.info("{} - Explorer session stopped: sessionId={}", tenant, sessionId);
    }

    /**
     * Return a snapshot of the buffered messages and update {@code lastPolledAt} to prevent TTL
     * expiry.
     *
     * @param tenant    tenant identifier
     * @param sessionId session to query
     * @return list of captured messages (oldest first), or empty list if session not found
     */
    public List<ExplorerMessage> getMessages(String tenant, String sessionId) {
        ExplorerSession session = findSession(tenant, sessionId);
        if (session == null) return Collections.emptyList();

        session.setLastPolledAt(System.currentTimeMillis());
        return new ArrayList<>(session.getMessages());
    }

    /**
     * Clear all buffered messages for the session without stopping it.
     *
     * @param tenant    tenant identifier
     * @param sessionId session to clear
     */
    public void clearMessages(String tenant, String sessionId) {
        ExplorerSession session = findSession(tenant, sessionId);
        if (session == null) return;
        session.getMessages().clear();
        log.debug("{} - Explorer session messages cleared: sessionId={}", tenant, sessionId);
    }

    /**
     * Return {@code true} if the session exists.
     */
    public boolean sessionExists(String tenant, String sessionId) {
        return findSession(tenant, sessionId) != null;
    }

    // -------------------------------------------------------------------------
    // TTL watchdog
    // -------------------------------------------------------------------------

    /**
     * Scheduled watchdog — runs every {@link #WATCHDOG_INTERVAL_MS} ms.
     * Expires sessions whose {@code lastPolledAt} is older than {@link #SESSION_TTL_MS}.
     */
    @Scheduled(fixedDelay = WATCHDOG_INTERVAL_MS)
    public void expireIdleSessions() {
        long now = System.currentTimeMillis();
        for (Map.Entry<String, ConcurrentHashMap<String, ExplorerSession>> tenantEntry : sessions.entrySet()) {
            String tenant = tenantEntry.getKey();
            Iterator<Map.Entry<String, ExplorerSession>> it = tenantEntry.getValue().entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, ExplorerSession> entry = it.next();
                ExplorerSession session = entry.getValue();
                long sessionTTLMs = session.getSessionTTLMs() > 0 ? session.getSessionTTLMs() : SESSION_TTL_MS;
                if (now - session.getLastPolledAt() > sessionTTLMs) {
                    it.remove();
                    unregisterListener(tenant, session.getSessionId(), session);
                    log.info("{} - Explorer session expired (TTL={}min): sessionId={}", tenant,
                            sessionTTLMs / 60_000, session.getSessionId());
                }
            }
        }
        // Purge stale deduplication entries older than their window. Both caches must be purged
        // here: an entry is only ever consulted within its (sub-second to 3s) window, but nothing
        // removes it afterwards, so without this the maps grow by one entry per captured message
        // for the lifetime of the JVM — unbounded, and independent of the per-session message
        // buffer cap, since dedup happens before the buffer is trimmed.
        outboundDedupCache.entrySet().removeIf(e -> now - e.getValue() > OUTBOUND_DEDUP_WINDOW_MS);
        inboundDedupCache.entrySet().removeIf(e -> now - e.getValue() > INBOUND_DEDUP_WINDOW_MS);
    }

    /** Stops all explorer sessions of a tenant that unsubscribed, so no listeners or buffers outlive it. */
    @EventListener
    public void onTenantUnsubscribed(
            MicroserviceSubscriptionRemovedEvent event) {
        String tenant = event.getTenant();
        ConcurrentHashMap<String, ExplorerSession> tenantSessions = sessions.remove(tenant);
        if (tenantSessions != null) {
            tenantSessions.values().forEach(session -> {
                try {
                    unregisterListener(tenant, session.getSessionId(), session);
                } catch (Exception e) {
                    log.warn("{} - Error stopping explorer session {}: {}", tenant, session.getSessionId(),
                            e.getMessage());
                }
            });
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private ExplorerSession findSession(String tenant, String sessionId) {
        Map<String, ExplorerSession> tenantSessions = sessions.get(tenant);
        return tenantSessions != null ? tenantSessions.get(sessionId) : null;
    }

    /**
     * Returns {@code true} if another currently active INBOUND session on the same connector is
     * still using the exact same topic as {@code session}. Called after {@code session} has
     * already been removed from {@link #sessions}, so the check only sees genuinely other sessions.
     */
    private boolean otherSessionStillNeedsTopic(String tenant, ExplorerSession session) {
        Map<String, ExplorerSession> tenantSessions = sessions.get(tenant);
        if (tenantSessions == null) return false;
        return tenantSessions.values().stream().anyMatch(s ->
                "INBOUND".equals(s.getDirection())
                        && session.getConnectorIdentifier().equals(s.getConnectorIdentifier())
                        && session.getTopic().equals(s.getTopic()));
    }

    private void unregisterListener(String tenant, String sessionId, ExplorerSession session) {
        Consumer<ConnectorMessage> listener = listenerRegistry.remove(sessionId);
        if (listener == null) return;
        try {
            if ("OUTBOUND".equals(session.getDirection())) {
                // Registered on all connectors — remove from all
                Map<String, AConnectorClient> clients = connectorRegistry.getClientsForTenant(tenant);
                for (AConnectorClient client : clients.values()) {
                    client.removeOutboundExplorerListener(listener);
                }
                // Remove the dedicated explorer source subscription(s) if any were created —
                // covers both a single selected device and a group expanded to its member devices.
                if (session.hasSubscribedDevices()) {
                    notificationSubscriber.closeExplorerDeviceClient(session.getSessionId());
                    notificationSubscriber.sweepOrphanedExplorerSubscribers(tenant);
                    for (String devId : session.getSubscribedDeviceIds()) {
                        ManagedObjectRepresentation mor = c8yAgent.getManagedObjectForId(tenant, devId, false);
                        if (mor != null) {
                            notificationSubscriber.unsubscribeDeviceAndDisconnect(
                                    tenant, mor, Utils.EXPLORER_DEVICE_SUBSCRIPTION);
                        }
                    }
                    log.info("{} - Explorer subscriptions removed for {} device(s) (source={}, deviceType={})",
                            tenant, session.getSubscribedDeviceCount(), session.getSourceId(), session.getDeviceType());
                }
            } else {
                AConnectorClient client = connectorRegistry.getClientForTenant(tenant, session.getConnectorIdentifier());
                // getClientForTenant() returns null (not a ConnectorRegistryException) once the
                // connector has been deleted/deregistered — e.g. removed while this session was
                // still open. Nothing left to unregister from in that case.
                if (client == null) {
                    log.debug("{} - Skipping explorer listener unregister: connector {} no longer registered",
                            tenant, session.getConnectorIdentifier());
                } else {
                    client.removeExplorerListener(listener);
                    // Unsubscribe the broker topic only if no other still-active explorer session on
                    // the same connector needs the exact same topic. Without this check, stopping one
                    // explorer session (e.g. a different user/tab exploring the same topic) would
                    // unsubscribe the broker topic out from under every other concurrent session —
                    // client.unsubscribeExplorerTopic() itself only guards against active mappings.
                    if (!otherSessionStillNeedsTopic(tenant, session)) {
                        client.unsubscribeExplorerTopic(session.getTopic());
                    }
                }
            }
        } catch (ConnectorRegistryException e) {
            // Connector may already be gone — safe to ignore
            log.debug("{} - Could not unregister explorer listener (connector gone?): {}", tenant, e.getMessage());
        }
    }

    private Consumer<ConnectorMessage> buildListener(ExplorerSession session, String topicFilter) {
        return message -> {
            // Optional topic filter — skip messages that don't match
            if (!topicMatches(topicFilter, message.getTopic())) {
                return;
            }

            // Optional source filter for OUTBOUND sessions (device or group). A group is expanded
            // to its member device IDs at session start, so membership — not equality with the
            // originally selected sourceId — is what determines a match here.
            if (session.getSourceId() != null
                    && !session.isDeviceSubscribed(message.getSourceId())) {
                return;
            }

            // Optional device-type filter for OUTBOUND sessions.
            // The resolved type is cached per session so each unique sourceId is looked up at most once.
            if (session.getDeviceType() != null && message.getSourceId() != null) {
                String resolvedType = session.getDeviceTypeCache().computeIfAbsent(
                        message.getSourceId(),
                        sid -> {
                            ManagedObjectRepresentation mor = c8yAgent.getManagedObjectForId(
                                    session.getTenant(), sid, false);
                            return (mor != null && mor.getType() != null) ? mor.getType() : "";
                        });
                if (!session.getDeviceType().equals(resolvedType)) {
                    return;
                }
            }

            int payloadHash = Arrays.hashCode(message.getPayload());
            String dedupKey = session.getSessionId() + "::" + message.getTopic() + "::" + payloadHash;
            long now = System.currentTimeMillis();

            if ("OUTBOUND".equals(session.getDirection())) {
                // Notification 2.0 events are delivered once per connector; N connectors → N copies.
                Long prev = outboundDedupCache.put(dedupKey, now);
                if (prev != null && now - prev < OUTBOUND_DEDUP_WINDOW_MS) {
                    return;
                }
            } else {
                // Overlapping MQTT subscriptions (e.g. mapping on "a/b" + explorer on "a/#") cause
                // the broker to deliver the same message once per matching subscription.
                Long prev = inboundDedupCache.put(dedupKey, now);
                if (prev != null && now - prev < INBOUND_DEDUP_WINDOW_MS) {
                    return;
                }
            }

            // Text payloads are passed as UTF-8 strings, anything else as Base64 (binary = true)
            PayloadClassifier.Result classified = PayloadClassifier.classify(message.getPayload());
            String payload = classified.isBinary()
                    ? Base64.getEncoder().encodeToString(message.getPayload())
                    : classified.text();

            ExplorerMessage msg = ExplorerMessage.builder()
                    .topic(message.getTopic())
                    .connectorIdentifier(session.getConnectorIdentifier())
                    .connectorName(session.getConnectorName())
                    .connectorType(session.getConnectorType())
                    .clientId(message.getClientId())
                    .key(message.getKey())
                    .metadata(message.getMetadata())
                    .direction(session.getDirection())
                    .receivedAt(System.currentTimeMillis())
                    .payload(payload)
                    .binary(classified.isBinary())
                    .payloadType(classified.type().name())
                    .payloadSize(message.getPayload() == null ? 0 : message.getPayload().length)
                    .binaryFormat(classified.binaryFormat())
                    .sourceId(message.getSourceId())
                    .build();

            ConcurrentLinkedDeque<ExplorerMessage> deque = session.getMessages();
            deque.addLast(msg);
            // Trim oldest messages once the limit is exceeded
            while (deque.size() > session.getMaxMessages()) {
                deque.pollFirst();
            }
        };
    }

    /**
     * Lightweight MQTT-style wildcard matching: {@code +} matches a single level, {@code #}
     * matches the rest of the path. Plain topics are matched exactly.
     */
    static boolean topicMatches(String filter, String topic) {
        if (filter == null || filter.isEmpty() || filter.equals("#")) return true;
        if (filter.equals(topic)) return true;
        if (!filter.contains("+") && !filter.contains("#")) return false;

        String[] filterParts = filter.split("/", -1);
        String[] topicParts = topic.split("/", -1);

        for (int i = 0; i < filterParts.length; i++) {
            if ("#".equals(filterParts[i])) return true;
            if (i >= topicParts.length) return false;
            if (!"+".equals(filterParts[i]) && !filterParts[i].equals(topicParts[i])) return false;
        }
        return filterParts.length == topicParts.length;
    }
}
