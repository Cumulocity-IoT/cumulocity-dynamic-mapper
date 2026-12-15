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

package dynamic.mapper.connector.core.client;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.HashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;

import dynamic.mapper.configuration.ConnectorId;
import dynamic.mapper.configuration.ServiceConfiguration;
import dynamic.mapper.connector.core.registry.ConnectorRegistry;
import dynamic.mapper.mapping.MappingService;
import dynamic.mapper.util.TestWait;

/**
 * On unsubscribe the tenant's resources are removed right after the connector stopped. That is only safe when
 * {@code stopHousekeepingAndClose} also waits for a housekeeping cycle that is already running; this was the cause
 * of "Error during housekeeping: null" in multi-tenant deployments.
 */
class AConnectorClientStopWaitsForHousekeepingTest {

    private static final String TENANT = "test-tenant";

    static class SlowHousekeepingConnector extends AConnectorClientSubscriptionInitRetryTest.TestableConnector {
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicBoolean finished = new AtomicBoolean();

        @Override
        protected void connectorSpecificHousekeeping(String tenant) {
            started.countDown();
            // The cycle stays "in the middle of its work" until the test releases it.
            boolean released = false;
            while (!released) {
                try {
                    released = release.await(30, TimeUnit.SECONDS);
                    if (!released) {
                        break; // safety net, never reached in a passing run
                    }
                } catch (InterruptedException e) {
                    // a cycle in the middle of its work does not stop on interrupt (blocking I/O, SDK calls)
                }
            }
            finished.set(true);
        }
    }

    @Test
    void stopHousekeepingAndCloseReturnsOnlyAfterTheRunningCycleFinished() throws Exception {
        ConnectorRegistry registry = mock(ConnectorRegistry.class);
        when(registry.getConnectorStatusMap(TENANT)).thenReturn(new HashMap<>());
        MappingService mappingService = mock(MappingService.class);
        ServiceConfiguration config = mock(ServiceConfiguration.class);

        SlowHousekeepingConnector connector = new SlowHousekeepingConnector();
        connector.tenant = TENANT;
        connector.connectorName = "c";
        connector.connectorIdentifier = "c1";
        connector.connectorId = new ConnectorId("c", "c1");
        connector.connectorRegistry = registry;
        connector.mappingService = mappingService;
        connector.serviceConfiguration = config;
        connector.initializeManagers();

        ScheduledThreadPoolExecutor executor = connector.housekeepingExecutor();
        executor.execute(() -> {
            try {
                connector.performHousekeeping();
            } catch (Exception ignored) {
                // failures inside the cycle are not what this test is about
            }
        });
        assertTrue(connector.started.await(5, TimeUnit.SECONDS), "housekeeping cycle did not start");

        // A FutureTask, not a bare Thread: a failure of stop surfaces here as an ExecutionException, and a
        // stop that hangs fails the bounded get() instead of passing silently.
        FutureTask<Void> stopTask = new FutureTask<>(connector::stopHousekeepingAndClose, null);
        Thread stop = new Thread(stopTask, "stop-housekeeping");
        stop.start();
        try {
            // stop must now be parked waiting for the running cycle (or, if broken, already finished)
            TestWait.until(() -> stopTask.isDone() || stop.getState() == Thread.State.WAITING
                    || stop.getState() == Thread.State.TIMED_WAITING || stop.getState() == Thread.State.BLOCKED,
                    "stop waiting for the housekeeping cycle");
            assertFalse(stopTask.isDone(), "stop returned while the housekeeping cycle was still running");

            connector.release.countDown();
            stopTask.get(10, TimeUnit.SECONDS); // TimeoutException if stop hangs, ExecutionException if it throws
        } finally {
            connector.release.countDown(); // never leave the cycle (and so stop) blocked if an assertion failed
            stop.join(5_000);
        }

        assertTrue(connector.finished.get(), "stop returned while the housekeeping cycle was still running");
    }
}
