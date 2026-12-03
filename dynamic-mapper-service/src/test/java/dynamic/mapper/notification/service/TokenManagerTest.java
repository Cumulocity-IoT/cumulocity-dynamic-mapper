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
import com.cumulocity.sdk.client.messaging.notifications.Token;
import com.cumulocity.sdk.client.messaging.notifications.TokenApi;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.lang.reflect.Field;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
@ExtendWith(MockitoExtension.class)
class TokenManagerTest {

    @Mock
    private TokenApi tokenApi;
    @Mock
    private MicroserviceSubscriptionsService subscriptionsService;

    private TokenManager tokenManager;

    @BeforeEach
    void setUp() {
        tokenManager = new TokenManager(tokenApi, subscriptionsService);
    }

    @Test
    void removeTenant_dropsAllTokenReferencesOfThatTenantOnly() {
        tokenManager.storeDeviceToken("t1", "conn", "d");
        tokenManager.storeManagementToken("t1", "m");
        tokenManager.storeCacheInventoryToken("t1", "c");
        tokenManager.storeManagementToken("t2", "m2");

        tokenManager.removeTenant("t1");

        assertNull(tokenManager.getDeviceToken("t1", "conn"));
        assertNull(tokenManager.getManagementToken("t1"));
        assertNull(tokenManager.getCacheInventoryToken("t1"));
        assertEquals("m2", tokenManager.getManagementToken("t2"));
        verifyNoInteractions(tokenApi); // reference removal only, no platform call for an unsubscribed tenant
    }

    @AfterEach
    void tearDown() {
        tokenManager.cleanup();
    }

    // startTokenRefreshScheduler is synchronized, so concurrent calls share one scheduler
    // -------------------------------------------------------------------------

    /**
     * 10 threads calling startTokenRefreshScheduler() at once must leave exactly one
     * ScheduledExecutorService behind. Counts only the "token-refresh" threads this test caused
     * (before/after delta), so a scheduler started by another test class in the same JVM cannot
     * change the result, and no sleep is needed: a scheduled executor starts its worker thread
     * inside scheduleAtFixedRate, before startTokenRefreshScheduler returns.
     */
    @Test
    void startTokenRefreshScheduler_concurrentInvocations_createsSingleScheduler() throws Exception {
        java.util.Set<Thread> before = tokenRefreshThreads();
        int threadCount = 10;
        CyclicBarrier barrier = new CyclicBarrier(threadCount);
        ExecutorService pool = Executors.newFixedThreadPool(threadCount);
        java.util.List<java.util.concurrent.Future<?>> calls = new java.util.ArrayList<>();

        for (int i = 0; i < threadCount; i++) {
            calls.add(pool.submit(() -> {
                barrier.await();
                tokenManager.startTokenRefreshScheduler("t1");
                return null;
            }));
        }
        for (java.util.concurrent.Future<?> call : calls) {
            call.get(5, TimeUnit.SECONDS); // surfaces a failure in any caller instead of swallowing it
        }
        pool.shutdown();

        java.util.Set<Thread> created = tokenRefreshThreads();
        created.removeAll(before);
        assertEquals(1, created.size(),
                "concurrent starts must share one scheduler, but created " + created.size() + " 'token-refresh' threads");
    }

    private static java.util.Set<Thread> tokenRefreshThreads() {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(t -> t.getName().equals("token-refresh") && t.isAlive())
                .collect(java.util.stream.Collectors.toCollection(java.util.HashSet::new));
    }

    // -------------------------------------------------------------------------
    // H7: refreshTokens() never refreshes management or cacheInventory tokens
    // -------------------------------------------------------------------------

    /**
     * H7 fixed: refreshTokens() now refreshes all three token maps
     * (deviceTokens, managementTokens, cacheInventoryTokens).
     */
    @Test
    @SuppressWarnings("unchecked")
    void refreshTokens_refreshesAllTokenMaps() throws Exception {
        // Store tokens in all three maps
        tokenManager.storeManagementToken("t1", "mgmt-original");
        tokenManager.storeCacheInventoryToken("t1", "cache-original");
        tokenManager.storeDeviceToken("t1", "connector-1", "device-original");

        // runForEachTenant runs the lambda inline for "t1"
        doAnswer(inv -> {
            inv.getArgument(0, Runnable.class).run();
            return null;
        }).when(subscriptionsService).runForEachTenant(any());
        when(subscriptionsService.getTenant()).thenReturn("t1");

        // tokenApi.refresh returns a new token (same value for simplicity)
        Token refreshedToken = mock(Token.class);
        when(refreshedToken.getTokenString()).thenReturn("refreshed");
        when(tokenApi.refresh(any(Token.class))).thenReturn(refreshedToken);

        tokenManager.refreshTokens();

        // All three tokens were refreshed — 3 calls total
        verify(tokenApi, times(3)).refresh(any(Token.class));

        // Management token was refreshed
        Field managementTokensField = TokenManager.class.getDeclaredField("managementTokens");
        managementTokensField.setAccessible(true);
        Map<String, String> managementTokens = (Map<String, String>) managementTokensField.get(tokenManager);
        assertEquals("refreshed", managementTokens.get("t1"),
                "H7 fixed: management token should have been refreshed");

        // Cache inventory token was refreshed
        Field cacheTokensField = TokenManager.class.getDeclaredField("cacheInventoryTokens");
        cacheTokensField.setAccessible(true);
        Map<String, String> cacheTokens = (Map<String, String>) cacheTokensField.get(tokenManager);
        assertEquals("refreshed", cacheTokens.get("t1"),
                "H7 fixed: cacheInventory token should have been refreshed");
    }

    // -------------------------------------------------------------------------
    // Basic store / retrieve / remove
    // -------------------------------------------------------------------------

    @Test
    void storeAndRetrieveDeviceToken() throws Exception {
        tokenManager.storeDeviceToken("t1", "c1", "tok-123");

        Field field = TokenManager.class.getDeclaredField("deviceTokens");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, Map<String, String>> deviceTokens = (Map<String, Map<String, String>>) field.get(tokenManager);

        assertEquals("tok-123", deviceTokens.get("t1").get("c1"));
    }

    @Test
    void storeAndRetrieveManagementToken() throws Exception {
        tokenManager.storeManagementToken("t1", "mgmt-tok");

        Field field = TokenManager.class.getDeclaredField("managementTokens");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, String> map = (Map<String, String>) field.get(tokenManager);

        assertEquals("mgmt-tok", map.get("t1"));
    }

    @Test
    void storeAndRetrieveCacheInventoryToken() throws Exception {
        tokenManager.storeCacheInventoryToken("t1", "cache-tok");

        Field field = TokenManager.class.getDeclaredField("cacheInventoryTokens");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, String> map = (Map<String, String>) field.get(tokenManager);

        assertEquals("cache-tok", map.get("t1"));
    }

    // -------------------------------------------------------------------------
    // 401 WebSocket reconnect-loop fix (commit 764bee9c): NotificationConnectionManager's
    // createManagementConnection/createCacheInventoryConnection prefer a stored (refreshed)
    // token on reconnect, and clear + re-mint one if it turns out to be stale. These getX/storeX
    // getter/setter contracts are the piece of that fix testable without a live WebSocket — see
    // resources/script/backend/TEST-SETUP-C8Y-UNAVAILABLE.md (Path C) for the full picture,
    // including why the connect()-level fallback itself is verified functionally instead.
    // -------------------------------------------------------------------------

    @Test
    void getManagementToken_returnsStoredToken() {
        tokenManager.storeManagementToken("t1", "mgmt-tok");

        assertEquals("mgmt-tok", tokenManager.getManagementToken("t1"));
    }

    @Test
    void getManagementToken_noneStored_returnsNull() {
        assertNull(tokenManager.getManagementToken("t1"));
    }

    @Test
    void storeManagementToken_withNull_removesStoredToken() {
        tokenManager.storeManagementToken("t1", "mgmt-tok");
        assertNotNull(tokenManager.getManagementToken("t1"));

        // This is exactly what createManagementConnection does when a stored token fails to
        // connect, before minting and storing a fresh one.
        tokenManager.storeManagementToken("t1", null);

        assertNull(tokenManager.getManagementToken("t1"),
                "storing null must clear the stale token so a fresh one is minted on the next call");
    }

    @Test
    void getCacheInventoryToken_returnsStoredToken() {
        tokenManager.storeCacheInventoryToken("t1", "cache-tok");

        assertEquals("cache-tok", tokenManager.getCacheInventoryToken("t1"));
    }

    @Test
    void getCacheInventoryToken_noneStored_returnsNull() {
        assertNull(tokenManager.getCacheInventoryToken("t1"));
    }

    @Test
    void storeCacheInventoryToken_withNull_removesStoredToken() {
        tokenManager.storeCacheInventoryToken("t1", "cache-tok");
        assertNotNull(tokenManager.getCacheInventoryToken("t1"));

        tokenManager.storeCacheInventoryToken("t1", null);

        assertNull(tokenManager.getCacheInventoryToken("t1"),
                "storing null must clear the stale token so a fresh one is minted on the next call");
    }

    @Test
    void getDeviceToken_returnsStoredToken() {
        tokenManager.storeDeviceToken("t1", "connector-1", "device-tok");

        assertEquals("device-tok", tokenManager.getDeviceToken("t1", "connector-1"));
    }

    @Test
    void getDeviceToken_noneStored_returnsNull() {
        assertNull(tokenManager.getDeviceToken("t1", "connector-1"));
    }

    @Test
    void getDeviceToken_nullTenantOrConnector_returnsNull() {
        tokenManager.storeDeviceToken("t1", "connector-1", "device-tok");

        assertNull(tokenManager.getDeviceToken(null, "connector-1"));
        assertNull(tokenManager.getDeviceToken("t1", null));
    }

    @Test
    void storeDeviceToken_withNull_removesOnlyThatConnectorsToken() {
        tokenManager.storeDeviceToken("t1", "connector-1", "device-tok-1");
        tokenManager.storeDeviceToken("t1", "connector-2", "device-tok-2");

        tokenManager.storeDeviceToken("t1", "connector-1", null);

        assertNull(tokenManager.getDeviceToken("t1", "connector-1"),
                "storing null must clear the stale token so a fresh one is minted on the next call");
        assertEquals("device-tok-2", tokenManager.getDeviceToken("t1", "connector-2"),
                "clearing one connector's token must not affect another connector's token");
    }

    @Test
    void storeDeviceToken_withNull_noPriorEntry_doesNotThrow() {
        // No token was ever stored for this tenant — the fallback path in
        // NotificationConnectionManager still calls storeDeviceToken(tenant, id, null)
        // unconditionally, so this must be a no-op, not an NPE.
        assertDoesNotThrow(() -> tokenManager.storeDeviceToken("unknown-tenant", "connector-1", null));
    }

    /**
     * L1 fixed: unsubscribeDeviceSubscriber must remove from deviceTokens (not managementTokens).
     * unsubscribeDeviceGroupSubscriber must remove from managementTokens (not deviceTokens).
     */
    @Test
    void unsubscribeDeviceSubscriber_removesFromDeviceTokensNotManagementTokens() throws Exception {
        tokenManager.storeManagementToken("t1", "mgmt-tok");
        tokenManager.storeDeviceToken("t1", "c1", "device-tok");

        doNothing().when(tokenApi).unsubscribe(any(Token.class));
        tokenManager.unsubscribeDeviceSubscriber("t1");

        Field managementField = TokenManager.class.getDeclaredField("managementTokens");
        managementField.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, String> managementTokens = (Map<String, String>) managementField.get(tokenManager);

        Field deviceField = TokenManager.class.getDeclaredField("deviceTokens");
        deviceField.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, Map<String, String>> deviceTokens = (Map<String, Map<String, String>>) deviceField.get(tokenManager);

        // L1 fixed: device tokens removed, management token untouched
        assertNotNull(managementTokens.get("t1"),
                "managementToken must NOT be removed by unsubscribeDeviceSubscriber");
        assertNull(deviceTokens.get("t1"),
                "deviceTokens for t1 must be removed by unsubscribeDeviceSubscriber");
        verify(tokenApi, times(1)).unsubscribe(any(Token.class));
    }

    @Test
    void unsubscribeDeviceGroupSubscriber_removesFromManagementTokensNotDeviceTokens() throws Exception {
        tokenManager.storeManagementToken("t1", "mgmt-tok");
        tokenManager.storeDeviceToken("t1", "c1", "device-tok");

        doNothing().when(tokenApi).unsubscribe(any(Token.class));
        tokenManager.unsubscribeDeviceGroupSubscriber("t1");

        Field managementField = TokenManager.class.getDeclaredField("managementTokens");
        managementField.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, String> managementTokens = (Map<String, String>) managementField.get(tokenManager);

        Field deviceField = TokenManager.class.getDeclaredField("deviceTokens");
        deviceField.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, Map<String, String>> deviceTokens = (Map<String, Map<String, String>>) deviceField.get(tokenManager);

        // L1 fixed: management token removed, device tokens untouched
        assertNull(managementTokens.get("t1"),
                "managementToken must be removed by unsubscribeDeviceGroupSubscriber");
        assertNotNull(deviceTokens.get("t1"),
                "deviceTokens must NOT be removed by unsubscribeDeviceGroupSubscriber");
        verify(tokenApi, times(1)).unsubscribe(any(Token.class));
    }

    @Test
    void refreshTokens_noDeviceTokens_doesNotCallRefreshApi() {
        doAnswer(inv -> {
            inv.getArgument(0, Runnable.class).run();
            return null;
        }).when(subscriptionsService).runForEachTenant(any());
        when(subscriptionsService.getTenant()).thenReturn("t1");

        tokenManager.refreshTokens();

        verify(tokenApi, never()).refresh(any());
    }

    private void runRefreshCycle() throws Exception {
        java.lang.reflect.Method m = TokenManager.class.getDeclaredMethod("refreshTokensSafely");
        m.setAccessible(true);
        m.invoke(tokenManager);
    }

    private void setExecutor(java.util.concurrent.ScheduledExecutorService executor) throws Exception {
        java.lang.reflect.Field f = TokenManager.class.getDeclaredField("tokenRefreshExecutor");
        f.setAccessible(true);
        f.set(tokenManager, executor);
    }

    @Test
    void refreshCycle_withFailedRefresh_isRetriedSoonInsteadOfAfterTheNextRegularCycle() throws Exception {
        tokenManager.storeDeviceToken("t1", "conn", "old");
        org.mockito.Mockito.doAnswer(inv -> {
            ((Runnable) inv.getArgument(0)).run();
            return null;
        }).when(subscriptionsService).runForEachTenant(any());
        org.mockito.Mockito.when(subscriptionsService.getTenant()).thenReturn("t1");
        org.mockito.Mockito.when(tokenApi.refresh(any())).thenThrow(new RuntimeException("platform 503"));
        java.util.concurrent.ScheduledExecutorService executor =
                org.mockito.Mockito.mock(java.util.concurrent.ScheduledExecutorService.class);
        setExecutor(executor);

        runRefreshCycle();
        runRefreshCycle(); // a retry is already pending: no second one is queued

        org.mockito.Mockito.verify(executor, org.mockito.Mockito.times(1)).schedule(
                any(Runnable.class), org.mockito.ArgumentMatchers.eq(15L),
                org.mockito.ArgumentMatchers.eq(java.util.concurrent.TimeUnit.MINUTES));
    }

    @Test
    void refreshCycle_neverThrows_soTheScheduledTaskKeepsRunning() throws Exception {
        org.mockito.Mockito.doThrow(new IllegalStateException("tenant lookup failed"))
                .when(subscriptionsService).runForEachTenant(any());

        runRefreshCycle(); // would end the scheduleAtFixedRate series if it propagated
    }

    @Test
    void cleanup_shutsDownScheduler() throws Exception {
        tokenManager.startTokenRefreshScheduler("t1");

        Field field = TokenManager.class.getDeclaredField("tokenRefreshExecutor");
        field.setAccessible(true);
        ScheduledExecutorService executor = (ScheduledExecutorService) field.get(tokenManager);
        assertNotNull(executor);
        assertFalse(executor.isShutdown());

        tokenManager.cleanup();

        assertTrue(executor.isShutdown());
    }
}
