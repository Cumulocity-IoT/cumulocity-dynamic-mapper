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

package dynamic.mapper.notification.service;

import com.cumulocity.microservice.subscription.service.MicroserviceSubscriptionsService;
import com.cumulocity.model.idtype.GId;
import com.cumulocity.rest.representation.inventory.ManagedObjectRepresentation;
import com.cumulocity.rest.representation.reliable.notification.NotificationSubscriptionFilterRepresentation;
import com.cumulocity.rest.representation.reliable.notification.NotificationSubscriptionRepresentation;
import com.cumulocity.sdk.client.SDKException;
import com.cumulocity.sdk.client.messaging.notifications.NotificationSubscriptionApi;
import com.cumulocity.sdk.client.messaging.notifications.NotificationSubscriptionCollection;
import com.cumulocity.sdk.client.messaging.notifications.NotificationSubscriptionFilter;
import com.cumulocity.sdk.client.messaging.notifications.PagedNotificationSubscriptionCollectionRepresentation;
import dynamic.mapper.core.C8YAgent;
import dynamic.mapper.core.ServiceRegistry;
import dynamic.mapper.model.API;
import dynamic.mapper.model.status.LoggingEventType;
import dynamic.mapper.notification.Utils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.lang.reflect.Field;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import dynamic.mapper.notification.NotificationSubscriptionResponse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
@ExtendWith(MockitoExtension.class)
class SubscriptionManagerTest {

    @Mock
    private NotificationSubscriptionApi subscriptionAPI;
    @Mock
    private MicroserviceSubscriptionsService subscriptionsService;
    @Mock
    private NotificationConnectionManager connectionManager;
    @Mock
    private MqttPushManager mqttPushManager;
    @Mock
    private ServiceRegistry serviceRegistry;

    private ExecutorService virtualThreadPool;
    private final SubscriptionQueryService queryService = mock(SubscriptionQueryService.class);
    private final DeviceDiscoveryService deviceDiscoveryService = mock(DeviceDiscoveryService.class);
    private SubscriptionManager subscriptionManager;

    @BeforeEach
    void setUp() {
        virtualThreadPool = Executors.newVirtualThreadPerTaskExecutor();

        // Make callForTenant invoke the callable directly
        lenient().when(subscriptionsService.callForTenant(anyString(), any()))
                .thenAnswer(inv -> inv.getArgument(1, java.util.concurrent.Callable.class).call());
        // Make runForTenant invoke the runnable directly
        lenient().doAnswer(inv -> {
            inv.getArgument(1, Runnable.class).run();
            return null;
        }).when(subscriptionsService).runForTenant(anyString(), any());

        subscriptionManager = new SubscriptionManager(
                subscriptionAPI,
                subscriptionsService,
                connectionManager,
                mqttPushManager,
                virtualThreadPool,
                serviceRegistry,
                queryService,
                deviceDiscoveryService);
    }

    // -------------------------------------------------------------------------
    // H1: non-atomic contains()+add() allows concurrent duplicate subscriptions
    // -------------------------------------------------------------------------

    /**
     * H1: Concurrent calls for the same tenant+device must produce exactly one
     * subscriptionAPI.subscribe() call.
     * Fails against the current synchronizedSet contains()+add() because both
     * threads can pass contains() before either calls add().
     */
    @Test
    void subscribeDeviceAndConnect_concurrentCalls_subscribesExactlyOnce() throws Exception {
        ManagedObjectRepresentation mor = morWithId("device-1");

        AtomicInteger subscribeCount = new AtomicInteger();
        AtomicInteger subscribeEntered = new AtomicInteger();
        AtomicInteger callsReturned = new AtomicInteger();
        CountDownLatch releaseSubscribe = new CountDownLatch(1);
        when(subscriptionAPI.subscribe(any())).thenAnswer(inv -> {
            // keep processingKey in set until the test has seen every other caller get past add()
            subscribeEntered.incrementAndGet();
            releaseSubscribe.await(10, TimeUnit.SECONDS);
            subscribeCount.incrementAndGet();
            return stubNsr("device-1");
        });
        // Pre-build before when() to avoid UnfinishedStubbing — mock() inside thenReturn() corrupts state
        NotificationSubscriptionCollection empty1 = emptyCollection();
        lenient().when(subscriptionAPI.getSubscriptionsByFilter(any()))
                .thenReturn(empty1);

        int threadCount = 20;
        CountDownLatch ready = new CountDownLatch(threadCount);
        CountDownLatch start = new CountDownLatch(1);

        List<Future<?>> futures = new java.util.ArrayList<>();
        for (int i = 0; i < threadCount; i++) {
            futures.add(virtualThreadPool.submit(() -> {
                ready.countDown();
                try { start.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                try {
                    subscriptionManager
                            .subscribeDeviceAndConnect("t1", mor, API.ALL, Utils.DYNAMIC_DEVICE_SUBSCRIPTION)
                            .get(5, TimeUnit.SECONDS);
                } catch (Exception ignored) {
                } finally {
                    callsReturned.incrementAndGet();
                }
                return null;
            }));
        }

        ready.await();
        start.countDown();
        // Correct guard: one caller is parked inside subscribe() and the other 19 return as duplicates.
        // Broken guard: a second caller enters subscribe() too.
        dynamic.mapper.util.TestWait.until(
                () -> callsReturned.get() == threadCount - 1 || subscribeEntered.get() > 1,
                "all other callers passed the processing guard");
        releaseSubscribe.countDown();
        for (Future<?> f : futures) f.get(10, TimeUnit.SECONDS);

        // Contract: exactly one real C8Y subscription must be created
        assertEquals(1, subscribeCount.get(),
                "H1 bug: non-atomic contains()+add() lets concurrent threads each call subscribe(). " +
                "Got " + subscribeCount.get() + " calls instead of 1.");
    }

    // -------------------------------------------------------------------------
    // H2: processingDevices not tenant-scoped — same device ID, different tenants
    // -------------------------------------------------------------------------

    /**
     * H2: Two tenants sharing the same device ID must both get a subscription.
     * Fails because processingDevices is keyed by deviceId only — tenantB's
     * call is silently dropped while tenantA's entry is in the set.
     */
    @Test
    void subscribeDeviceAndConnect_sameDeviceIdDifferentTenants_bothProceed() throws Exception {
        ManagedObjectRepresentation morA = morWithId("device-1");
        ManagedObjectRepresentation morB = morWithId("device-1");

        AtomicInteger subscribeCount = new AtomicInteger();
        CountDownLatch bothEntered = new CountDownLatch(2);
        when(subscriptionAPI.subscribe(any())).thenAnswer(inv -> {
            // keep entry in processingDevices until the other request is inside subscribe() too
            bothEntered.countDown();
            bothEntered.await(5, TimeUnit.SECONDS);
            subscribeCount.incrementAndGet();
            return stubNsr("device-1");
        });
        NotificationSubscriptionCollection empty2 = emptyCollection();
        lenient().when(subscriptionAPI.getSubscriptionsByFilter(any()))
                .thenReturn(empty2);

        CountDownLatch start = new CountDownLatch(1);
        Future<?> fa = virtualThreadPool.submit(() -> {
            start.await();
            subscriptionManager.subscribeDeviceAndConnect("tenantA", morA, API.ALL, Utils.DYNAMIC_DEVICE_SUBSCRIPTION)
                    .get(5, TimeUnit.SECONDS);
            return null;
        });
        Future<?> fb = virtualThreadPool.submit(() -> {
            start.await();
            subscriptionManager.subscribeDeviceAndConnect("tenantB", morB, API.ALL, Utils.DYNAMIC_DEVICE_SUBSCRIPTION)
                    .get(5, TimeUnit.SECONDS);
            return null;
        });

        start.countDown();
        fa.get(10, TimeUnit.SECONDS);
        fb.get(10, TimeUnit.SECONDS);

        assertEquals(2, subscribeCount.get(),
                "H2 bug: processingDevices is not tenant-scoped. " +
                "tenantB's device was dropped because tenantA's same ID was in the set. " +
                "Got " + subscribeCount.get() + " calls instead of 2.");
    }

    // -------------------------------------------------------------------------
    // DELETE-first order: old subscription is removed before the new one is created.
    // C8Y subscriptions are keyed by (subscription-name, context); attempting to
    // create a new tenant-scoped subscription while the old one still exists always
    // returns 409, so DELETE must come first.
    // If the subsequent CREATE fails the old filter is re-created (best effort rollback).
    // -------------------------------------------------------------------------

    @Test
    void updateSubscriptionByType_createFails_restoresPreviousFilter() {
        NotificationSubscriptionRepresentation existing = stubNsr("existing");
        existing.setContext("tenant"); // required so findExistingTypeSubscription() returns this NSR
        NotificationSubscriptionFilterRepresentation filter = new NotificationSubscriptionFilterRepresentation();
        filter.setTypeFilter("'cBy_OldType'");
        existing.setSubscriptionFilter(filter);

        NotificationSubscriptionCollection existingCol = singletonCollection(existing);
        when(subscriptionAPI.getSubscriptionsByFilter(any())).thenReturn(existingCol);
        // first create (new filter) fails, second create (restore of old filter) succeeds
        when(subscriptionAPI.subscribe(any()))
                .thenThrow(new SDKException(500, "C8Y unavailable"))
                .thenReturn(stubNsr("restored"));

        assertThrows(RuntimeException.class,
                () -> subscriptionManager.updateSubscriptionByType("t1", List.of("cBy_NewType")));

        verify(subscriptionAPI, times(1)).delete(existing);
        var captor = org.mockito.ArgumentCaptor.forClass(NotificationSubscriptionRepresentation.class);
        verify(subscriptionAPI, times(2)).subscribe(captor.capture());
        assertEquals("'cBy_NewType'", captor.getAllValues().get(0).getSubscriptionFilter().getTypeFilter());
        assertEquals("'cBy_OldType'", captor.getAllValues().get(1).getSubscriptionFilter().getTypeFilter());
    }

    @Test
    void updateSubscriptionByType_sameTypes_isNoOpAndKeepsSubscription() {
        NotificationSubscriptionRepresentation existing = stubNsr("existing");
        existing.setContext("tenant");
        NotificationSubscriptionFilterRepresentation filter = new NotificationSubscriptionFilterRepresentation();
        filter.setTypeFilter("'cBy_A' or 'cBy_B'");
        existing.setSubscriptionFilter(filter);
        NotificationSubscriptionCollection existingCol = singletonCollection(existing);
        when(subscriptionAPI.getSubscriptionsByFilter(any())).thenReturn(existingCol);

        var response = subscriptionManager.updateSubscriptionByType("t1", List.of("cBy_B", "cBy_A"));

        verify(subscriptionAPI, never()).delete(any(NotificationSubscriptionRepresentation.class));
        verify(subscriptionAPI, never()).subscribe(any());
        assertEquals(NotificationSubscriptionResponse.SubscriptionStatus.ACTIVE, response.getStatus());
        assertEquals(2, response.getTypes().size());
    }

    @Test
    void updateSubscriptionByType_emptyList_deletesExistingSubscription() {
        NotificationSubscriptionRepresentation existing = stubNsr("existing");
        existing.setContext("tenant");
        NotificationSubscriptionFilterRepresentation filter = new NotificationSubscriptionFilterRepresentation();
        filter.setTypeFilter("'cBy_A'");
        existing.setSubscriptionFilter(filter);
        NotificationSubscriptionCollection existingCol = singletonCollection(existing);
        when(subscriptionAPI.getSubscriptionsByFilter(any())).thenReturn(existingCol);

        var response = subscriptionManager.updateSubscriptionByType("t1", List.of());

        verify(subscriptionAPI, times(1)).delete(existing);
        assertEquals(NotificationSubscriptionResponse.SubscriptionStatus.INACTIVE, response.getStatus());
    }

    @Test
    void updateSubscriptionByType_createAndRestoreFail_stillThrowsOriginalFailure() {
        NotificationSubscriptionRepresentation existing = stubNsr("existing");
        existing.setContext("tenant");
        NotificationSubscriptionFilterRepresentation filter = new NotificationSubscriptionFilterRepresentation();
        filter.setTypeFilter("'cBy_OldType'");
        existing.setSubscriptionFilter(filter);

        NotificationSubscriptionCollection existingCol = singletonCollection(existing);
        when(subscriptionAPI.getSubscriptionsByFilter(any())).thenReturn(existingCol);
        when(subscriptionAPI.subscribe(any())).thenThrow(new SDKException(500, "C8Y unavailable"));
        subscriptionManager.typeRestorePausesMs = new long[] { 0, 0, 0 };

        assertThrows(RuntimeException.class,
                () -> subscriptionManager.updateSubscriptionByType("t1", List.of("cBy_NewType")));

        // the failed create, then three attempts to restore the previous filter
        verify(subscriptionAPI, times(4)).subscribe(any());
    }

    // -------------------------------------------------------------------------
    // checkAndHandleDeduplication fast path: subscription families other than
    // STATIC/DYNAMIC (e.g. explorer) always proceed and must not pay the
    // per-device dedup lookup GETs, since their result was always discarded.
    // -------------------------------------------------------------------------

    @Test
    void subscribeDeviceAndConnect_explorerSubscription_skipsDedupLookupsEntirely() throws Exception {
        ManagedObjectRepresentation mor = morWithId("device-1");
        when(subscriptionAPI.subscribe(any())).thenReturn(stubNsr("device-1"));

        subscriptionManager
                .subscribeDeviceAndConnect("t1", mor, API.ALL, Utils.EXPLORER_DEVICE_SUBSCRIPTION)
                .get(5, TimeUnit.SECONDS);

        verify(subscriptionAPI, never()).getSubscriptionsByFilter(any());
        verify(subscriptionAPI, times(1)).subscribe(any());
    }

    // -------------------------------------------------------------------------
    // Batch dedup pre-fetch: fetchDeviceIdsForSubscription + the 5-arg
    // subscribeDeviceAndConnect overload for bulk DYNAMIC_DEVICE_SUBSCRIPTION callers.
    // -------------------------------------------------------------------------

    @Test
    void fetchDeviceIdsForSubscription_aggregatesSourceIdsAcrossAllPages() {
        NotificationSubscriptionRepresentation nsr1 = stubNsrWithSource("sub-1", "device-1");
        NotificationSubscriptionRepresentation nsr2 = stubNsrWithSource("sub-2", "device-2");
        NotificationSubscriptionCollection multi = multiCollection(nsr1, nsr2);
        when(subscriptionAPI.getSubscriptionsByFilter(any())).thenReturn(multi);

        java.util.Set<String> ids = subscriptionManager
                .fetchDeviceIdsForSubscription("t1", Utils.DYNAMIC_DEVICE_SUBSCRIPTION);

        assertEquals(java.util.Set.of("device-1", "device-2"), ids);
    }

    @Test
    void subscribeDeviceAndConnect_dynamicWithKnownId_skipsWithoutSubscribing() throws Exception {
        ManagedObjectRepresentation mor = morWithId("device-1");
        java.util.Set<String> known = java.util.Set.of("device-1");

        subscriptionManager
                .subscribeDeviceAndConnect("t1", mor, API.ALL, Utils.DYNAMIC_DEVICE_SUBSCRIPTION, known)
                .get(5, TimeUnit.SECONDS);

        verify(subscriptionAPI, never()).subscribe(any());
        verify(subscriptionAPI, never()).getSubscriptionsByFilter(any());
    }

    @Test
    void subscribeDeviceAndConnect_dynamicWithUnknownId_proceedsNormally() throws Exception {
        ManagedObjectRepresentation mor = morWithId("device-2");
        java.util.Set<String> known = java.util.Set.of("device-1"); // does not contain device-2
        when(subscriptionAPI.subscribe(any())).thenReturn(stubNsr("device-2"));
        NotificationSubscriptionCollection empty = emptyCollection();
        lenient().when(subscriptionAPI.getSubscriptionsByFilter(any())).thenReturn(empty);

        subscriptionManager
                .subscribeDeviceAndConnect("t1", mor, API.ALL, Utils.DYNAMIC_DEVICE_SUBSCRIPTION, known)
                .get(5, TimeUnit.SECONDS);

        verify(subscriptionAPI, times(1)).subscribe(any());
    }

    @Test
    void subscribeDeviceAndConnect_nonDynamicSubscription_ignoresKnownIdsSet() throws Exception {
        // Guard only applies when requesting DYNAMIC_DEVICE_SUBSCRIPTION — a STATIC request
        // for a device present in a "known dynamic" set must still go through the normal
        // (dynamic-beats-static) dedup path, not be silently skipped by the batch guard.
        ManagedObjectRepresentation mor = morWithId("device-1");
        java.util.Set<String> known = java.util.Set.of("device-1");
        // hasSubscriptionForDevice(DYNAMIC) -> true, so checkAndHandleDeduplication skips (dynamic beats static)
        NotificationSubscriptionRepresentation existingDynamic = stubNsrWithSource("sub-1", "device-1");
        NotificationSubscriptionCollection existingCol = singletonCollection(existingDynamic);
        when(subscriptionAPI.getSubscriptionsByFilter(any())).thenReturn(existingCol);

        subscriptionManager
                .subscribeDeviceAndConnect("t1", mor, API.ALL, Utils.STATIC_DEVICE_SUBSCRIPTION, known)
                .get(5, TimeUnit.SECONDS);

        // Reached the real dedup path (proven by the lookup GET happening) rather than the batch short-circuit
        verify(subscriptionAPI, atLeastOnce()).getSubscriptionsByFilter(any());
        verify(subscriptionAPI, never()).subscribe(any());
    }

    // -------------------------------------------------------------------------
    // resyncTypeSubscription / backfillDevicesForType: backfill existing devices
    // into an already-configured type subscription.
    // -------------------------------------------------------------------------

    @Test
    void resyncTypeSubscription_typeNotConfigured_throwsWithoutStartingBackfill() {
        NotificationSubscriptionRepresentation existing = stubNsr("type-sub");
        existing.setContext("tenant");
        NotificationSubscriptionFilterRepresentation filter = new NotificationSubscriptionFilterRepresentation();
        filter.setTypeFilter("'otherType'");
        existing.setSubscriptionFilter(filter);
        NotificationSubscriptionCollection existingCol = singletonCollection(existing);
        when(subscriptionAPI.getSubscriptionsByFilter(any())).thenReturn(existingCol);

        assertThrows(IllegalArgumentException.class,
                () -> subscriptionManager.resyncTypeSubscription("t1", "myType"));

        verifyNoInteractions(serviceRegistry);
    }

    @Test
    void resyncTypeSubscription_noTypeSubscriptionConfiguredAtAll_throws() {
        NotificationSubscriptionCollection empty = emptyCollection();
        when(subscriptionAPI.getSubscriptionsByFilter(any())).thenReturn(empty);

        assertThrows(IllegalArgumentException.class,
                () -> subscriptionManager.resyncTypeSubscription("t1", "myType"));
    }

    @Test
    void resyncTypeSubscription_configuredType_subscribesNewDeviceAndSkipsKnownDevice() throws Exception {
        NotificationSubscriptionRepresentation existingTypeSub = stubNsr("type-sub");
        existingTypeSub.setContext("tenant");
        NotificationSubscriptionFilterRepresentation filter = new NotificationSubscriptionFilterRepresentation();
        filter.setTypeFilter("'myType'");
        existingTypeSub.setSubscriptionFilter(filter);

        NotificationSubscriptionRepresentation alreadyDynamicNsr = stubNsrWithSource("existing-dyn", "device-1");

        // Distinguish the 3 kinds of getSubscriptionsByFilter calls by their actual filter shape:
        // (1) type-subscription lookup (subscription=MANAGEMENT, context=tenant, no source)
        // (2) bulk dedup pre-fetch (subscription=DYNAMIC, context=mo, no source)
        // (3) per-device dedup lookups for device-2 (subscription=DYNAMIC/STATIC, bySource set)
        when(subscriptionAPI.getSubscriptionsByFilter(any())).thenAnswer(inv -> {
            NotificationSubscriptionFilter f = inv.getArgument(0);
            if (Utils.MANAGEMENT_SUBSCRIPTION.equals(f.getSubscription()) && "tenant".equals(f.getContext())) {
                return singletonCollection(existingTypeSub);
            }
            if (Utils.DYNAMIC_DEVICE_SUBSCRIPTION.equals(f.getSubscription()) && f.getSource() == null) {
                return singletonCollection(alreadyDynamicNsr);
            }
            return emptyCollection(); // per-device dedup lookups for device-2 -> not subscribed yet
        });
        when(subscriptionAPI.subscribe(any())).thenReturn(stubNsr("device-2"));

        C8YAgent mockC8yAgent = mock(C8YAgent.class);
        when(serviceRegistry.getC8yAgent()).thenReturn(mockC8yAgent);
        doAnswer(inv -> {
            Consumer<ManagedObjectRepresentation> consumer = inv.getArgument(3);
            consumer.accept(morWithId("device-1")); // already dynamically subscribed -> should be skipped
            consumer.accept(morWithId("device-2")); // new -> should be subscribed
            return null;
        }).when(mockC8yAgent).forEachManagedObjectByType(eq("t1"), eq("myType"), any(), any());

        subscriptionManager.resyncTypeSubscription("t1", "myType");

        verify(mockC8yAgent, timeout(5000)).createLoggingEvent(
                contains("finished"),
                eq(LoggingEventType.BACKFILL_SUBSCRIPTION_EVENT_TYPE),
                any(), eq("t1"),
                argThat((Map<String, String> props) -> "1".equals(props.get("subscribed"))
                        && "1".equals(props.get("skipped"))
                        && "0".equals(props.get("failed"))));

        // Only device-2 was actually subscribed; device-1 was skipped via the batch pre-fetch
        verify(subscriptionAPI, times(1)).subscribe(any());
        // Clients are reconnected once for the whole batch, not once per device
        verify(connectionManager, times(1)).reconnectStaticDeviceClientsForNewSubscription("t1");
        verify(connectionManager, times(1)).reconnectDynamicDeviceClientsForNewSubscription("t1");
    }

    private void stubTypeConfigured(String type) {
        NotificationSubscriptionRepresentation existingTypeSub = stubNsr("type-sub");
        existingTypeSub.setContext("tenant");
        NotificationSubscriptionFilterRepresentation filter = new NotificationSubscriptionFilterRepresentation();
        filter.setTypeFilter("'" + type + "'");
        existingTypeSub.setSubscriptionFilter(filter);
        when(subscriptionAPI.getSubscriptionsByFilter(any())).thenAnswer(inv -> {
            NotificationSubscriptionFilter f = inv.getArgument(0);
            if (Utils.MANAGEMENT_SUBSCRIPTION.equals(f.getSubscription()) && "tenant".equals(f.getContext())) {
                return singletonCollection(existingTypeSub);
            }
            return emptyCollection();
        });
    }

    @Test
    void resyncTypeSubscription_scanFails_reportsIncompleteWithoutSubscribedCount() throws Exception {
        stubTypeConfigured("myType");
        when(subscriptionAPI.subscribe(any())).thenReturn(stubNsr("device-1"));

        C8YAgent mockC8yAgent = mock(C8YAgent.class);
        when(serviceRegistry.getC8yAgent()).thenReturn(mockC8yAgent);
        doAnswer(inv -> {
            Consumer<ManagedObjectRepresentation> consumer = inv.getArgument(3);
            consumer.accept(morWithId("device-1"));
            throw new IllegalStateException("page 2 failed");
        }).when(mockC8yAgent).forEachManagedObjectByType(eq("t1"), eq("myType"), any(), any());

        subscriptionManager.resyncTypeSubscription("t1", "myType");

        // No "subscribed" key: the UI must not treat this as a completed sync
        verify(mockC8yAgent, timeout(5000)).createLoggingEvent(
                contains("INCOMPLETE"),
                eq(LoggingEventType.BACKFILL_SUBSCRIPTION_EVENT_TYPE),
                any(), eq("t1"),
                argThat((Map<String, String> props) -> !props.containsKey("subscribed")
                        && "1".equals(props.get("subscribedBeforeFailure"))
                        && "page 2 failed".equals(props.get("error"))));
    }

    @Test
    void resyncTypeSubscription_unexpectedFailure_stillReportsAndReleasesGuard() throws Exception {
        stubTypeConfigured("myType");

        C8YAgent mockC8yAgent = mock(C8YAgent.class);
        when(serviceRegistry.getC8yAgent()).thenReturn(mockC8yAgent);
        // The "started" event itself blows up
        doThrow(new RuntimeException("event api down")).when(mockC8yAgent).createLoggingEvent(
                contains("started"), any(), any(), any(), any());

        subscriptionManager.resyncTypeSubscription("t1", "myType");

        verify(mockC8yAgent, timeout(5000)).createLoggingEvent(
                contains("INCOMPLETE"), any(), any(), eq("t1"), any());
        // Guard released: a new resync of the same type is accepted again
        assertDoesNotThrow(() -> subscriptionManager.resyncTypeSubscription("t1", "myType"));
    }

    @Test
    void resyncTypeSubscription_prefetchFails_reportsIncompleteAndSubscribesNothing() throws Exception {
        NotificationSubscriptionRepresentation existingTypeSub = stubNsr("type-sub");
        existingTypeSub.setContext("tenant");
        NotificationSubscriptionFilterRepresentation filter = new NotificationSubscriptionFilterRepresentation();
        filter.setTypeFilter("'myType'");
        existingTypeSub.setSubscriptionFilter(filter);
        when(subscriptionAPI.getSubscriptionsByFilter(any())).thenAnswer(inv -> {
            NotificationSubscriptionFilter f = inv.getArgument(0);
            if (Utils.MANAGEMENT_SUBSCRIPTION.equals(f.getSubscription()) && "tenant".equals(f.getContext())) {
                return singletonCollection(existingTypeSub);
            }
            throw new SDKException(500, "lookup failed");
        });

        C8YAgent mockC8yAgent = mock(C8YAgent.class);
        when(serviceRegistry.getC8yAgent()).thenReturn(mockC8yAgent);

        subscriptionManager.resyncTypeSubscription("t1", "myType");

        verify(mockC8yAgent, timeout(5000)).createLoggingEvent(
                contains("INCOMPLETE"), any(), any(), eq("t1"), any());
        verify(mockC8yAgent, never()).forEachManagedObjectByType(any(), any(), any(), any());
        verify(subscriptionAPI, never()).subscribe(any());
    }

    @Test
    void subscribeDeviceAndConnect_knownInNeitherSet_skipsDedupLookups() throws Exception {
        when(subscriptionAPI.subscribe(any())).thenReturn(stubNsr("device-2"));

        subscriptionManager.subscribeDeviceAndConnect("t1", morWithId("device-2"), API.ALL,
                Utils.DYNAMIC_DEVICE_SUBSCRIPTION, java.util.Set.of("x"), java.util.Set.of("y"))
                .get(5, TimeUnit.SECONDS);

        verify(subscriptionAPI, times(1)).subscribe(any());
        verify(subscriptionAPI, never()).getSubscriptionsByFilter(any());
    }

    @Test
    void subscribeDeviceAndConnect_knownStatic_stillTakesDedupPath() throws Exception {
        when(subscriptionAPI.subscribe(any())).thenReturn(stubNsr("device-2"));
        NotificationSubscriptionCollection empty = emptyCollection();
        lenient().when(subscriptionAPI.getSubscriptionsByFilter(any())).thenReturn(empty);

        subscriptionManager.subscribeDeviceAndConnect("t1", morWithId("device-2"), API.ALL,
                Utils.DYNAMIC_DEVICE_SUBSCRIPTION, java.util.Set.of("x"), java.util.Set.of("device-2"))
                .get(5, TimeUnit.SECONDS);

        verify(subscriptionAPI, atLeastOnce()).getSubscriptionsByFilter(any());
    }

    @Test
    void subscribeDeviceAndConnect_dedupLookupFails_doesNotCreateSubscription() {
        when(subscriptionAPI.getSubscriptionsByFilter(any())).thenThrow(new RuntimeException("c8y unavailable"));

        var future = subscriptionManager.subscribeDeviceAndConnect("t1", morWithId("device-9"), API.ALL,
                Utils.DYNAMIC_DEVICE_SUBSCRIPTION);

        org.junit.jupiter.api.Assertions.assertThrows(java.util.concurrent.ExecutionException.class,
                () -> future.get(5, TimeUnit.SECONDS));
        verify(subscriptionAPI, never()).subscribe(any());
    }

    @Test
    void updateSubscriptionByType_lookupFails_doesNotOverwriteExistingTypes() {
        when(subscriptionAPI.getSubscriptionsByFilter(any())).thenThrow(new RuntimeException("c8y unavailable"));

        org.junit.jupiter.api.Assertions.assertThrows(RuntimeException.class,
                () -> subscriptionManager.updateSubscriptionByType("t1", java.util.List.of("newType")));
        verify(subscriptionAPI, never()).subscribe(any());
        verify(subscriptionAPI, never()).delete(
                any(com.cumulocity.rest.representation.reliable.notification.NotificationSubscriptionRepresentation.class));
    }

    @Test
    void checkNotificationServiceAvailability_distinguishesAbsentFromTransientFailure() {
        doThrow(new com.cumulocity.sdk.client.SDKException(404, "not found")).when(subscriptionAPI).getSubscriptions();
        org.junit.jupiter.api.Assertions.assertEquals(SubscriptionManager.ServiceAvailability.UNAVAILABLE,
                subscriptionManager.checkNotificationServiceAvailability("t1"));

        doThrow(new com.cumulocity.sdk.client.SDKException(503, "down")).when(subscriptionAPI).getSubscriptions();
        org.junit.jupiter.api.Assertions.assertEquals(SubscriptionManager.ServiceAvailability.UNKNOWN,
                subscriptionManager.checkNotificationServiceAvailability("t1"));
        org.junit.jupiter.api.Assertions.assertFalse(subscriptionManager.isNotificationServiceAvailable("t1"));
    }

    @Test
    void resyncTypeSubscription_sameTypeAlreadyRunning_rejected() throws Exception {
        stubTypeConfigured("myType");

        C8YAgent mockC8yAgent = mock(C8YAgent.class);
        when(serviceRegistry.getC8yAgent()).thenReturn(mockC8yAgent);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        doAnswer(inv -> {
            release.await(5, java.util.concurrent.TimeUnit.SECONDS);
            return null;
        }).when(mockC8yAgent).forEachManagedObjectByType(eq("t1"), eq("myType"), any(), any());

        subscriptionManager.resyncTypeSubscription("t1", "myType");
        assertThrows(IllegalStateException.class,
                () -> subscriptionManager.resyncTypeSubscription("t1", "myType"));

        release.countDown();
        verify(mockC8yAgent, timeout(5000)).createLoggingEvent(
                contains("finished"), any(), any(), eq("t1"), any());
    }

    /**
     * A device that the batch pre-fetch missed but subscribeDeviceAndConnect's own dedup skips
     * (null future) must be reported as skipped, not as a newly subscribed device.
     */
    @Test
    void resyncTypeSubscription_dedupSkippedInsideSubscribe_countedAsSkippedNotSubscribed() throws Exception {
        NotificationSubscriptionRepresentation existingTypeSub = stubNsr("type-sub");
        existingTypeSub.setContext("tenant");
        NotificationSubscriptionFilterRepresentation filter = new NotificationSubscriptionFilterRepresentation();
        filter.setTypeFilter("'myType'");
        existingTypeSub.setSubscriptionFilter(filter);
        NotificationSubscriptionRepresentation dynamicForDevice = stubNsrWithSource("dyn", "device-2");

        when(subscriptionAPI.getSubscriptionsByFilter(any())).thenAnswer(inv -> {
            NotificationSubscriptionFilter f = inv.getArgument(0);
            if (Utils.MANAGEMENT_SUBSCRIPTION.equals(f.getSubscription()) && "tenant".equals(f.getContext())) {
                return singletonCollection(existingTypeSub);
            }
            if (Utils.DYNAMIC_DEVICE_SUBSCRIPTION.equals(f.getSubscription()) && f.getSource() == null) {
                return emptyCollection(); // pre-fetch knows nothing
            }
            if (Utils.STATIC_DEVICE_SUBSCRIPTION.equals(f.getSubscription()) && f.getSource() == null) {
                // device has a static subscription, so it must go through the per-device dedup lookups
                return singletonCollection(stubNsrWithSource("st", "device-2"));
            }
            if (Utils.DYNAMIC_DEVICE_SUBSCRIPTION.equals(f.getSubscription())) {
                return singletonCollection(dynamicForDevice); // per-device dedup finds it
            }
            return emptyCollection();
        });

        C8YAgent mockC8yAgent = mock(C8YAgent.class);
        when(serviceRegistry.getC8yAgent()).thenReturn(mockC8yAgent);
        doAnswer(inv -> {
            Consumer<ManagedObjectRepresentation> consumer = inv.getArgument(3);
            consumer.accept(morWithId("device-2"));
            return null;
        }).when(mockC8yAgent).forEachManagedObjectByType(eq("t1"), eq("myType"), any(), any());

        subscriptionManager.resyncTypeSubscription("t1", "myType");

        verify(mockC8yAgent, timeout(5000)).createLoggingEvent(
                contains("finished"),
                eq(LoggingEventType.BACKFILL_SUBSCRIPTION_EVENT_TYPE),
                any(), eq("t1"),
                argThat((Map<String, String> props) -> "0".equals(props.get("subscribed"))
                        && "1".equals(props.get("skipped"))
                        && "0".equals(props.get("failed"))));
        verify(subscriptionAPI, never()).subscribe(any());
    }

    @Test
    void resyncTypeSubscription_deviceSubscribeFails_countedAsFailedNotThrown() throws Exception {
        NotificationSubscriptionRepresentation existingTypeSub = stubNsr("type-sub");
        existingTypeSub.setContext("tenant");
        NotificationSubscriptionFilterRepresentation filter = new NotificationSubscriptionFilterRepresentation();
        filter.setTypeFilter("'myType'");
        existingTypeSub.setSubscriptionFilter(filter);

        when(subscriptionAPI.getSubscriptionsByFilter(any())).thenAnswer(inv -> {
            NotificationSubscriptionFilter f = inv.getArgument(0);
            if (Utils.MANAGEMENT_SUBSCRIPTION.equals(f.getSubscription()) && "tenant".equals(f.getContext())) {
                return singletonCollection(existingTypeSub);
            }
            return emptyCollection();
        });
        when(subscriptionAPI.subscribe(any())).thenThrow(new SDKException(500, "C8Y unavailable"));

        C8YAgent mockC8yAgent = mock(C8YAgent.class);
        when(serviceRegistry.getC8yAgent()).thenReturn(mockC8yAgent);
        doAnswer(inv -> {
            Consumer<ManagedObjectRepresentation> consumer = inv.getArgument(3);
            consumer.accept(morWithId("device-1"));
            return null;
        }).when(mockC8yAgent).forEachManagedObjectByType(eq("t1"), eq("myType"), any(), any());

        subscriptionManager.resyncTypeSubscription("t1", "myType");

        verify(mockC8yAgent, timeout(5000)).createLoggingEvent(
                contains("finished"),
                eq(LoggingEventType.BACKFILL_SUBSCRIPTION_EVENT_TYPE),
                any(), eq("t1"),
                argThat((Map<String, String> props) -> "0".equals(props.get("subscribed"))
                        && "1".equals(props.get("failed"))));
    }

    // -------------------------------------------------------------------------
    // M2: unsubscribe last device closes only device sockets (disconnectDeviceSubscribers)
    // -------------------------------------------------------------------------

    @Test
    void unsubscribeDeviceAndDisconnect_lastDevice_disconnectIsCalled() {
        // After unsubscribe, all subscription queries return empty → shouldDisconnect = true
        NotificationSubscriptionCollection empty3 = emptyCollection();
        when(subscriptionAPI.getSubscriptionsByFilter(any())).thenReturn(empty3);
        lenient().doNothing().when(subscriptionAPI).delete(any());

        ManagedObjectRepresentation mor = morWithId("device-1");
        subscriptionManager.unsubscribeDeviceAndDisconnect("t1", mor, Utils.STATIC_DEVICE_SUBSCRIPTION);

        verify(connectionManager, atLeastOnce()).disconnectDeviceSubscribers("t1");
        // the management client (type/group watcher) must survive
        verify(connectionManager, never()).disconnect("t1");
    }

    /**
     * A paged API whose offsets shift when an item is deleted (as on the platform): deleting while
     * the iterator advances would skip every other page, so some subscriptions would survive.
     */
    @Test
    void unsubscribeAllDevices_deletesEveryPageEvenThoughDeletionShiftsOffsets() {
        List<NotificationSubscriptionRepresentation> backing = new java.util.ArrayList<>();
        for (int i = 0; i < 7; i++) {
            backing.add(stubNsr("sub-" + i));
        }
        int pageSize = 2;
        // lazy iterator: every page is fetched when reached, from the CURRENT backing list
        Iterable<NotificationSubscriptionRepresentation> pagedView = () -> new java.util.Iterator<>() {
            int page = 0;
            List<NotificationSubscriptionRepresentation> current = java.util.Collections.emptyList();
            int idx = 0;

            private boolean fill() {
                while (idx >= current.size()) {
                    int from = page * pageSize;
                    if (from >= backing.size()) {
                        return false;
                    }
                    current = new java.util.ArrayList<>(backing.subList(from, Math.min(from + pageSize, backing.size())));
                    page++;
                    idx = 0;
                }
                return true;
            }

            @Override
            public boolean hasNext() {
                return fill();
            }

            @Override
            public NotificationSubscriptionRepresentation next() {
                fill();
                return current.get(idx++);
            }
        };
        PagedNotificationSubscriptionCollectionRepresentation paged =
                mock(PagedNotificationSubscriptionCollectionRepresentation.class);
        when(paged.allPages()).thenAnswer(inv -> pagedView);
        NotificationSubscriptionCollection col = mock(NotificationSubscriptionCollection.class);
        org.mockito.Mockito.lenient().when(col.get()).thenReturn(paged);
        org.mockito.Mockito.lenient().when(col.get(org.mockito.ArgumentMatchers.anyInt())).thenReturn(paged);
        when(subscriptionAPI.getSubscriptionsByFilter(any())).thenAnswer(inv -> {
            // the bucket filter is irrelevant for this test: static yields all, dynamic yields none
            return backing.isEmpty() ? emptyCollection() : col;
        });
        doAnswer(inv -> {
            backing.remove(inv.<NotificationSubscriptionRepresentation>getArgument(0));
            return null;
        }).when(subscriptionAPI).delete(any(NotificationSubscriptionRepresentation.class));

        subscriptionManager.unsubscribeAllDevices("t1");

        assertEquals(0, backing.size(), "subscriptions skipped by delete-while-paging: " + backing.size());
    }

    @Test
    @SuppressWarnings("unchecked")
    void unsubscribeDeviceAndDisconnect_staticRemoved_forgetsTheShadowedStaticSelection() throws Exception {
        NotificationSubscriptionCollection none = emptyCollection();
        when(subscriptionAPI.getSubscriptionsByFilter(any())).thenReturn(none);
        java.lang.reflect.Field f = SubscriptionManager.class.getDeclaredField("shadowedStatic");
        f.setAccessible(true);
        Set<String> shadowed = (Set<String>) f.get(subscriptionManager);
        shadowed.add("t1:device-1"); // a dynamic subscription had replaced the static one
        shadowed.add("t1:device-2");

        subscriptionManager.unsubscribeDeviceAndDisconnect("t1", morWithId("device-1"),
                Utils.STATIC_DEVICE_SUBSCRIPTION);

        // removing the dynamic subscription later must not bring the removed static one back
        assertEquals(Set.of("t1:device-2"), shadowed);
    }

    @Test
    void staticSelectionSkippedUnderDynamic_isRemembered_listedAsStatic_andForgottenWhenDropped() throws Exception {
        // a dynamic (and, for this crude mock, any) subscription exists for the device
        NotificationSubscriptionCollection covered = singletonCollection(stubNsr("dyn"));
        when(subscriptionAPI.getSubscriptionsByFilter(any())).thenReturn(covered);
        C8YAgent agent = mock(C8YAgent.class);
        when(serviceRegistry.getC8yAgent()).thenReturn(agent);
        ManagedObjectRepresentation mor = morWithId("device-1");
        mor.setName("Pump 1");
        mor.setType("cBy_Pump");
        when(agent.getManagedObjectForId("t1", "device-1", false)).thenReturn(mor);

        var skipped = subscriptionManager.subscribeDeviceAndConnect("t1", mor, API.ALL,
                Utils.STATIC_DEVICE_SUBSCRIPTION);

        assertEquals(null, skipped.get(5, TimeUnit.SECONDS), "skipped by deduplication");
        verify(subscriptionAPI, never()).subscribe(any());
        // the explicit selection is not lost: it is part of the static selection
        var held = subscriptionManager.shadowedStaticDevices("t1");
        assertEquals(1, held.size());
        assertEquals("device-1", held.get(0).getId());
        assertEquals("Pump 1", held.get(0).getName());
        assertEquals("cBy_Pump", held.get(0).getType());

        // ... and the user can remove it: the dynamic subscription (and push) stay untouched
        NotificationSubscriptionCollection none = emptyCollection();
        when(subscriptionAPI.getSubscriptionsByFilter(any())).thenReturn(none);
        subscriptionManager.unsubscribeDeviceAndDisconnect("t1", mor, Utils.STATIC_DEVICE_SUBSCRIPTION);

        assertEquals(0, subscriptionManager.shadowedStaticDevices("t1").size());
        verify(mqttPushManager, never()).deactivatePushConnectivityForDevice(any(), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void shadowedStaticDevices_dropsADeviceThatNoLongerExists() throws Exception {
        C8YAgent agent = mock(C8YAgent.class);
        when(serviceRegistry.getC8yAgent()).thenReturn(agent);
        when(agent.getManagedObjectForId("t1", "gone", false)).thenReturn(null);
        java.lang.reflect.Field f = SubscriptionManager.class.getDeclaredField("shadowedStatic");
        f.setAccessible(true);
        Set<String> shadowed = (Set<String>) f.get(subscriptionManager);
        shadowed.add("t1:gone");

        assertEquals(0, subscriptionManager.shadowedStaticDevices("t1").size());
        assertEquals(Set.of(), shadowed);
    }

    @Test
    void unsubscribeDeviceAndDisconnect_deleteFails_propagatesInsteadOfReportingSuccess() {
        when(subscriptionAPI.getSubscriptionsByFilter(any())).thenThrow(new SDKException(503, "unavailable"));

        assertThrows(RuntimeException.class, () -> subscriptionManager.unsubscribeDeviceAndDisconnect(
                "t1", morWithId("device-1"), Utils.STATIC_DEVICE_SUBSCRIPTION));
    }

    @Test
    void unsubscribeByDeviceGroup_deleteFails_propagatesInsteadOfReportingSuccess() {
        when(subscriptionAPI.getSubscriptionsByFilter(any())).thenThrow(new SDKException(503, "unavailable"));

        assertThrows(RuntimeException.class,
                () -> subscriptionManager.unsubscribeByDeviceGroup("t1", morWithId("group-1")));
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    // -------------------------------------------------------------------------
    // Processing key includes the subscription name: a request for a different bucket of
    // the same device must not be dropped while another bucket's request is in flight.
    // -------------------------------------------------------------------------

    @Test
    void subscribeDeviceAndConnect_differentBucketsSameDevice_neitherIsDropped() throws Exception {
        ManagedObjectRepresentation mor = morWithId("device-1");
        AtomicInteger subscribeCount = new AtomicInteger();
        CountDownLatch firstEntered = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        when(subscriptionAPI.subscribe(any())).thenAnswer(inv -> {
            // the first request stays in flight until the test has made the second one arrive
            firstEntered.countDown();
            releaseFirst.await(10, TimeUnit.SECONDS);
            subscribeCount.incrementAndGet();
            return stubNsr("device-1");
        });
        NotificationSubscriptionCollection empty = emptyCollection();
        lenient().when(subscriptionAPI.getSubscriptionsByFilter(any())).thenReturn(empty);

        Future<?> dynamicRequest = virtualThreadPool.submit(() -> subscriptionManager
                .subscribeDeviceAndConnect("t1", mor, API.ALL, Utils.DYNAMIC_DEVICE_SUBSCRIPTION)
                .get(10, TimeUnit.SECONDS));
        org.junit.jupiter.api.Assertions.assertTrue(firstEntered.await(5, TimeUnit.SECONDS), "first request must be in flight");

        java.util.concurrent.CompletableFuture<Object> explorer = new java.util.concurrent.CompletableFuture<>();
        Thread second = new Thread(() -> {
            try {
                explorer.complete(subscriptionManager
                        .subscribeDeviceAndConnect("t1", mor, API.ALL, Utils.EXPLORER_DEVICE_SUBSCRIPTION)
                        .get(10, TimeUnit.SECONDS));
            } catch (Exception e) {
                explorer.completeExceptionally(e);
            }
        });
        second.start();
        // The second request has arrived once it is either finished (dropped as a duplicate) or parked behind
        // / inside the first one's work.
        dynamic.mapper.util.TestWait.until(() -> explorer.isDone() || second.getState() == Thread.State.WAITING
                || second.getState() == Thread.State.TIMED_WAITING || second.getState() == Thread.State.BLOCKED,
                "second request arrived");
        releaseFirst.countDown();

        assertNotNull(dynamicRequest.get(10, TimeUnit.SECONDS));
        assertNotNull(explorer.get(10, TimeUnit.SECONDS), "explorer request was dropped as a duplicate");
        assertEquals(2, subscribeCount.get());
    }

    // -------------------------------------------------------------------------
    // Static subscription replaced by dynamic is restored when the dynamic one is removed
    // -------------------------------------------------------------------------

    @Test
    void unsubscribeDynamic_afterDedupReplacedStatic_restoresStatic() throws Exception {
        ManagedObjectRepresentation mor = morWithId("device-1");
        NotificationSubscriptionRepresentation staticNsr = stubNsrWithSource("s1", "device-1");
        NotificationSubscriptionCollection none = emptyCollection();
        NotificationSubscriptionCollection hasStatic = singletonCollection(staticNsr);
        // dedup: hasDynamic? no -> hasStatic? yes -> delete-static lookup; later: unsubscribe lookup,
        // then the restore's own dedup checks (no dynamic, no static)
        when(subscriptionAPI.getSubscriptionsByFilter(any()))
                .thenReturn(none, hasStatic, hasStatic, hasStatic, none);
        when(subscriptionAPI.subscribe(any())).thenReturn(stubNsr("n"));

        subscriptionManager.subscribeDeviceAndConnect("t1", mor, API.ALL, Utils.DYNAMIC_DEVICE_SUBSCRIPTION)
                .get(5, TimeUnit.SECONDS);
        subscriptionManager.unsubscribeDeviceAndDisconnect("t1", mor, Utils.DYNAMIC_DEVICE_SUBSCRIPTION);

        var captor = org.mockito.ArgumentCaptor.forClass(NotificationSubscriptionRepresentation.class);
        verify(subscriptionAPI, timeout(3000).times(2)).subscribe(captor.capture());
        assertEquals(Utils.DYNAMIC_DEVICE_SUBSCRIPTION, captor.getAllValues().get(0).getSubscription());
        assertEquals(Utils.STATIC_DEVICE_SUBSCRIPTION, captor.getAllValues().get(1).getSubscription());
        // restoring means device sockets must stay up
        verify(connectionManager, never()).disconnectDeviceSubscribers(anyString());
    }

    @Test
    void unsubscribeDynamic_withoutShadowedStatic_doesNotCreateStatic() throws Exception {
        ManagedObjectRepresentation mor = morWithId("device-1");
        NotificationSubscriptionCollection none = emptyCollection();
        when(subscriptionAPI.getSubscriptionsByFilter(any())).thenReturn(none);

        subscriptionManager.unsubscribeDeviceAndDisconnect("t1", mor, Utils.DYNAMIC_DEVICE_SUBSCRIPTION);

        verify(subscriptionAPI, never()).subscribe(any());
    }

    // -------------------------------------------------------------------------
    // Removing a type unsubscribes its devices, except those still covered by a group
    // -------------------------------------------------------------------------

    @Test
    void updateSubscriptionByType_removedType_prunesItsDevicesExceptGroupCovered() {
        NotificationSubscriptionRepresentation existing = stubNsr("existing");
        existing.setContext("tenant");
        NotificationSubscriptionFilterRepresentation filter = new NotificationSubscriptionFilterRepresentation();
        filter.setTypeFilter("'OldType' or 'KeepType'");
        existing.setSubscriptionFilter(filter);
        NotificationSubscriptionCollection existingCol = singletonCollection(existing);
        when(subscriptionAPI.getSubscriptionsByFilter(any())).thenReturn(existingCol);
        // after the swap the live filter only holds the kept type (the prune re-reads it)
        when(subscriptionAPI.subscribe(any())).thenAnswer(inv -> {
            filter.setTypeFilter("'KeepType'");
            return stubNsr("new");
        });

        C8YAgent agent = mock(C8YAgent.class);
        when(serviceRegistry.getC8yAgent()).thenReturn(agent);

        dynamic.mapper.model.device.Device group = new dynamic.mapper.model.device.Device();
        group.setId("g1");
        dynamic.mapper.model.device.Device covered = new dynamic.mapper.model.device.Device();
        covered.setId("covered");
        when(queryService.getSubscriptionsByDeviceGroup("t1")).thenReturn(
                dynamic.mapper.notification.NotificationSubscriptionResponse.builder()
                        .devices(List.of(group)).build());
        when(agent.getManagedObjectForId("t1", "g1", false)).thenReturn(morWithId("g1"));
        when(deviceDiscoveryService.findAllRelatedDevicesByMO(eq("t1"), any(), any(), eq(false)))
                .thenReturn(List.of(covered));
        doAnswer(inv -> {
            Consumer<ManagedObjectRepresentation> c = inv.getArgument(3);
            c.accept(morWithId("pruned"));
            c.accept(morWithId("covered"));
            return null;
        }).when(agent).forEachManagedObjectByType(eq("t1"), eq("OldType"), eq(false), any());

        subscriptionManager.updateSubscriptionByType("t1", List.of("KeepType"));

        verify(mqttPushManager, timeout(3000)).deactivatePushConnectivityForDevice(eq("t1"),
                org.mockito.ArgumentMatchers.argThat(m -> "pruned".equals(m.getId().getValue())));
        verify(mqttPushManager, after(300).never()).deactivatePushConnectivityForDevice(eq("t1"),
                org.mockito.ArgumentMatchers.argThat(m -> "covered".equals(m.getId().getValue())));
    }

    @Test
    void updateSubscriptionByType_removedTypeAddedBackDuringPrune_isNotPruned() {
        NotificationSubscriptionRepresentation existing = stubNsr("existing");
        existing.setContext("tenant");
        NotificationSubscriptionFilterRepresentation filter = new NotificationSubscriptionFilterRepresentation();
        filter.setTypeFilter("'OldType' or 'KeepType'");
        existing.setSubscriptionFilter(filter);
        NotificationSubscriptionCollection existingCol = singletonCollection(existing);
        when(subscriptionAPI.getSubscriptionsByFilter(any())).thenReturn(existingCol);
        when(subscriptionAPI.subscribe(any())).thenReturn(stubNsr("new"));

        C8YAgent agent = mock(C8YAgent.class);
        when(serviceRegistry.getC8yAgent()).thenReturn(agent);
        when(queryService.getSubscriptionsByDeviceGroup("t1")).thenReturn(
                dynamic.mapper.notification.NotificationSubscriptionResponse.builder()
                        .devices(List.of()).build());
        // the live filter still holds OldType when the prune looks (it was added back meanwhile)
        doAnswer(inv -> {
            Consumer<ManagedObjectRepresentation> c = inv.getArgument(3);
            c.accept(morWithId("wanted-again"));
            return null;
        }).when(agent).forEachManagedObjectByType(eq("t1"), eq("OldType"), eq(false), any());

        subscriptionManager.updateSubscriptionByType("t1", List.of("KeepType"));

        verify(mqttPushManager, after(500).never()).deactivatePushConnectivityForDevice(eq("t1"), any());
    }

    private ManagedObjectRepresentation morWithId(String id) {
        ManagedObjectRepresentation mor = new ManagedObjectRepresentation();
        mor.setId(GId.asGId(id));
        return mor;
    }

    private NotificationSubscriptionRepresentation stubNsr(String id) {
        NotificationSubscriptionRepresentation nsr = new NotificationSubscriptionRepresentation();
        nsr.setId(GId.asGId(id));
        return nsr;
    }

    private NotificationSubscriptionRepresentation stubNsrWithSource(String id, String sourceDeviceId) {
        NotificationSubscriptionRepresentation nsr = stubNsr(id);
        nsr.setSource(morWithId(sourceDeviceId));
        return nsr;
    }

    private NotificationSubscriptionCollection multiCollection(NotificationSubscriptionRepresentation... nsrs) {
        PagedNotificationSubscriptionCollectionRepresentation paged =
                mock(PagedNotificationSubscriptionCollectionRepresentation.class);
        when(paged.allPages()).thenReturn(List.of(nsrs));
        NotificationSubscriptionCollection col = mock(NotificationSubscriptionCollection.class);
        org.mockito.Mockito.lenient().when(col.get()).thenReturn(paged);
        org.mockito.Mockito.lenient().when(col.get(org.mockito.ArgumentMatchers.anyInt())).thenReturn(paged);
        return col;
    }

    private NotificationSubscriptionCollection emptyCollection() {
        PagedNotificationSubscriptionCollectionRepresentation paged =
                mock(PagedNotificationSubscriptionCollectionRepresentation.class);
        when(paged.allPages()).thenReturn(List.of());
        NotificationSubscriptionCollection col = mock(NotificationSubscriptionCollection.class);
        org.mockito.Mockito.lenient().when(col.get()).thenReturn(paged);
        org.mockito.Mockito.lenient().when(col.get(org.mockito.ArgumentMatchers.anyInt())).thenReturn(paged);
        return col;
    }

    private NotificationSubscriptionCollection singletonCollection(NotificationSubscriptionRepresentation nsr) {
        PagedNotificationSubscriptionCollectionRepresentation paged =
                mock(PagedNotificationSubscriptionCollectionRepresentation.class);
        when(paged.allPages()).thenReturn(List.of(nsr));
        NotificationSubscriptionCollection col = mock(NotificationSubscriptionCollection.class);
        org.mockito.Mockito.lenient().when(col.get()).thenReturn(paged);
        org.mockito.Mockito.lenient().when(col.get(org.mockito.ArgumentMatchers.anyInt())).thenReturn(paged);
        return col;
    }

    @Test
    @SuppressWarnings("unchecked")
    void removeTenantDropsOnlyThatTenantsBookkeeping() throws Exception {
        for (String name : List.of("shadowedStatic", "resyncsInFlight", "processingDevices")) {
            Field f = SubscriptionManager.class.getDeclaredField(name);
            f.setAccessible(true);
            Set<String> set = (Set<String>) f.get(subscriptionManager);
            set.add("t1:x");
            set.add("t2:x");

            subscriptionManager.removeTenant("t1");

            assertEquals(Set.of("t2:x"), set, name);
        }
    }
}
