/*
 * Copyright (c) 2022-2026 Cumulocity GmbH.
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package dynamic.mapper.notification.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.cumulocity.microservice.subscription.service.MicroserviceSubscriptionsService;
import com.cumulocity.model.idtype.GId;
import com.cumulocity.rest.representation.inventory.ManagedObjectReferenceCollectionRepresentation;
import com.cumulocity.rest.representation.inventory.ManagedObjectReferenceRepresentation;
import com.cumulocity.rest.representation.inventory.ManagedObjectRepresentation;
import com.cumulocity.rest.representation.reliable.notification.NotificationSubscriptionFilterRepresentation;
import com.cumulocity.rest.representation.reliable.notification.NotificationSubscriptionRepresentation;
import com.cumulocity.sdk.client.QueryParam;
import com.cumulocity.sdk.client.messaging.notifications.NotificationSubscriptionApi;
import com.cumulocity.sdk.client.messaging.notifications.NotificationSubscriptionCollection;
import com.cumulocity.sdk.client.messaging.notifications.NotificationSubscriptionFilter;
import com.cumulocity.sdk.client.messaging.notifications.PagedNotificationSubscriptionCollectionRepresentation;

import dynamic.mapper.core.C8YAgent;
import dynamic.mapper.core.ServiceRegistry;
import dynamic.mapper.model.API;
import dynamic.mapper.model.device.Device;
import dynamic.mapper.notification.NotificationSubscriptionResponse;
import dynamic.mapper.notification.Utils;

/**
 * Searching, sorting and paging of subscribed devices, the subscription lookups, and how a subscription
 * becomes a listed device in {@link SubscriptionQueryService}. Complements {@link SubscriptionQueryServiceTest}.
 */
@ExtendWith(MockitoExtension.class)
class SubscriptionQueryServiceBehaviorTest {

    private static final String TENANT = "t1";

    @Mock private NotificationSubscriptionApi subscriptionAPI;
    @Mock private MicroserviceSubscriptionsService subscriptionsService;
    @Mock private ServiceRegistry serviceRegistry;
    @Mock private ExecutorService virtualThreadPool;
    @Mock private C8YAgent c8yAgent;
    @Mock private NotificationSubscriptionCollection collection;
    @Mock private PagedNotificationSubscriptionCollectionRepresentation page;

    private SubscriptionQueryService service;

    @BeforeEach
    void setUp() {
        service = new SubscriptionQueryService(subscriptionAPI, subscriptionsService, serviceRegistry,
                virtualThreadPool);
        lenient().doAnswer(inv -> {
            Runnable r = inv.getArgument(1);
            r.run();
            return null;
        }).when(subscriptionsService).runForTenant(eq(TENANT), any(Runnable.class));
        lenient().doAnswer(inv -> {
            Callable<?> c = inv.getArgument(1);
            return c.call();
        }).when(subscriptionsService).callForTenant(eq(TENANT), any(Callable.class));
        lenient().doAnswer(inv -> {
            Callable<?> c = inv.getArgument(0);
            try {
                return CompletableFuture.completedFuture(c.call());
            } catch (Exception e) {
                return CompletableFuture.failedFuture(e);
            }
        }).when(virtualThreadPool).submit(any(Callable.class));
        lenient().when(subscriptionAPI.getSubscriptionsByFilter(any(NotificationSubscriptionFilter.class)))
                .thenReturn(collection);
        lenient().when(collection.get(anyInt())).thenReturn(page);
        lenient().when(serviceRegistry.getC8yAgent()).thenReturn(c8yAgent);
    }

    private NotificationSubscriptionRepresentation subscription(String subId, String deviceId) {
        NotificationSubscriptionRepresentation nsr = new NotificationSubscriptionRepresentation();
        nsr.setId(GId.asGId(subId));
        nsr.setContext("mo");
        nsr.setSubscription(Utils.STATIC_DEVICE_SUBSCRIPTION);
        ManagedObjectRepresentation source = new ManagedObjectRepresentation();
        source.setId(GId.asGId(deviceId));
        nsr.setSource(source);
        return nsr;
    }

    /** Registers a device in the inventory stub; returns its subscription. */
    private NotificationSubscriptionRepresentation device(String id, String name, String type, String... groups) {
        ManagedObjectRepresentation mor = new ManagedObjectRepresentation();
        mor.setId(GId.asGId(id));
        mor.setName(name);
        mor.setType(type);
        if (groups.length > 0) {
            List<ManagedObjectReferenceRepresentation> refs = new ArrayList<>();
            for (String g : groups) {
                ManagedObjectRepresentation parent = new ManagedObjectRepresentation();
                parent.setId(GId.asGId("g-" + g));
                parent.setName(g);
                ManagedObjectReferenceRepresentation ref = new ManagedObjectReferenceRepresentation();
                ref.setManagedObject(parent);
                refs.add(ref);
            }
            ManagedObjectReferenceCollectionRepresentation col =
                    new ManagedObjectReferenceCollectionRepresentation();
            col.setReferences(refs);
            mor.setAssetParents(col);
        }
        when(c8yAgent.getManagedObjectForId(TENANT, id, false, true)).thenReturn(mor);
        return subscription("sub-" + id, id);
    }

    private void serve(NotificationSubscriptionRepresentation... subs) {
        when(page.allPages()).thenReturn(List.of(subs));
    }

    private List<String> ids(NotificationSubscriptionResponse r) {
        return r.getDevices().stream().map(Device::getId).toList();
    }

    // ---- search ----

    @Test
    void search_isACaseInsensitiveSubstringOverIdNameTypeAndGroup() {
        serve(device("101", "Multi Robot-001", "robot_type"), device("102", "Pump", "pump_type", "Plant A"),
                device("103", "Valve", "valve_type"));

        assertEquals(List.of("101"), ids(service.getSubscriptionsDevices(TENANT, null, null, 1, 30, false, "ROBOT")));
        assertEquals(List.of("102"), ids(service.getSubscriptionsDevices(TENANT, null, null, 1, 30, false, "plant")));
        assertEquals(List.of("103"), ids(service.getSubscriptionsDevices(TENANT, null, null, 1, 30, false, "valve_ty")));
        assertEquals(List.of("102"), ids(service.getSubscriptionsDevices(TENANT, null, null, 1, 30, false, "102")));
    }

    @Test
    void search_withoutWildcards_treatsRegexCharactersLiterally() {
        serve(device("1", "a.b", "t"), device("2", "axb", "t"));

        assertEquals(List.of("1"), ids(service.getSubscriptionsDevices(TENANT, null, null, 1, 30, false, "a.b")));
    }

    @Test
    void search_starAndQuestionMarkAreGlobWildcards_otherCharactersStayLiteral() {
        serve(device("1", "Robot-001", "t"), device("2", "Robot-0A1", "t"), device("3", "Rob.t-001", "t"));

        assertEquals(List.of("1", "2"), ids(service.getSubscriptionsDevices(TENANT, null, null, 1, 30, false, "robot-0?1")));
        assertEquals(List.of("1", "2", "3"), ids(service.getSubscriptionsDevices(TENANT, null, null, 1, 30, false, "r*-0*1")));
        assertEquals(List.of("3"), ids(service.getSubscriptionsDevices(TENANT, null, null, 1, 30, false, "rob.t*")));
    }

    @Test
    void search_pagesTheFilteredResult() {
        serve(device("1", "pump-1", "t"), device("2", "pump-2", "t"), device("3", "pump-3", "t"),
                device("4", "valve", "t"));

        NotificationSubscriptionResponse second = service.getSubscriptionsDevices(TENANT, null, null, 2, 2, false, "pump");
        NotificationSubscriptionResponse first = service.getSubscriptionsDevices(TENANT, null, null, 1, 2, false, "pump");
        NotificationSubscriptionResponse beyond = service.getSubscriptionsDevices(TENANT, null, null, 9, 2, false, "pump");

        assertEquals(List.of("3"), ids(second));
        assertFalse(second.getPaging().isHasNext());
        assertEquals(List.of("1", "2"), ids(first));
        assertTrue(first.getPaging().isHasNext());
        assertEquals(3L, first.getPaging().getTotalElements());
        assertEquals(2, first.getPaging().getTotalPages());
        assertEquals(List.of(), ids(beyond));
        assertFalse(beyond.getPaging().isHasNext());
    }

    @Test
    void search_nonPositivePageSizeFallsBackToThirty() {
        serve(device("1", "pump", "t"));

        NotificationSubscriptionResponse r = service.getSubscriptionsDevices(TENANT, null, null, 0, 0, false, "pump");

        assertEquals(30, r.getPaging().getPageSize());
        assertEquals(1, r.getPaging().getCurrentPage());
    }

    @Test
    void search_readFailure_propagates() {
        when(page.allPages()).thenThrow(new RuntimeException("503"));

        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> service.getSubscriptionsDevices(TENANT, null, null, 1, 30, false, "x"));

        assertTrue(e.getMessage().startsWith("Failed searching device subscriptions"));
    }

    // ---- sort ----

    @Test
    void sortByName_isCaseInsensitiveAndNullsGoLast_descendingReversesIt() {
        serve(device("1", "beta", "t"), device("2", "Alpha", "t"), device("3", null, "t"), device("4", "gamma", "t"));

        assertEquals(List.of("2", "1", "4", "3"),
                ids(service.getSubscriptionsDevices(TENANT, null, null, 1, 30, false, null, "name", "asc")));
        assertEquals(List.of("3", "4", "1", "2"),
                ids(service.getSubscriptionsDevices(TENANT, null, null, 1, 30, false, null, "name", "DESC")));
    }

    @Test
    void sortById_comparesNumericIdsNumerically() {
        serve(device("100", "a", "t"), device("9", "b", "t"), device("20", "c", "t"));

        assertEquals(List.of("9", "20", "100"),
                ids(service.getSubscriptionsDevices(TENANT, null, null, 1, 30, false, null, "id", "asc")));
    }

    @Test
    void sortByTypeAndGroups_useTheTypeAndTheJoinedGroupNames() {
        serve(device("1", "a", "zeta", "Plant B"), device("2", "b", "Alpha", "Plant A", "Z"),
                device("3", "c", "mid"));

        assertEquals(List.of("2", "3", "1"),
                ids(service.getSubscriptionsDevices(TENANT, null, null, 1, 30, false, null, "type", "asc")));
        assertEquals(List.of("2", "1", "3"),
                ids(service.getSubscriptionsDevices(TENANT, null, null, 1, 30, false, null, "groups", "asc")));
    }

    @Test
    void sortTiesKeepAStableOrderByIdSoPagesDoNotShuffle() {
        serve(device("30", "same", "t"), device("10", "same", "t"), device("20", "same", "t"));

        assertEquals(List.of("10", "20", "30"),
                ids(service.getSubscriptionsDevices(TENANT, null, null, 1, 30, false, null, "name", "asc")));
    }

    @Test
    void searchTogetherWithSort_filtersFirstThenOrders() {
        serve(device("1", "pump-b", "t"), device("2", "valve", "t"), device("3", "pump-a", "t"));

        assertEquals(List.of("3", "1"),
                ids(service.getSubscriptionsDevices(TENANT, null, null, 1, 30, false, "pump", "name", "asc")));
    }

    @Test
    void unknownSortColumn_usesTheServerSidePagedRead() {
        when(collection.get(anyInt(), any(QueryParam[].class))).thenReturn(page);
        when(page.getSubscriptions()).thenReturn(List.of());
        when(page.getPageStatistics()).thenReturn(null);

        NotificationSubscriptionResponse r = service.getSubscriptionsDevices(TENANT, null, null, 3, 10, true, "  ",
                "bogus", "asc");

        assertEquals(3, r.getPaging().getCurrentPage());
        verify(collection).get(eq(10), any(QueryParam[].class));
    }

    // ---- listing a subscription as a device ----

    @Test
    void aSubscriptionWithoutASource_isSkipped() {
        NotificationSubscriptionRepresentation broken = new NotificationSubscriptionRepresentation();
        broken.setId(GId.asGId("s"));
        NotificationSubscriptionRepresentation noSourceId = subscription("s2", "x");
        noSourceId.getSource().setId(null);
        serve(broken, noSourceId, device("5", "ok", "t"));

        assertEquals(List.of("5"), ids(service.getSubscriptionsDevices(TENANT, null, null)));
    }

    @Test
    void aFailingInventoryLookup_stillListsTheDeviceByIdOnly() {
        when(c8yAgent.getManagedObjectForId(TENANT, "7", false, true)).thenThrow(new RuntimeException("timeout"));
        serve(subscription("sub-7", "7"));

        NotificationSubscriptionResponse r = service.getSubscriptionsDevices(TENANT, null, null);

        assertEquals(List.of("7"), ids(r));
        assertNull(r.getDevices().get(0).getName());
    }

    @Test
    void theFirstSubscriptionFilterDecidesApiAndSubscriptionName() {
        NotificationSubscriptionRepresentation nsr = device("8", "d", "t");
        NotificationSubscriptionFilterRepresentation filter = new NotificationSubscriptionFilterRepresentation();
        filter.setApis(List.of("measurements"));
        nsr.setSubscriptionFilter(filter);
        NotificationSubscriptionRepresentation badApi = device("9", "d2", "t");
        NotificationSubscriptionFilterRepresentation badFilter = new NotificationSubscriptionFilterRepresentation();
        badFilter.setApis(List.of("not-an-api"));
        badApi.setSubscriptionFilter(badFilter);
        serve(nsr, badApi);

        NotificationSubscriptionResponse r = service.getSubscriptionsDevices(TENANT, null, null);

        assertEquals(List.of("8", "9"), ids(r));
        assertEquals(API.MEASUREMENT, r.getApi());
        assertEquals(Utils.STATIC_DEVICE_SUBSCRIPTION, r.getSubscriptionName());
    }

    @Test
    void groupSubscriptions_withNullTenant_areRejected() {
        assertThrows(IllegalArgumentException.class, () -> service.getSubscriptionsByDeviceGroup(null));
        assertThrows(IllegalArgumentException.class, () -> service.getSubscriptionsByDeviceType(null));
    }

    @Test
    void groupSubscriptions_listTheSubscribedGroupsAndPropagateReadFailures() {
        serve(device("50", "Plant A", "c8y_DeviceGroup"));

        assertEquals(List.of("50"), ids(service.getSubscriptionsByDeviceGroup(TENANT)));

        when(page.allPages()).thenThrow(new RuntimeException("503"));
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> service.getSubscriptionsByDeviceGroup(TENANT));
        assertTrue(e.getMessage().startsWith("Failed reading group subscriptions"));
    }

    // ---- subscription lookups ----

    @Test
    void getNotificationSubscriptionForDevices_returnsAllMatchingSubscriptions() throws Exception {
        NotificationSubscriptionRepresentation a = subscription("a", "1");
        NotificationSubscriptionRepresentation b = subscription("b", "2");
        serve(a, b);

        assertEquals(List.of(a, b), service.getNotificationSubscriptionForDevices(TENANT, "1", null).get());
        assertEquals(List.of(a, b), service.getNotificationSubscriptionForDeviceGroup(TENANT, null, "G").get());
    }

    @Test
    void getNotificationSubscriptionLookups_failureSurfacesThroughTheFuture() {
        when(page.allPages()).thenThrow(new RuntimeException("503"));

        ExecutionException e1 = assertThrows(ExecutionException.class,
                () -> service.getNotificationSubscriptionForDevices(TENANT, null, null).get());
        ExecutionException e2 = assertThrows(ExecutionException.class,
                () -> service.getNotificationSubscriptionForDeviceGroup(TENANT, null, null).get());
        ExecutionException e3 = assertThrows(ExecutionException.class,
                () -> service.getNotificationSubscriptionForDeviceType(TENANT).get());

        assertTrue(e1.getCause().getMessage().startsWith("Failed to retrieve device subscriptions"));
        assertTrue(e2.getCause().getMessage().startsWith("Failed to retrieve management subscriptions"));
        assertTrue(e3.getCause().getMessage().startsWith("Failed to retrieve type subscriptions"));
    }

    @Test
    void getNotificationSubscriptionForDeviceType_returnsTheFirstOrNull() throws Exception {
        NotificationSubscriptionRepresentation first = subscription("t1", "x");
        when(page.allPages()).thenReturn(List.of(first, subscription("t2", "y")), List.of());

        assertSame(first, service.getNotificationSubscriptionForDeviceType(TENANT).get());
        assertNull(service.getNotificationSubscriptionForDeviceType(TENANT).get());
    }

    // ---- type subscription ----

    private NotificationSubscriptionRepresentation typeSubscription(String typeFilter) {
        NotificationSubscriptionRepresentation nsr = subscription("type-sub", "tenant-src");
        nsr.setSubscription(Utils.MANAGEMENT_SUBSCRIPTION);
        NotificationSubscriptionFilterRepresentation f = new NotificationSubscriptionFilterRepresentation();
        f.setTypeFilter(typeFilter);
        nsr.setSubscriptionFilter(f);
        return nsr;
    }

    @Test
    void getSubscriptionsByDeviceType_parsesTheConfiguredTypes() {
        when(page.allPages()).thenReturn(List.of(typeSubscription("'pump' or 'valve'")));

        NotificationSubscriptionResponse r = service.getSubscriptionsByDeviceType(TENANT);

        assertEquals(Set.of("pump", "valve"), Set.copyOf(r.getTypes()));
        assertEquals(NotificationSubscriptionResponse.SubscriptionStatus.ACTIVE, r.getStatus());
        assertEquals("type-sub", r.getSubscriptionId());
        assertEquals(Utils.MANAGEMENT_SUBSCRIPTION, r.getSubscriptionName());
    }

    @Test
    void getSubscriptionsByDeviceType_withoutSubscriptionOrFilter_isInactiveWithNoTypes() {
        when(page.allPages()).thenReturn(List.of(), List.of(subscription("no-filter", "x")));

        NotificationSubscriptionResponse none = service.getSubscriptionsByDeviceType(TENANT);
        NotificationSubscriptionResponse noFilter = service.getSubscriptionsByDeviceType(TENANT);

        assertEquals(NotificationSubscriptionResponse.SubscriptionStatus.INACTIVE, none.getStatus());
        assertEquals(List.of(), none.getTypes());
        assertEquals(NotificationSubscriptionResponse.SubscriptionStatus.INACTIVE, noFilter.getStatus());
    }

    @Test
    void getSubscriptionsByDeviceType_readFailure_propagatesInsteadOfClearingTheSelection() {
        when(page.allPages()).thenThrow(new RuntimeException("503"));

        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> service.getSubscriptionsByDeviceType(TENANT));

        assertTrue(e.getMessage().startsWith("Failed to read type subscriptions"));
    }
}
