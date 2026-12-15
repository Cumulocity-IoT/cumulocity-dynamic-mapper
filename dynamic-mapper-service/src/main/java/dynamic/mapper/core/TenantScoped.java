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

package dynamic.mapper.core;

import org.slf4j.LoggerFactory;

/**
 * A bean that holds per-tenant state or runs per-tenant activity.
 *
 * <p>{@link BootstrapService} discovers all implementations. When a tenant subscribes it calls
 * {@link #initializeTenant} in reverse order; when it unsubscribes it calls them in two
 * phases: first {@link #stopTenant} on every bean, then {@link #removeTenant} on every bean. "Stop before
 * remove" therefore holds by construction, whatever the order within a phase. Within a phase beans run in
 * {@code @Order} (use the {@code ORDER_*} constants), so state that other beans still read while being removed
 * (credentials, configuration) goes last. A failing bean is logged and does not skip the others.
 *
 * <p>Naming: {@code stopTenant} = end running activity, keep state; {@code removeTenant} = drop the state and
 * release what it holds (threads, classloaders, engines); {@code clear*} = empty the state but keep the entry.
 */
public interface TenantScoped {

    /** Connector clients and their housekeeping. */
    int ORDER_CONNECTORS = 100;
    /** Notification 2.0 connections, tokens and subscriptions. */
    int ORDER_NOTIFICATIONS = 200;
    /** Mappings, status, deployment map, flow state. */
    int ORDER_MAPPINGS = 300;
    /** Java extensions and their classloaders. */
    int ORDER_EXTENSIONS = 400;
    /** GraalVM engine, sources and context pool. */
    int ORDER_GRAALVM = 500;
    /** Caches and other lookups that hold the tenant's credentials or identities. */
    int ORDER_CACHES = 600;
    /** Credentials, service configuration, representations: removed last, others may still read them. */
    int ORDER_REGISTRY = 900;

    /**
     * Creates the empty per-tenant state from the prepared data. Runs in REVERSE {@code @Order} (registry first,
     * connectors last), the mirror of {@link #removeTenant}. Must not do platform I/O or start activity: loading
     * and connecting happen afterwards in {@link BootstrapService}. A failure aborts the initialization. Beans
     * with nothing to create implement it as an empty method.
     */
    void initializeTenant(TenantInitContext ctx);

    /** Ends running activity (threads, connections) but keeps the state. Also used on application shutdown. */
    default void stopTenant(String tenant) {
    }

    /** Drops the tenant's state and releases what it holds. Runs after {@link #stopTenant} of all beans. */
    void removeTenant(String tenant);

    /**
     * Runs every removal step even if an earlier one throws, so one failing step cannot leave the later state
     * behind. Failures are logged; the first one is rethrown at the end so the caller still sees it.
     */
    static void removeAll(String tenant, Object owner, Runnable... steps) {
        RuntimeException first = null;
        for (Runnable step : steps) {
            try {
                step.run();
            } catch (RuntimeException e) {
                LoggerFactory.getLogger(owner.getClass())
                        .error("{} - Error removing tenant state: {}", tenant, e.getMessage(), e);
                if (first == null) {
                    first = e;
                }
            }
        }
        if (first != null) {
            throw first;
        }
    }
}
