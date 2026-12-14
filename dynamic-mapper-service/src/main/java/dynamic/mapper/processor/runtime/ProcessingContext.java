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

package dynamic.mapper.processor.runtime;

import dynamic.mapper.connector.pulsar.MQTTServicePulsarClient;
import dynamic.mapper.processor.model.ProcessingType;


import dynamic.mapper.processor.model.DataPrepContext;

import dynamic.mapper.processor.model.SubstituteValue;

import dynamic.mapper.model.DynamicMapperRequest;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.CopyOnWriteArrayList;

import dynamic.mapper.configuration.ServiceConfiguration;
import dynamic.mapper.model.API;
import dynamic.mapper.model.BinaryInfo;
import dynamic.mapper.model.Mapping;
import dynamic.mapper.model.MappingType;
import dynamic.mapper.model.RepairStrategy;
import dynamic.mapper.model.Qos;
import dynamic.mapper.processor.ProcessingException;
import lombok.Builder;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Engine;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.Value;

import com.cumulocity.sdk.client.ProcessingMode;
import com.fasterxml.jackson.annotation.JsonIgnore;

@Getter
@Setter
@Builder
@Slf4j
/*
 * The class <code>ProcessingContext</code> collects all relevant information:
 * <code>mapping</code>, <code>topic</code>, <code>payload</code>,
 * <code>requests</code>, <code>error</code>, <code>processingType</code>,
 * <code>cardinality</code>, <code>needsRepair</code>
 * when a <code>mapping</code> is applied to an inbound <code>payload</code>
 */
public class ProcessingContext<O> implements AutoCloseable {

    public static final String CREATE_NON_EXISTING_DEVICE = "createNonExistingDevice";

    /**
     * A live test must never write to the real device that owns an external ID: its test device is
     * registered under this prefix + the external ID the mapping produces.
     */
    public static final String TEST_EXTERNAL_ID_PREFIX = "d11r_liveTest_";

    /**
     * A live test registers a test device under a prefixed external ID. A mapping that names a device
     * by its Cumulocity ID bypasses that and would write to whatever real device the payload names.
     */
    public static final String LIVE_TEST_C8Y_ID_ERROR = "A Live Test cannot address a device by its Cumulocity ID, "
            + "because that would write to the real device. Identify the device by external ID, or use a Dry Run.";
    public static final String SOURCE_ID = "source.id";
    public static final String DEVICE_NAME = "deviceName";
    public static final String DEVICE_TYPE = "deviceType";
    public static final String DEVICE_FRAGMENTS = "deviceFragments";
    public static final String DEVICE_GROUPS = "deviceGroups";
    public static final String EVENT_WITH_ATTACHMENT = "eventWithAttachment";
    public static final String PROCESSING_MODE = "processingMode";
    public static final String ATTACHMENT_DATA = "attachmentData";
    public static final String ATTACHMENT_TYPE = "attachmentType";
    public static final String ATTACHMENT_NAME = "attachmentName";
    public static final String RETAIN = "retain";
    public static final String DEBUG = "debug";
    public static final String GENERIC_DEVICE_IDENTIFIER = "genericDeviceIdentifier";

    /**
     * {@link System#nanoTime()} at construction, i.e. when the message entered processing — the
     * start of the interval {@code ConsolidationProcessor} reports as the mapping's processing time.
     */
    @Builder.Default
    private long startedAtNanos = System.nanoTime();

    private Mapping mapping;

    private String topic;

    private String clientId;

    private String connectorIdentifier;

    private API api;

    private Qos qos;

    private String resolvedPublishTopic;

    /**
     * contains the deserialized payload
     */
    private O payload;

    private Object rawPayload;

    // Result channels (requests, errors, warnings, logs).
    //
    // Writers: the pipeline of one mapping runs on ONE worker thread, so normally there is a single
    // writer. A mapping that matches a message together with others gets its own context, so contexts
    // are never shared between mapping workers. The collections are still concurrent because a Smart
    // Function / extension callback or a cancelling timeout thread can touch the context while the
    // worker is running.
    //
    // Readers: the thread that waits on the ProcessingResultWrapper future. It only reads the contexts
    // after Future.get() returned (happens-before), or - on a timeout - does not read them at all.
    // `requests` is volatile because replaceRequests() swaps the whole list.
    @Builder.Default
    private volatile List<DynamicMapperRequest> requests = new CopyOnWriteArrayList<DynamicMapperRequest>();

    @Builder.Default
    private List<Exception> errors = new CopyOnWriteArrayList<Exception>();

    @Builder.Default
    private List<String> warnings = new CopyOnWriteArrayList<>();

    @Builder.Default
    private List<String> logs = new CopyOnWriteArrayList<>();

    /** Names of the connectors an outbound Live Test published through. Empty for every other run. */
    @Builder.Default
    private List<String> publishedConnectors = new CopyOnWriteArrayList<>();

    @Builder.Default
    private ProcessingType processingType = ProcessingType.UNDEFINED;

    private MappingType mappingType;

    // <pathTarget, substituteValues>
    // ConcurrentSkipListMap: thread-safe NavigableMap with weakly-consistent iterators,
    // keeping the sorted-keys property (so "_CONTEXT_DATA_.deviceName" is available when
    // creating an implicit device) while being safe under concurrent access.
    @Builder.Default
    private Map<String, List<SubstituteValue>> processingCache = new ConcurrentSkipListMap<String, List<SubstituteValue>>();

    @Builder.Default
    private boolean sendPayload = false;

    /**
     * True for any run started from the mapping editor's test panel (Dry Run or Live Test). Unlike
     * {@link #testing}, which only means "use the mock services" and is off for an inbound Live Test,
     * this is on for both, and is what keeps a test from touching the mapping's runtime status.
     */
    @Builder.Default
    private boolean testRun = false;

    /** Prefix of external IDs in a live test, see {@link #TEST_EXTERNAL_ID_PREFIX}; null otherwise. */
    private String testExternalIdPrefix;

    @Builder.Default
    private boolean testing = false;

    @Builder.Default
    private boolean needsRepair = false;

    @Builder.Default
    private boolean retain = false;

    private String tenant;

    private ServiceConfiguration serviceConfiguration;

    @Builder.Default
    private boolean ignoreFurtherProcessing = false;

    /** Set by the filter function {@code $isDuplicate} when it reports a repeat; counted in the mapping status. */
    @Builder.Default
    private boolean droppedAsDuplicate = false;

    /**
     * Fingerprints this message recorded in the de-duplication store. They are given back if the message does not
     * end as delivered, see {@link #releaseDeduplicationClaims()}.
     */
    private final List<dynamic.mapper.processor.inbound.MessageDeduplicationService.Claim> deduplicationClaims =
            new CopyOnWriteArrayList<>();

    @Getter(lombok.AccessLevel.NONE)
    @Setter(lombok.AccessLevel.NONE)
    private final java.util.concurrent.atomic.AtomicBoolean outcomeRecorded = new java.util.concurrent.atomic.AtomicBoolean();

    private String key;

    /** Broker metadata of the inbound message (Kafka headers, Pulsar properties, ...); may be null. */
    private Map<String, String> transportMetadata;

    private String sourceId;

    private String externalId;

    private Engine graalEngine;

    private Context graalContext;

    /**
     * Pooled GraalVM context borrowed from {@code GraalVMContextService}'s per-mapping pool.
     * When non-null, {@link #close()} skips {@code graalContext.close()} and instead
     * lets {@link #engineReleaseAction} (which calls {@code GraalVMContextService.returnContext})
     * handle both the pool return and the engine's in-flight counter decrement.
     */
    private PooledGraalContext pooledGraalContext;

    /**
     * Callback invoked after the GraalVM {@link Context} is closed to notify
     * {@code GraalVMContextService} that this in-flight context slot has been released.
     * Set by {@code AbstractEnrichmentProcessor} so the service can close a retired
     * {@link Engine} once all its contexts have drained.
     */
    private Runnable engineReleaseAction;

    private String sharedCode;

    private Source sharedSource;

    private String systemCode;

    private Source systemSource;

    /**
     * Reference to the ProcessingResultWrapper for this processing task.
     * Allows in-flight processors to check if processing has been cancelled.
     * Set by InboundMessageDispatcher to enable cancellation checks in JavaScript code.
     * Can be null if the wrapper is not available.
     */
    @SuppressWarnings("rawtypes")
    private ProcessingResultWrapper processingResultWrapper;

    private Source mappingSource;

    private Value sourceValue;

    @Builder.Default
    private Set<String> alarms = ConcurrentHashMap.newKeySet();

    @Builder.Default
    private ProcessingMode processingMode = ProcessingMode.PERSISTENT;

    private String deviceName;

    private String deviceType;

    private Map<String, Object> deviceFragments;

    private List<String> deviceGroups;

    private Object flowResult;

    private Object extensionResult;

    /**
     * Commits extension native state once the result has been delivered. Set by the inbound extension
     * processor for a non-empty result; run by SendInboundProcessor only when every request succeeded,
     * so a failed delivery that is redelivered is not mistaken for a duplicate.
     */
    private Runnable deferredStateCommit;

    /**
     * Undoes what the extension already did to shared state while it ran, when the result was not delivered:
     * puts back the collected groups it received. Run by the send processors instead of the commit.
     */
    private Runnable deferredStateRollback;

    private DataPrepContext flowContext;

    private Map<String, Object> flowState;

    @Builder.Default
    private BinaryInfo binaryInfo = new BinaryInfo();

    /**
     * The external ID to look up or register for this message: unchanged normally, prefixed in a live
     * test so the test device never shares an external ID with a real device.
     */
    public String liveTestId(String externalId) {
        return (testExternalIdPrefix == null || externalId == null) ? externalId : testExternalIdPrefix + externalId;
    }

    /**
     * Whether this run may change the mapping's runtime status: message and error counters, the
     * consecutive-failure streak (which can auto-deactivate the mapping) and the processing statistics.
     * False for every test run, including an inbound Live Test that uses real services.
     */
    public boolean affectsMappingStatus() {
        return !testing && !testRun;
    }

    /** Runs the deferred extension-state commit once, if one was registered. */
    public void runDeferredStateCommit() {
        Runnable commit = deferredStateCommit;
        deferredStateCommit = null;
        deferredStateRollback = null;
        if (commit != null) {
            commit.run();
        }
    }

    /** Runs the rollback instead of the commit, once, when the result was not delivered. */
    public void runDeferredStateRollback() {
        Runnable rollback = deferredStateRollback;
        deferredStateRollback = null;
        deferredStateCommit = null;
        if (rollback != null) {
            rollback.run();
        }
    }

    public boolean hasError() {
        return !errors.isEmpty();
    }

    /**
     * True if any request of this context failed. A request failure is not always mirrored into
     * {@link #getErrors()} (outbound publishing records it on the request only), so a leg that must
     * be judged as a whole asks this as well as {@link #hasError()}.
     */
    public boolean hasFailedRequest() {
        for (DynamicMapperRequest request : requests) {
            if (request != null && request.hasError()) {
                return true;
            }
        }
        return false;
    }

    /** True if the leg failed: a context error, or a request that did not go through. */
    public boolean hasFailure() {
        return hasError() || hasFailedRequest();
    }

    /**
     * Adds a request to the processing context.
     *
     * <p>Thread-safe. Add and index are taken under one lock, so the returned index is the position
     * of this request even if another thread adds one at the same time (reading {@code size() - 1}
     * after an unlocked add can return the index of the other thread's request).
     *
     * @param c8yRequest the request to add
     * @return the index of the added request in the list
     */
    public synchronized int addRequest(DynamicMapperRequest c8yRequest) {
        requests.add(c8yRequest);
        return requests.size() - 1;
    }

    /**
     * Replaces the request list, for example when measurements are merged into one bulk request. The
     * new list is always a concurrent one: storing a plain {@code ArrayList} (as {@code setRequests}
     * allowed) silently dropped the thread-safety the other result channels rely on.
     */
    public synchronized void replaceRequests(List<DynamicMapperRequest> newRequests) {
        this.requests = new CopyOnWriteArrayList<>(newRequests);
    }

    /**
     * Get the current (last) request from the requests list.
     * This method is safe to call even when requests is empty.
     * 
     * @return the last request or null if no requests exist
     */
    @JsonIgnore
    public DynamicMapperRequest getCurrentRequest() {
        if (requests == null || requests.isEmpty()) {
            return null;
        }
        return requests.get(requests.size() - 1);
    }

    /**
     * Adds an error to the processing context. Thread-safe ({@link CopyOnWriteArrayList}).
     *
     * @param processingException the exception to add
     */
    public void addError(ProcessingException processingException) {
        errors.add(processingException);
    }

    /**
     * Adds any failure as an error of this context. A {@link ProcessingException} is kept as it is
     * (never double wrapped); anything else is wrapped with {@code message} so the original exception
     * stays reachable as its origin, which the HTTP status extraction relies on.
     */
    public void addError(Exception e, String message) {
        if (e instanceof ProcessingException pe) {
            errors.add(pe);
        } else {
            errors.add(new ProcessingException(message, e));
        }
    }

    /** Adds a warning. Thread-safe. */
    public void addWarning(String warning) {
        warnings.add(warning);
    }

    /**
     * Marks the outcome of this leg as booked on the mapping status. Returns {@code true} only for the
     * first caller. A leg can reach the end of the pipeline twice (a failure after the normal end
     * routes to the error handler, which consolidates again), and booking it twice would double the
     * counters of the mapping.
     */
    public boolean claimOutcomeRecording() {
        return outcomeRecorded.compareAndSet(false, true);
    }

    /**
     * Adds a substitution to the processing cache.
     *
     * The cache is a ConcurrentSkipListMap, so concurrent calls are safe; the value list itself is not shared.
     *
     * @param key the substitution key
     * @param value the substitution value
     * @param type the type of substitution
     * @param repairStrategy the repair strategy
     * @param expandArray whether to expand arrays
     */
    public void addSubstitution(String key, Object value, SubstituteValue.TYPE type,
            RepairStrategy repairStrategy, boolean expandArray) {
        processingCache.put(key,
                new ArrayList<>(
                        Arrays.asList(
                                new SubstituteValue(
                                        value,
                                        type,
                                        repairStrategy, expandArray))));
    }

    public List<SubstituteValue> getDeviceEntries() {
        List<String> pathsTargetForDeviceIdentifiers;
        if (mapping.getExtension() != null || mapping.isTransformationAsCode()) {
            pathsTargetForDeviceIdentifiers = new ArrayList<>(Arrays.asList(mapping.getGenericDeviceIdentifier()));
        } else {
            pathsTargetForDeviceIdentifiers = mapping.getPathTargetForDeviceIdentifiers();
        }
        String firstPathTargetForDeviceIdentifiers = pathsTargetForDeviceIdentifiers.size() > 0
                ? pathsTargetForDeviceIdentifiers.get(0)
                : null;
        List<SubstituteValue> deviceEntries = processingCache
                .get(firstPathTargetForDeviceIdentifiers);
        return deviceEntries;
    }

    public List<String> getPathsTargetForDeviceIdentifiers() {
        List<String> pathsTargetForDeviceIdentifiers;
        if (mapping.getExtension() != null || mapping.isTransformationAsCode()) {
            pathsTargetForDeviceIdentifiers = new ArrayList<>(Arrays.asList(mapping.getGenericDeviceIdentifier()));
        } else {
            pathsTargetForDeviceIdentifiers = mapping.getPathTargetForDeviceIdentifiers();
        }
        return pathsTargetForDeviceIdentifiers;
    }

    public Set<String> getPathTargets() {
        return processingCache.keySet();
    }

    public List<SubstituteValue> getFromProcessingCache(String pathTarget) {
        return processingCache.get(pathTarget);
    }

    public Integer getProcessingCacheSize() {
        return processingCache.size();
    }

    // ===== ADAPTER METHODS FOR NEW FOCUSED CONTEXTS =====
    // These methods provide migration path from monolithic ProcessingContext
    // to focused, thread-safe context objects

    /**
     * Creates a RoutingContext from this ProcessingContext.
     * Extracts routing-related fields into an immutable, thread-safe context.
     *
     * @return a new RoutingContext with routing information
     */
    @JsonIgnore
    public RoutingContext getRoutingContext() {
        return RoutingContext.builder()
            .topic(this.topic)
            .clientId(this.clientId)
            .api(this.api)
            .qos(this.qos)
            .resolvedPublishTopic(this.resolvedPublishTopic)
            .tenant(this.tenant)
            .build();
    }






    /**
     * Creates a DeviceContext from this ProcessingContext.
     * Extracts device-related fields into an immutable, thread-safe context.
     *
     * <p><b>Read-only projection:</b> there is no {@code syncFromDeviceContext(...)}
     * method and deliberately so — {@link ProcessingContext} remains the single mutable
     * owner of this state. {@link DeviceContext} is immutable
     * ({@code with*} methods return a new instance), so calling e.g.
     * {@code context.getDeviceContext().withExternalId(...)} does NOT affect this
     * ProcessingContext — the result is silently discarded unless you use it directly
     * (current callers only read from the returned DeviceContext) or assign the relevant
     * field on this ProcessingContext yourself (e.g. {@code context.setExternalId(...)}).
     *
     * @return a new DeviceContext with device information
     */
    @JsonIgnore
    public DeviceContext getDeviceContext() {
        DeviceContext.DeviceContextBuilder builder = DeviceContext.builder()
            .sourceId(this.sourceId)
            .externalId(this.externalId)
            .deviceName(this.deviceName)
            .deviceType(this.deviceType)
            .deviceFragments(this.deviceFragments)
            .deviceGroups(this.deviceGroups);

        // Add alarms if present
        if (this.alarms != null && !this.alarms.isEmpty()) {
            builder.alarms(this.alarms);
        }

        return builder.build();
    }

    // ===== END ADAPTER METHODS =====

    /**
     * Clean up GraalVM resources
     */
    @Override
    public void close() {
        try {
            // Close flow context first (if it holds GraalVM references)
            if (flowContext != null) {
                try {
                    if (flowContext instanceof SmartFunctionContext smartFunctionContext) {
                        smartFunctionContext.persistState();
                    } else {
                        flowContext.clearState();
                    }
                } catch (Exception e) {
                    log.warn("{} - Error clearing flow context state: {}", getTenant(), e.getMessage());
                }
                flowContext = null;
            }

            if (pooledGraalContext != null) {
                // Pooled path: do NOT close the GraalVM Context here.
                // engineReleaseAction (set by AbstractEnrichmentProcessor to call
                // GraalVMContextService.returnContext) will return the context to the
                // pool (or close it if it was killed).
                pooledGraalContext = null;
                graalContext = null;
            } else {
                // Non-pooled path: close the GraalVM Context directly
                if (graalContext != null) {
                    try {
                        graalContext.close();
                        log.debug("{} - Closed GraalVM Context in tenant {}", getTenant(), getTenant());
                    } catch (Exception e) {
                        log.warn("{} - Error closing GraalVM Context: {}", getTenant(), e.getMessage());
                    }
                    graalContext = null;
                }
            }

            // Notify GraalVMContextService that this context slot is freed so it can
            // close a retired Engine once all its in-flight contexts have drained.
            // For the pooled path this also returns the context to the pool.
            if (engineReleaseAction != null) {
                try {
                    engineReleaseAction.run();
                } catch (Exception e) {
                    log.warn("{} - Error in engineReleaseAction: {}", getTenant(), e.getMessage());
                }
                engineReleaseAction = null;
            }
        } catch (Exception e) {
            log.error("{} - Error during ProcessingContext cleanup: {}", getTenant(), e.getMessage(), e);
        }
    }

    /**
     * Clear flow context state
     */
    public void clearGraalVMReferences() {
        close();
    }

    /**
     * The out-of-band fields delivered to Smart Functions and extensions as {@code transportFields}:
     * the broker message key under {@code key} plus the connector's metadata. The key wins on a
     * name clash. Empty if the message carried neither.
     */
    public Map<String, String> buildTransportFields() {
        if (key == null && (transportMetadata == null || transportMetadata.isEmpty())) {
            return java.util.Collections.emptyMap();
        }
        Map<String, String> fields = new java.util.LinkedHashMap<>();
        if (transportMetadata != null) {
            fields.putAll(transportMetadata);
        }
        if (key != null) {
            fields.put(Mapping.CONTEXT_DATA_KEY_NAME, key);
        }
        return fields;
    }

    /**
     * True if the MQTT Service published this message as the will message of a device that disconnected
     * unexpectedly (Pulsar property {@code tx.lastWillMessage}, delivered as transport metadata).
     */
    public boolean isWillMessage() {
        if (transportMetadata == null) {
            return false;
        }
        String value = transportMetadata.get("property." + MQTTServicePulsarClient.PULSAR_PROPERTY_LAST_WILL_MESSAGE);
        return value != null && !"false".equalsIgnoreCase(value.trim());
    }

    /**
     * True if a timeout asked this message to stop, or its thread was interrupted. A send that is cancelled or
     * interrupted can return without recording an error, so the message looks finished although nothing was delivered.
     */
    public boolean wasCancelledOrInterrupted() {
        var wrapper = getProcessingResultWrapper();
        return (wrapper != null && wrapper.getCancellationRequested().get()) || Thread.currentThread().isInterrupted();
    }

    public void addDeduplicationClaim(dynamic.mapper.processor.inbound.MessageDeduplicationService.Claim claim) {
        if (claim != null) {
            deduplicationClaims.add(claim);
        }
    }

    /** Gives back every fingerprint this message recorded, so a retry of it is not dropped as a repeat. */
    public void releaseDeduplicationClaims() {
        deduplicationClaims.forEach(dynamic.mapper.processor.inbound.MessageDeduplicationService.Claim::release);
        deduplicationClaims.clear();
    }
}
