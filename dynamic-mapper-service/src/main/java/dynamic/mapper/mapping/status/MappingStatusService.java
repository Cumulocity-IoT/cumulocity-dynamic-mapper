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

package dynamic.mapper.mapping.status;

import com.cumulocity.microservice.subscription.service.MicroserviceSubscriptionsService;
import com.cumulocity.model.idtype.GId;
import com.cumulocity.rest.representation.inventory.ManagedObjectRepresentation;
import dynamic.mapper.configuration.ServiceConfiguration;
import dynamic.mapper.core.ServiceRegistry;
import dynamic.mapper.core.facade.InventoryFacade;
import dynamic.mapper.model.Mapping;
import dynamic.mapper.model.status.LoggingEventType;
import dynamic.mapper.model.MapperServiceRepresentation;
import dynamic.mapper.model.status.MappingStatus;
import dynamic.mapper.mapping.cache.MappingCacheManager;
import dynamic.mapper.util.CumulocityErrors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.joda.time.DateTime;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import jakarta.ws.rs.ProcessingException;

import org.apache.hc.core5.http.NoHttpResponseException;

import dynamic.mapper.core.TenantCredentials;

/**
 * Manages mapping status tracking and reporting for the dynamic mapper service.
 *
 * <p>This service maintains in-memory status information for each mapping across
 * multiple tenants, including execution statistics, error counts, and operational state.
 * Status information is periodically synchronized with the Cumulocity inventory.</p>
 *
 * <p>Key responsibilities:</p>
 * <ul>
 *   <li>Initialize and maintain tenant-specific mapping statuses</li>
 *   <li>Track failure counts and handle automatic mapping deactivation</li>
 *   <li>Synchronize status updates to Cumulocity inventory</li>
 *   <li>Send error events for mapping loading failures</li>
 * </ul>
 *
 * <p>Thread-safety: This service uses {@link ConcurrentHashMap} for thread-safe operations
 * on the status maps. All public methods include input validation to ensure data integrity.</p>
 *
 * @author Christof Strack, Stefan Witschel
 * @since 1.0
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MappingStatusService {

    private final InventoryFacade inventoryApi;
    private final ServiceRegistry serviceRegistry;
    private final MappingCacheManager cacheManager;
    private final MicroserviceSubscriptionsService subscriptionsService;

    // Structure: <Tenant, <MappingIdentifier, MappingStatus>>
    private final Map<String, Map<String, MappingStatus>> mappingStatuses = new ConcurrentHashMap<>();

    // Structure: <Tenant, Initialized>
    private final Map<String, Boolean> initialized = new ConcurrentHashMap<>();

    // Tracks moIds per tenant for which a loading error event has already been sent this session,
    // to prevent flooding the service event log with the same error on every mapping reload.
    // Structure: <"tenant:moId", Boolean>
    private final Set<String> reportedLoadingErrors = ConcurrentHashMap.newKeySet();

    /**
     * Initializes or resets status tracking for a specific tenant.
     *
     * <p>If {@code reset} is false and existing status data is found in the service representation,
     * that data is loaded into memory. Otherwise, a new empty status map is created. The unspecified
     * mapping status is always ensured to exist after initialization.</p>
     *
     * @param tenant the tenant identifier (must not be null or empty)
     * @param reset if true, clears existing status data; if false, preserves existing data
     * @throws IllegalArgumentException if tenant is null or empty
     */
    public void initializeTenant(String tenant, boolean reset) {
        validateTenant(tenant);
        MapperServiceRepresentation serviceRep = serviceRegistry.getMapperServiceRepresentation(tenant);

        if (serviceRep.getMappingStatus() != null && !reset) {
            log.debug("{} - Initializing status with {} existing entries",
                    tenant, serviceRep.getMappingStatus().size());

            Map<String, MappingStatus> statusMap = new ConcurrentHashMap<>();
            serviceRep.getMappingStatus().forEach(status -> {
                if (status != null && status.identifier != null) {
                    statusMap.put(status.identifier, status);
                } else {
                    log.warn("{} - Skipping null or invalid MappingStatus", tenant);
                }
            });
            mappingStatuses.put(tenant, statusMap);
        } else {
            mappingStatuses.put(tenant, new ConcurrentHashMap<>());
        }

        // Ensure unspecified mapping status exists
        ensureUnspecifiedStatus(tenant);
        initialized.put(tenant, true);

        log.info("{} - Status tracking initialized with {} entries (reset: {})",
                tenant, mappingStatuses.get(tenant).size(), reset);
    }

    /**
     * Removes all status tracking data for a specific tenant.
     *
     * <p>This method should be called when a tenant is being unsubscribed or removed
     * from the service to free up memory resources.</p>
     *
     * @param tenant the tenant identifier to remove
     */
    public void removeTenant(String tenant) {
        mappingStatuses.remove(tenant);
        initialized.remove(tenant);
        reportedLoadingErrors.removeIf(key -> key.startsWith(tenant + ":"));
        log.debug("{} - Status tracking removed", tenant);
    }

    /**
     * Retrieves existing status or creates a new one for the specified mapping.
     *
     * <p>If a status entry already exists for the mapping identifier, it is returned.
     * Otherwise, a new status is created with initial counters set to zero.</p>
     *
     * @param tenant the tenant identifier (must not be null or empty)
     * @param mapping the mapping to get or create status for (must not be null with valid identifier)
     * @return the existing or newly created {@link MappingStatus}
     * @throws IllegalArgumentException if tenant or mapping is invalid
     */
    public MappingStatus getOrCreateStatus(String tenant, Mapping mapping) {
        validateTenant(tenant);
        validateMapping(mapping);
        Map<String, MappingStatus> tenantStatuses = getStatusMap(tenant);

        return tenantStatuses.computeIfAbsent(mapping.getIdentifier(), key -> {
            log.debug("{} - Creating new status for mapping: {}", tenant, mapping.getIdentifier());
            return new MappingStatus(
                    mapping.getId(),
                    mapping.getName(),
                    mapping.getIdentifier(),
                    mapping.getDirection(),
                    mapping.getMappingTopic(),
                    mapping.getPublishTopic(),
                    0, 0, 0, null, null);
        });
    }

    /**
     * Retrieves all mapping statuses for a specific tenant.
     *
     * <p>Returns a new list containing all status entries for the tenant,
     * including the unspecified mapping status.</p>
     *
     * @param tenant the tenant identifier
     * @return a list of all {@link MappingStatus} entries for the tenant
     */
    public List<MappingStatus> getAllStatuses(String tenant) {
        return new ArrayList<>(getStatusMap(tenant).values());
    }

    /**
     * Removes a specific status entry for a mapping.
     *
     * <p>This method should be called when a mapping is deleted to clean up
     * its associated status information.</p>
     *
     * @param tenant the tenant identifier (must not be null or empty)
     * @param identifier the mapping identifier to remove (must not be null or empty)
     * @throws IllegalArgumentException if tenant is null or empty
     */
    public void removeStatus(String tenant, String identifier) {
        validateTenant(tenant);
        if (identifier == null || identifier.trim().isEmpty()) {
            log.warn("{} - Cannot remove status: identifier is null or empty", tenant);
            return;
        }
        getStatusMap(tenant).remove(identifier);
        log.debug("{} - Removed status for: {}", tenant, identifier);
    }

    /**
     * Increments the consecutive-failure count for a mapping and reports whether that pushed it
     * over the mapping's configured {@code maxFailureCount}.
     *
     * <p>This method only records the threshold breach (log + {@code MAPPING_FAILURE_EVENT});
     * the actual deactivation is performed by the caller
     * ({@link dynamic.mapper.mapping.MappingService#increaseAndHandleFailureCount}), which owns
     * persistence, the mapping cache and the connector subscriptions.
     *
     * @param tenant the tenant identifier (must not be null or empty)
     * @param mapping the mapping that failed (must not be null with valid identifier)
     * @param status the status to update (must not be null)
     * @return {@code true} if the mapping has now reached its failure threshold and must be
     *         deactivated; {@code false} otherwise (including when the check is disabled with
     *         {@code maxFailureCount == 0})
     * @throws IllegalArgumentException if tenant or mapping is invalid
     */
    public boolean incrementFailureCount(String tenant, Mapping mapping, MappingStatus status) {
        validateTenant(tenant);
        validateMapping(mapping);
        if (status == null) {
            log.error("{} - Cannot increment failure count: status is null for mapping {}",
                     tenant, mapping.displayLabel());
            return false;
        }

        status.incrementFailureCount();
        log.debug("{} - Incremented failure count to {} for mapping: {}",
                 tenant, status.getCurrentFailureCount(), mapping.getIdentifier());

        if (shouldDeactivateMapping(mapping, status)) {
            handleFailureThresholdExceeded(tenant, mapping, status);
            return true;
        }
        return false;
    }

    /**
     * Clears the consecutive-failure streak after a message processed without an error.
     *
     * <p>Without this, {@code currentFailureCount} would count failures cumulatively since
     * activation, so a healthy mapping with a rare transient error would eventually cross its
     * threshold and be deactivated. The threshold is meant to catch a <em>persistently</em>
     * broken mapping.
     *
     * <p>This also applies to mappings that did not opt into the check
     * ({@code maxFailureCount == 0}, the default): the streak is still counted, and the statistics page shows it as
     * the mapping's health ("Failing (n in a row)"), so it has to end with the next clean message or a single old
     * error would show as failing forever.
     *
     * <p>Cheap on the hot path: a mapping with no failures pending costs a map lookup and a volatile read, and never
     * takes the status monitor.
     *
     * @param tenant the tenant identifier
     * @param mapping the mapping that just processed a message successfully
     */
    public void resetFailureCountOnSuccess(String tenant, Mapping mapping) {
        if (tenant == null || mapping == null) {
            return;
        }
        MappingStatus status = getStatusMap(tenant).get(mapping.getIdentifier());
        if (status == null || status.currentFailureCount == 0) {
            return;
        }
        status.resetFailureCount();
        log.debug("{} - Reset failure streak after successful processing for mapping: {}",
                tenant, mapping.getIdentifier());
    }

    /**
     * Resets the failure count to zero for a specific mapping.
     *
     * <p>This method should be called after a mapping has been successfully
     * executed to reset its error tracking.</p>
     *
     * @param tenant the tenant identifier (must not be null or empty)
     * @param identifier the mapping identifier (must not be null or empty)
     * @throws IllegalArgumentException if tenant is null or empty
     */
    public void resetFailureCount(String tenant, String identifier) {
        validateTenant(tenant);
        if (identifier == null || identifier.trim().isEmpty()) {
            log.warn("{} - Cannot reset failure count: identifier is null or empty", tenant);
            return;
        }
        MappingStatus status = getStatusMap(tenant).get(identifier);
        if (status != null) {
            status.resetFailureCount();
            log.debug("{} - Reset failure count for: {}", tenant, identifier);
        }
    }

    /**
     * Sends current mapping statuses to the Cumulocity inventory.
     *
     * <p>This method aggregates all mapping statuses for the tenant and updates
     * the mapper service managed object in the inventory with the current status array.
     * Only statuses for active mappings (present in cache) and the unspecified status
     * are included in the update.</p>
     *
     * <p>Status sending can be disabled via service configuration. If disabled or
     * if the tenant is not yet initialized, this method returns without action.</p>
     *
     * @param tenant the tenant identifier
     */
    public void sendStatusToInventory(String tenant) {
        if (TenantCredentials.isRevoked(tenant)) {
            log.debug("{} - Skipping status send: tenant unsubscribed", tenant);
            return;
        }
        if (!shouldSendStatus(tenant)) {
            log.debug("{} - Skipping status send (not enabled or not initialized)", tenant);
            return;
        }

        try {
            validateTenant(tenant);
            Map<String, MappingStatus> statusMap = getStatusMap(tenant);
            MappingStatus[] statusArray = buildStatusArray(tenant, statusMap);

            if (statusArray.length == 0) {
                log.debug("{} - No statuses to send", tenant);
                return;
            }

            updateInventoryWithStatuses(tenant, statusArray);
            log.debug("{} - Successfully sent {} statuses to inventory", tenant, statusArray.length);

        } catch (IllegalArgumentException e) {
            log.error("{} - Invalid argument when sending status to inventory: {}", tenant, e.getMessage(), e);
        } catch (Exception e) {
            if (CumulocityErrors.isTransientPlatformError(e)) {
                // Expected during a platform outage/maintenance window — log a compact summary
                // instead of an "unexpected error" with a full stack trace on every housekeeping
                // cycle (every HOUSEKEEPING_INTERVAL_SECONDS) for as long as the outage lasts.
                // It's not otherwise retried: the next scheduled housekeeping run tries again.
                log.warn("{} - Cumulocity backend temporarily unavailable, skipping status "
                                + "update this cycle, will retry next housekeeping cycle: {}",
                        tenant, CumulocityErrors.rootCauseSummary(e));
                log.debug("{} - Full details of transient inventory status-push failure", tenant, e);
            } else {
                log.error("{} - Unexpected error sending status to inventory", tenant, e);
            }
        }
    }

    /**
     * Sends an error event to Cumulocity when a mapping fails to load.
     *
     * <p>Creates a {@link LoggingEventType#MAPPING_LOADING_ERROR_EVENT_TYPE} event
     * with details about the failure, including the managed object ID and error message.
     * This allows operators to track and diagnose mapping configuration issues.</p>
     *
     * @param tenant the tenant identifier (must not be null or empty)
     * @param mo the managed object representing the mapping (must not be null)
     * @param message the error message describing why loading failed
     * @throws IllegalArgumentException if tenant is null or empty
     */
    public void sendMappingLoadingError(String tenant, ManagedObjectRepresentation mo, String message) {
        try {
            validateTenant(tenant);
            if (mo == null || mo.getId() == null) {
                log.warn("{} - Cannot send mapping loading error: invalid managed object", tenant);
                return;
            }

            String moId = mo.getId().getValue();
            String deduplicationKey = tenant + ":" + moId;
            if (!reportedLoadingErrors.add(deduplicationKey)) {
                log.debug("{} - Suppressing duplicate loading error event for MO: {}", tenant, moId);
                return;
            }

            String resolvedMessage = message != null ? message : "Unknown error";

            Map<String, String> eventData = Map.of(
                    "message", resolvedMessage,
                    "id", moId);

            serviceRegistry.getC8yAgent().createLoggingEvent(
                    resolvedMessage,
                    LoggingEventType.MAPPING_LOADING_ERROR_EVENT_TYPE,
                    DateTime.now(),
                    tenant,
                    eventData);

            log.warn("{} - Mapping loading error event created for MO: {} with message: {}",
                    tenant, moId, message);
        } catch (Exception e) {
            log.error("{} - Failed to send mapping loading error for MO: {}",
                    tenant, mo != null && mo.getId() != null ? mo.getId().getValue() : "unknown", e);
        }
    }

    // ========== Private Helper Methods ==========

    private void validateTenant(String tenant) {
        if (tenant == null || tenant.trim().isEmpty()) {
            throw new IllegalArgumentException("Tenant cannot be null or empty");
        }
    }

    private void validateMapping(Mapping mapping) {
        if (mapping == null) {
            throw new IllegalArgumentException("Mapping cannot be null");
        }
        if (mapping.getIdentifier() == null || mapping.getIdentifier().trim().isEmpty()) {
            throw new IllegalArgumentException("Mapping identifier cannot be null or empty");
        }
    }

    private Map<String, MappingStatus> getStatusMap(String tenant) {
        return mappingStatuses.computeIfAbsent(tenant, k -> new ConcurrentHashMap<>());
    }

    /**
     * Makes sure the tenant has its own catch-all status for messages that matched no mapping.
     *
     * <p>{@code computeIfAbsent} with a fresh instance per tenant: sharing one static instance
     * across tenants made every subscribed tenant report the sum of all tenants' unmatched
     * messages, and made a reset of one tenant's statistics visible in all the others.
     */
    private void ensureUnspecifiedStatus(String tenant) {
        getStatusMap(tenant).computeIfAbsent(MappingStatus.IDENT_UNSPECIFIED_MAPPING,
                k -> MappingStatus.createUnspecified());
    }

    private Boolean shouldSendStatus(String tenant) {
        ServiceConfiguration config = serviceRegistry.getServiceConfiguration(tenant);
        return config.getSendMappingStatus() && initialized.getOrDefault(tenant, false);
    }

    /**
     * True only on the message that crosses the threshold.
     *
     * <p>{@code ==} rather than {@code >=}: {@code currentFailureCount} is incremented by exactly
     * 1 per call (and reset to 0 on success by {@link #resetFailureCountOnSuccess}), so equality
     * catches the crossing exactly once. With {@code >=} this would re-fire — and re-emit the
     * {@code MAPPING_FAILURE_EVENT} logging event via {@link #handleFailureThresholdExceeded} —
     * for every subsequent failed message once the mapping is already over the threshold; the
     * in-flight-deactivation set in {@code MappingService} suppresses duplicate deactivation work
     * but not this event, so a burst of failures would otherwise flood the tenant's event log.
     */
    private boolean shouldDeactivateMapping(Mapping mapping, MappingStatus status) {
        return mapping.getMaxFailureCount() > 0 &&
                status.currentFailureCount == mapping.getMaxFailureCount();
    }

    private void handleFailureThresholdExceeded(String tenant, Mapping mapping, MappingStatus status) {
        String message = String.format(
                "Mapping %s deactivated due to exceeded failure count: %d",
                mapping.displayLabel(), status.getCurrentFailureCount());

        log.warn("{} - {}", tenant, message);

        serviceRegistry.getC8yAgent().createLoggingEvent(
                message,
                LoggingEventType.MAPPING_FAILURE_EVENT_TYPE,
                DateTime.now(),
                tenant,
                Map.of("mappingId", mapping.getId(),
                        "failureCount", String.valueOf(status.getCurrentFailureCount())));
    }

    /**
     * Builds the array pushed to the inventory: a consistent point-in-time copy per status.
     *
     * <p>Snapshots rather than the live instances, for two reasons: the processing threads keep
     * mutating the originals while Jackson serializes them, and the name/topic enrichment below
     * writes into whatever it is handed — so enriching the live objects let display values from
     * the reporting path leak into the objects the processing path owns.
     */
    private MappingStatus[] buildStatusArray(String tenant, Map<String, MappingStatus> statusMap) {
        return statusMap.values().stream()
                .filter(status -> shouldIncludeStatus(tenant, status))
                .map(MappingStatus::snapshot)
                .peek(status -> enrichStatusWithName(tenant, status))
                .toArray(MappingStatus[]::new);
    }

    private Boolean shouldIncludeStatus(String tenant, MappingStatus status) {
        if (status == null || status.identifier == null) {
            log.warn("{} - Skipping null or invalid status", tenant);
            return false;
        }

        return status.isUnspecified() ||
                cacheManager.containsInboundMappingByIdentifier(tenant, status.identifier) ||
                cacheManager.containsOutboundMappingByIdentifier(tenant, status.identifier);
    }

    private void enrichStatusWithName(String tenant, MappingStatus status) {
        if (status == null || status.identifier == null) {
            log.warn("{} - Cannot enrich null or invalid status", tenant);
            return;
        }

        try {
            if (status.isUnspecified()) {
                // Display label only — the identifier stays IDENT_UNSPECIFIED_MAPPING, which is
                // what persisted status fragments and every consumer key off.
                status.name = MappingStatus.UNSPECIFIED_DISPLAY_NAME;
            } else {
                cacheManager.getInboundMappingByIdentifier(tenant, status.identifier)
                        .or(() -> cacheManager.getOutboundMappingByIdentifier(tenant, status.identifier))
                        .ifPresent(mapping -> {
                            if (mapping.getName() != null) {
                                status.name = mapping.getName();
                            }
                            if (mapping.getMappingTopic() != null) {
                                status.mappingTopic = mapping.getMappingTopic();
                            }
                            if (mapping.getPublishTopic() != null) {
                                status.publishTopic = mapping.getPublishTopic();
                            }
                        });
            }
        } catch (Exception e) {
            log.warn("{} - Error enriching status name for identifier: {}", tenant, status.identifier, e);
        }
    }

    private void updateInventoryWithStatuses(String tenant, MappingStatus[] statuses) {
        MapperServiceRepresentation serviceRep = serviceRegistry.getMapperServiceRepresentation(tenant);

        Map<String, Object> fragment = new ConcurrentHashMap<>();
        fragment.put(MapperServiceRepresentation.MAPPING_FRAGMENT, statuses);

        ManagedObjectRepresentation updateMor = new ManagedObjectRepresentation();
        updateMor.setId(GId.asGId(serviceRep.getId()));
        updateMor.setAttrs(fragment);

        subscriptionsService.runForTenant(tenant, () -> {
            try {
                inventoryApi.update(updateMor, false);
            } catch (ProcessingException e) {
                if (e.getCause() instanceof NoHttpResponseException
                        || CumulocityErrors.isTransientConnectionError(e)) {
                    log.warn("{} - Stale connection detected, retrying inventory update", tenant);
                    inventoryApi.update(updateMor, false);
                } else {
                    throw e;
                }
            }
        });
    }
}
