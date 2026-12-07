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

package dynamic.mapper.processor.inbound.processor;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.joda.time.DateTime;
import org.springframework.stereotype.Component;

import com.cumulocity.model.ID;
import com.cumulocity.model.idtype.GId;
import com.cumulocity.rest.representation.AbstractExtensibleRepresentation;
import com.cumulocity.rest.representation.inventory.ManagedObjectRepresentation;
import com.cumulocity.rest.representation.identity.ExternalIDRepresentation;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import dynamic.mapper.core.C8YAgent;
import dynamic.mapper.core.DeviceToClientRegistry;
import dynamic.mapper.core.IdentityResolutionService;
import dynamic.mapper.model.API;
import dynamic.mapper.model.Mapping;
import dynamic.mapper.model.status.MappingStatus;
import dynamic.mapper.processor.ProcessingException;
import dynamic.mapper.model.DynamicMapperRequest;
import dynamic.mapper.processor.runtime.ProcessingContext;
import dynamic.mapper.processor.runtime.ProcessingResultWrapper;
import dynamic.mapper.mapping.MappingService;
import dynamic.mapper.processor.inbound.deserializer.SparkPlugBDeserializer;
import dynamic.mapper.util.Utils;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Component
public class SendInboundProcessor extends BaseProcessor {

    private final C8YAgent c8yAgent;

    private final DeviceToClientRegistry deviceToClientRegistry;

    private final IdentityResolutionService identityResolutionService;

    private final ObjectMapper objectMapper;

    private final MappingService mappingService;

    public SendInboundProcessor(C8YAgent c8yAgent, DeviceToClientRegistry deviceToClientRegistry,
            IdentityResolutionService identityResolutionService, ObjectMapper objectMapper,
            MappingService mappingService) {
        this.c8yAgent = c8yAgent;
        this.deviceToClientRegistry = deviceToClientRegistry;
        this.identityResolutionService = identityResolutionService;
        this.objectMapper = objectMapper;
        this.mappingService = mappingService;
    }

    public void process(ProcessingContext<Object> context) throws Exception {
        String tenant = context.getTenant();
        Mapping mapping = context.getMapping();
        Boolean testing = context.isTesting();

        // Check if processing was cancelled due to timeout
        ProcessingResultWrapper<?> wrapper = context.getProcessingResultWrapper();
        if (wrapper != null && wrapper.getCancellationRequested().get()) {
            log.warn("{} - Processing was cancelled (timeout), skipping SendInboundProcessor for mapping: {}",
                    tenant, mapping.getName());
            return;
        }

        try {
            // Collapse multiple measurement requests into one bulk request.
            bulkMeasurementRequestsIfNeeded(context);
            // Process all requests sequentially. Failures are isolated per-request inside
            // (never thrown from here), so one failing request never skips the rest.
            processAllRequests(context);
            // After all requests are processed, store the SparkPlug B birth fragment if applicable.
            // Deliberately outside the INVENTORY request path so it runs even when the Smart Function
            // emits no INVENTORY object (e.g. emits only a MEASUREMENT, or emits nothing at all).
            storeSparkPlugBBirthMessage(context);
            // Update the sparkPlugB_isActive flag: TRUE for BIRTH/DATA, FALSE for DEATH.
            updateSparkPlugBActiveStatus(context);

            // Commit extension state only for a fully delivered message; on failure the message is
            // redelivered and must not look like a duplicate. A timeout can interrupt a send (createMEAO
            // swallows the interrupt without recording an error), so cancellation counts as a failure too.
            if (!context.hasError() && (wrapper == null || !wrapper.getCancellationRequested().get())
                    && !Thread.currentThread().isInterrupted()) {
                context.runDeferredStateCommit();
            } else {
                context.runDeferredStateRollback();
            }

            // At least one request failed above (recorded via context.addError, not thrown) —
            // bookkeeping mirrors the catch block below, just for isolated per-request failures.
            if (context.hasError() && context.affectsMappingStatus()) {
                MappingStatus mappingStatus = mappingService.getMappingStatus(tenant, mapping);
                mappingStatus.incrementErrors();
                mappingService.increaseAndHandleFailureCount(tenant, mapping, mappingStatus);
            }
        } catch (Exception e) {
            // Reached only for failures outside the per-request loop (e.g. bulk-merge,
            // SparkPlug B birth persistence) — per-request send failures are isolated in
            // processAllRequests and never propagate here.
            String errorMessage = String.format(
                    "%s - Error in SendInboundProcessor: %s for mapping: %s",
                    tenant, mapping.getName(), e.getMessage());
            log.error(errorMessage, e);
            //Don't double wrap ProcessingExceptions
            if(e instanceof ProcessingException)
                context.addError((ProcessingException) e);
            else
                context.addError(new ProcessingException(errorMessage, e));
            context.runDeferredStateRollback();

            if (context.affectsMappingStatus()) {
                MappingStatus mappingStatus = mappingService.getMappingStatus(tenant, mapping);
                mappingStatus.incrementErrors();
                mappingService.increaseAndHandleFailureCount(tenant, mapping, mappingStatus);
            }
            return;
        }
    }

    /**
     * Process all requests sequentially. A failing request is isolated — recorded via
     * {@code request.setError(e)}/{@code context.addError(...)} and swallowed rather than
     * rethrown, so one failing request never aborts the ones after it or skips
     * {@link #createProcessingAlarms}.
     */
    private void processAllRequests(ProcessingContext<Object> context) throws Exception {
        String tenant = context.getTenant();
        // Process each C8Y request
        for (DynamicMapperRequest request : context.getRequests()) {
            try {
                processSingleRequest(context, request);
            } catch (Exception e) {
                // processSingleRequest already recorded the error on the request itself
                // (request.setError(e)); mirror it onto the shared context too so process()'s
                // hasError() check can detect it and update mapping status once, in aggregate.
                if (e instanceof ProcessingException) {
                    context.addError((ProcessingException) e);
                } else {
                    context.addError(new ProcessingException(
                            String.format("%s - Error sending request: %s", tenant, e.getMessage()), e));
                }
            }
        }

        // Create alarms for any processing issues (after all requests are processed)
        createProcessingAlarms(context);
    }

    /**
     * If more than one measurement request exists in the context, merge them into one
     * bulk request with payload shape {"measurements": [...]}.
     */
    private void bulkMeasurementRequestsIfNeeded(ProcessingContext<Object> context) throws ProcessingException {
        List<DynamicMapperRequest> requests = context.getRequests();
        if (requests == null || requests.size() < 2) {
            return;
        }

        List<DynamicMapperRequest> measurementRequests = requests.stream()
                .filter(req -> API.MEASUREMENT.equals(req.getApi()))
                .toList();
        if (measurementRequests.size() <= 1) {
            return;
        }

        final String tenant = context.getTenant();
        final List<Map<String, Object>> combinedMeasurements = new ArrayList<>();
        for (DynamicMapperRequest request : measurementRequests) {
            try {
                Map<String, Object> payloadMap = objectMapper.readValue(
                        request.getRequest(), new TypeReference<Map<String, Object>>() {});
                Object measurements = payloadMap.get("measurements");
                if (measurements instanceof List<?>) {
                    for (Object entry : (List<?>) measurements) {
                        if (entry instanceof Map<?, ?>) {
                            @SuppressWarnings("unchecked")
                            Map<String, Object> measurement = (Map<String, Object>) entry;
                            combinedMeasurements.add(measurement);
                        }
                    }
                } else {
                    combinedMeasurements.add(payloadMap);
                }
            } catch (Exception e) {
                throw new ProcessingException("Failed to parse measurement request for bulk processing", e);
            }
        }

        DynamicMapperRequest template = measurementRequests.get(0);
        Map<String, Object> bulkPayload = new HashMap<>();
        bulkPayload.put("measurements", combinedMeasurements);

        DynamicMapperRequest bulkRequest = DynamicMapperRequest.builder()
                .predecessor(template.getPredecessor())
                .method(template.getMethod())
                .api(API.MEASUREMENT)
                .publishTopic(template.getPublishTopic())
                .retain(template.getRetain())
                .sourceId(template.getSourceId())
                .externalId(template.getExternalId())
                .externalIdType(template.getExternalIdType())
                .pathCumulocity(template.getPathCumulocity())
                .build();

        try {
            bulkRequest.setRequest(objectMapper.writeValueAsString(bulkPayload));
        } catch (Exception e) {
            throw new ProcessingException("Failed to serialize bulk measurement payload", e);
        }

        List<DynamicMapperRequest> mergedRequests = new ArrayList<>();
        boolean bulkInserted = false;
        for (DynamicMapperRequest request : requests) {
            if (API.MEASUREMENT.equals(request.getApi())) {
                if (!bulkInserted) {
                    mergedRequests.add(bulkRequest);
                    bulkInserted = true;
                }
                continue;
            }
            mergedRequests.add(request);
        }
        context.replaceRequests(mergedRequests);

        log.info("{} - Merged {} measurement requests into one bulk request with {} measurements",
                tenant, measurementRequests.size(), combinedMeasurements.size());
    }

    /**
     * Process a single request
     *
     * @param context The processing context
     * @param request The request to process
     */
    private void processSingleRequest(ProcessingContext<Object> context, DynamicMapperRequest request) throws Exception {
        String tenant = context.getTenant();
        Mapping mapping = context.getMapping();

        try {
            // Find the index of this exact request instance in the context. Using
            // List.indexOf() (equals()-based) here would return the first
            // structurally-equal request when two requests carry identical field
            // values (e.g. duplicate fanned-out alarms/events), causing the same
            // entry to be sent twice while a distinct one is silently skipped.
            List<DynamicMapperRequest> allRequests = context.getRequests();
            int requestIndex = -1;
            for (int i = 0; i < allRequests.size(); i++) {
                if (allRequests.get(i) == request) {
                    requestIndex = i;
                    break;
                }
            }
            if (requestIndex == -1) {
                log.warn("{} - Request not found in context", tenant);
                return;
            }

            // Process request based on API type
            if (API.INVENTORY.equals(request.getApi())) {
                processInventoryRequest(context, requestIndex);
            } else {
                processNonInventoryRequest(context, requestIndex);
            }

            // Log if debug is enabled
            if (mapping.getDebug() || context.getServiceConfiguration().getLogPayload()) {
                log.info("{} - Transformed message sent: API: {}, message: {}",
                        tenant, request.getApi(), request.getRequest());
            }

            // Alarms are created after all requests in processAllRequests.

        } catch (Exception e) {
            // Not logged here — see the comment in processAllRequests's catch block; this
            // is rethrown unchanged up to process()'s single logging/handling point.
            request.setError(e);
            throw e;
        }
    }

    /**
     * Process INVENTORY API requests
     */
    private void processInventoryRequest(ProcessingContext<Object> context, int requestIndex) throws Exception {
        String tenant = context.getTenant();
        DynamicMapperRequest request = context.getRequests().get(requestIndex);

        try {
            ID identity = null;
            // Resolve external ID if needed
            if (request.getExternalId() != null) {
                identity = new ID(request.getExternalIdType(), request.getExternalId());
                ExternalIDRepresentation sourceId = c8yAgent.resolveExternalId2GlobalId(tenant, identity,
                        context.isTesting());

                if (sourceId != null) {
                    request.setSourceId(sourceId.getManagedObject().getId().getValue());

                    // Cache the mapping of device to client ID
                    if (!context.isTesting() && context.getClientId() != null
                            && Boolean.TRUE.equals(context.getServiceConfiguration().getDeviceIsolationMQTTServiceEnabled())) {
                        deviceToClientRegistry.addOrUpdateClientRelation(tenant, context.getClientId(),
                                request.getSourceId());
                    }
                }
            }

            // Create or update device
            ManagedObjectRepresentation device = c8yAgent.upsertDevice(tenant, identity, context, requestIndex);

            // Set response and update request
            String response = objectMapper.writeValueAsString(device);
            request.setResponse(response);
            request.setSourceId(device.getId().getValue());
            // Propagate the resolved device ID to context so storeSparkPlugBBirthMessage can use it.
            context.setSourceId(device.getId().getValue());

        } catch (Exception e) {
            request.setError(e);
            throw e;
        }
    }

    /**
     * Process non-INVENTORY API requests (MEASUREMENT, EVENT, ALARM)
     */
    private void processNonInventoryRequest(ProcessingContext<Object> context, int requestIndex) throws Exception {
        String tenant = context.getTenant();
        DynamicMapperRequest request = context.getRequests().get(requestIndex);
        try {
            // Resolve external ID if needed and add source to payload
            if (request.getExternalId() != null) {
                ID identity = new ID(request.getExternalIdType(), request.getExternalId());
                ExternalIDRepresentation sourceId = c8yAgent.resolveExternalId2GlobalId(tenant, identity,
                        context.isTesting());

                if (sourceId != null) {
                    request.setSourceId(sourceId.getManagedObject().getId().getValue());

                    // Add source field to payload JSON — but only for non-MEASUREMENT collection payloads.
                    // MEASUREMENT payloads are already wrapped in { "measurements": [...] } by
                    // FlowResultInboundProcessor, with source.id injected inside each individual
                    // measurement. Adding source at the collection root would create a spurious outer
                    // "source" key that the C8Y API does not expect.
                    String payloadJson = request.getRequest();
                    Map<String, Object> payloadMap = objectMapper.readValue(payloadJson, new TypeReference<Map<String, Object>>() {});
                    if (!payloadMap.containsKey("measurements")) {
                        Map<String, Object> source = new HashMap<>();
                        source.put("id", request.getSourceId());
                        payloadMap.put("source", source);
                        request.setRequest(objectMapper.writeValueAsString(payloadMap));
                    }

                    // Cache the mapping of device to client ID
                    if (!context.isTesting() && context.getClientId() != null
                            && Boolean.TRUE.equals(context.getServiceConfiguration().getDeviceIsolationMQTTServiceEnabled())) {
                        deviceToClientRegistry.addOrUpdateClientRelation(tenant, context.getClientId(),
                                request.getSourceId());
                    }
                } else {
                    // A request without a resolvable source would be rejected by the Cumulocity API
                    // anyway; fail it here with a message that says why. The marker is what the UI
                    // keys its "assume the device exists" dialog on, so it must only appear when the
                    // flag is really off.
                    String reason = context.getMapping().getCreateNonExistingDevice()
                            ? "not found in inventory"
                            : "not found in inventory and createNonExistingDevice is disabled";
                    throw new ProcessingException(String.format(
                            "%s - Cannot send %s request: externalId '%s' (type '%s') %s",
                            tenant, request.getApi(), request.getExternalId(), request.getExternalIdType(),
                            reason));
                }
            }

            if (context.isSendPayload()) {
                if (context.getServiceConfiguration().getLogPayload()) {
                    log.info("{} - Sending {} request to C8Y: externalId={}, payload={}",
                            tenant, request.getApi(), request.getExternalId(), request.getRequest());
                }
                AbstractExtensibleRepresentation meaoResult = c8yAgent.createMEAO(context, requestIndex);
                if (meaoResult != null) {
                    request.setResponse(objectMapper.writeValueAsString(meaoResult));
                }
            }

        } catch (Exception e) {
            // The error belongs to THIS request. getCurrentRequest() is the LAST request of the context,
            // so marking it here flagged an unrelated (often not yet sent) request as failed whenever
            // the failing request was not the last one.
            request.setError(e);
            throw e;
        }
    }

    /**
     * Create alarms for any processing issues
     */
    private void createProcessingAlarms(ProcessingContext<Object> context) {
        String tenant = context.getTenant();

        // A test run raises no processing alarms: the problem is in the test result already, and the
        // source may be a real device (an outbound test's source id comes from the test payload).
        if (context.affectsMappingStatus() && context.getSourceId() != null && !context.getAlarms().isEmpty()) {
            ManagedObjectRepresentation sourceMor = new ManagedObjectRepresentation();
            sourceMor.setId(new GId(context.getSourceId()));

            context.getAlarms().forEach(alarm -> {
                try {
                    c8yAgent.createAlarm("WARNING", alarm, Utils.MAPPER_PROCESSING_ALARM,
                            new DateTime(), sourceMor, tenant);
                } catch (Exception e) {
                    log.warn("{} - Failed to create processing alarm: {}", tenant, e.getMessage());
                }
            });
        }
    }

    /**
     * For SparkPlug B BIRTH messages, persists the alias→metric-definition map as a named
     * fragment on the managed object so that subsequent DATA messages can resolve aliases.
     * <ul>
     *   <li><b>NBIRTH</b> — stored as {@code sparkPlugB_NBIRTH} on the <b>Edge Node</b> MO
     *       (identified by the external ID {@code [Group ID]_[Edge Node ID]}). The MO was just
     *       created/updated by {@code upsertDevice}, so it is guaranteed to exist.</li>
     *   <li><b>DBIRTH</b> — stored as {@code sparkPlugB_DBIRTH_<sparkplugDeviceId>} on the
     *       <b>Edge Node</b> MO (same NODE MO). No separate Device MO is created for DBIRTH.
     *       This allows all DBIRTH alias maps to live on the NODE device.</li>
     * </ul>
     *
     * @param context the current processing context
     */
    @SuppressWarnings("unchecked")
    private void storeSparkPlugBBirthMessage(ProcessingContext<Object> context) {
        if (!dynamic.mapper.model.MappingType.SPARKPLUGB
                .equals(context.getMapping().getMappingType())) {
            return;
        }

        String topic = context.getTopic();
        if (topic == null) {
            return;
        }
        // Topic format: spBv1.0/{group_id}/{message_type}/{edge_node_id}[/{device_id}]
        String[] parts = topic.split("/");
        if (parts.length < 4) {
            return;
        }
        String messageType = parts[2];
        if (!"NBIRTH".equals(messageType) && !"DBIRTH".equals(messageType)) {
            return;
        }

        String tenant = context.getTenant();
        String externalIdType = context.getMapping().getExternalIdType();
        if (externalIdType == null || externalIdType.isEmpty()) {
            externalIdType = "c8y_Serial";
        }

        // C8Y internal ID of the MO where the fragment will be stored
        final String targetDeviceId;
        final String fragmentKey;

        if ("NBIRTH".equals(messageType)) {
            // NBIRTH: store sparkPlugB_NBIRTH on the NODE MO.
            // context.getSourceId() is set when the Smart Function returned an INVENTORY object.
            String resolvedId = context.getSourceId();
            if (resolvedId == null) {
                String externalIdValue = context.liveTestId(parts[1] + "_" + parts[3]); // [Group ID]_[Edge Node ID]
                com.cumulocity.model.ID identity = new com.cumulocity.model.ID(externalIdType, externalIdValue);
                com.cumulocity.rest.representation.identity.ExternalIDRepresentation resolved =
                        c8yAgent.resolveExternalId2GlobalId(tenant, identity, context.isTesting());
                if (resolved != null) {
                    resolvedId = resolved.getManagedObject().getId().getValue();
                    log.debug("{} - storeSparkPlugBBirthMessage: resolved {} → C8Y ID {}",
                            tenant, externalIdValue, resolvedId);
                } else if (Boolean.TRUE.equals(context.getMapping().getCreateNonExistingDevice())) {
                    log.info("{} - storeSparkPlugBBirthMessage: NODE MO for {}/{} does not exist, "
                            + "auto-creating (createNonExistingDevice=true)", tenant, externalIdType, externalIdValue);
                    try {
                        resolvedId = identityResolutionService.getOrCreateDeviceThreadSafe(
                                tenant, externalIdType, externalIdValue, identity, context);
                        if (resolvedId == null) {
                            log.error("{} - storeSparkPlugBBirthMessage: Failed to auto-create NODE device for {}/{}",
                                    tenant, externalIdType, externalIdValue);
                            return;
                        }
                        // Make the new NODE the context's device: the follow-up sparkPlugB_isActive update
                        // reuses context.getSourceId() and would otherwise look the external id up again.
                        context.setSourceId(resolvedId);
                    } catch (Exception e) {
                        log.error("{} - storeSparkPlugBBirthMessage: Exception while auto-creating NODE device for {}/{}: {}",
                                tenant, externalIdType, externalIdValue, e.getMessage());
                        return;
                    }
                } else {
                    log.error("{} - storeSparkPlugBBirthMessage: NODE MO for {} '{}' does not exist and no "
                            + "INVENTORY request was produced by the Smart Function. The '{}' fragment cannot "
                            + "be stored. Configure the Smart Function to return a CumulocityObject with "
                            + "cumulocityType=INVENTORY for NBIRTH messages, or enable createNonExistingDevice.",
                            tenant, externalIdType, externalIdValue, messageType);
                    return;
                }
            }
            targetDeviceId = resolvedId;
            fragmentKey = dynamic.mapper.processor.inbound.deserializer.SparkPlugBDeserializer.SPARKPLUGB_NBIRTH_FRAGMENT;

        } else {
            // DBIRTH: store sparkPlugB_DBIRTH_<sparkplugDeviceId> on the NODE MO.
            // No implicit device creation for DBIRTH — all data lives on the NODE device.
            if (parts.length < 5) {
                log.error("{} - storeSparkPlugBBirthMessage: DBIRTH topic has fewer than 5 levels: {}",
                        tenant, topic);
                return;
            }
            String sparkplugDeviceId = parts[4];
            // Always resolve the NODE's external ID: [Group ID]_[Edge Node ID]
            String nodeExternalIdValue = context.liveTestId(parts[1] + "_" + parts[3]);
            com.cumulocity.model.ID nodeIdentity = new com.cumulocity.model.ID(externalIdType, nodeExternalIdValue);
            com.cumulocity.rest.representation.identity.ExternalIDRepresentation resolved =
                    c8yAgent.resolveExternalId2GlobalId(tenant, nodeIdentity, context.isTesting());
            if (resolved == null) {
                log.error("{} - storeSparkPlugBBirthMessage: NODE MO for {} '{}' not found. "
                        + "Cannot store DBIRTH alias map. Ensure the NBIRTH message has been processed first.",
                        tenant, externalIdType, nodeExternalIdValue);
                return;
            }
            targetDeviceId = resolved.getManagedObject().getId().getValue();
            fragmentKey = dynamic.mapper.processor.inbound.deserializer.SparkPlugBDeserializer
                    .getDbBirthFragmentKey(sparkplugDeviceId);
            log.debug("{} - storeSparkPlugBBirthMessage: DBIRTH for sparkplugDeviceId='{}' → "
                    + "fragment '{}' on NODE MO {}", tenant, sparkplugDeviceId, fragmentKey, targetDeviceId);
        }

        // ── Build the alias→metricDefinition map from the decoded payload ──────────────

        // ── Build the alias→metricDefinition map from the decoded payload ──────────────
        Object payload = context.getPayload();
        if (!(payload instanceof java.util.Map)) {
            return;
        }
        java.util.Map<String, Object> payloadMap = (java.util.Map<String, Object>) payload;
        Object metricsObj = payloadMap.get("metrics");
        if (!(metricsObj instanceof java.util.List)) {
            return;
        }

        // Build alias → {name, dataType} map for efficient alias resolution in NDATA/DDATA
        java.util.Map<Long, java.util.Map<String, Object>> aliasMap = new java.util.LinkedHashMap<>();
        for (Object metricObj : (java.util.List<?>) metricsObj) {
            if (!(metricObj instanceof java.util.Map)) {
                continue;
            }
            java.util.Map<String, Object> metric = (java.util.Map<String, Object>) metricObj;
            Object aliasObj = metric.get("alias");
            Object nameObj = metric.get("name");
            Object dataTypeObj = metric.get("dataType");
            if (aliasObj instanceof Long) {
                java.util.Map<String, Object> def = new java.util.LinkedHashMap<>();
                if (nameObj != null) def.put("name", nameObj);
                if (dataTypeObj != null) def.put("dataType", dataTypeObj);
                aliasMap.put((Long) aliasObj, def);
            }
        }

        log.info("{} - Storing '{}' fragment ({} metric definitions) on MO {} ({})",
                tenant, fragmentKey, aliasMap.size(), targetDeviceId, messageType);
        c8yAgent.storeManagedObjectFragment(tenant, targetDeviceId, fragmentKey,
                aliasMap, context.isTesting());
    }

    /**
     * Updates the isActive fragment on the NODE managed object for the SparkPlug B topic:
     * <ul>
     *   <li><b>NBIRTH / NDATA</b> → {@code sparkPlugB_isActive = true} on NODE MO</li>
     *   <li><b>NDEATH</b>         → {@code sparkPlugB_isActive = false} on NODE MO</li>
     *   <li><b>DBIRTH / DDATA</b> → {@code sparkPlugB_isActive_<deviceId> = true} on NODE MO</li>
     *   <li><b>DDEATH</b>         → {@code sparkPlugB_isActive_<deviceId> = false} on NODE MO</li>
     *   <li>NCMD / DCMD / STATE   — no change</li>
     * </ul>
     * Device-level isActive fragments are always stored on the <b>Edge Node MO</b> (same MO that
     * holds the DBIRTH alias maps), not on a separate device MO.
     */
    private void updateSparkPlugBActiveStatus(ProcessingContext<Object> context) {
        if (!dynamic.mapper.model.MappingType.SPARKPLUGB
                .equals(context.getMapping().getMappingType())) {
            return;
        }

        String topic = context.getTopic();
        if (topic == null) {
            return;
        }
        String[] parts = topic.split("/");
        if (parts.length < 4) {
            return;
        }
        String messageType = parts[2];

        boolean isActive;
        if ("NBIRTH".equals(messageType) || "DBIRTH".equals(messageType)
                || "NDATA".equals(messageType) || "DDATA".equals(messageType)) {
            isActive = true;
        } else if ("NDEATH".equals(messageType) || "DDEATH".equals(messageType)) {
            isActive = false;
        } else {
            // NCMD / DCMD / STATE — not relevant for the active flag
            return;
        }

        String tenant = context.getTenant();
        String externalIdType = context.getMapping().getExternalIdType();
        if (externalIdType == null || externalIdType.isEmpty()) {
            externalIdType = "c8y_Serial";
        }

        boolean isDeviceLevel = "DBIRTH".equals(messageType) || "DDATA".equals(messageType)
                || "DDEATH".equals(messageType);

        if (isDeviceLevel) {
            // Device-level: store sparkPlugB_isActive_<deviceId> on the NODE MO
            if (parts.length < 5) {
                log.warn("{} - updateSparkPlugBActiveStatus: {} topic has fewer than 5 levels: {}",
                        tenant, messageType, topic);
                return;
            }
            String sparkplugDeviceId = parts[4];
            // Resolve the NODE MO: [Group ID]_[Edge Node ID]
            String nodeExternalIdValue = context.liveTestId(parts[1] + "_" + parts[3]);
            ID nodeIdentity = new ID(externalIdType, nodeExternalIdValue);
            ExternalIDRepresentation resolved =
                    c8yAgent.resolveExternalId2GlobalId(tenant, nodeIdentity, context.isTesting());
            if (resolved == null) {
                log.debug("{} - updateSparkPlugBActiveStatus: NODE MO not found for externalId={}, skipping",
                        tenant, nodeExternalIdValue);
                return;
            }
            String nodeMoId = resolved.getManagedObject().getId().getValue();
            String fragmentKey = SparkPlugBDeserializer.getIsActiveFragmentKey(sparkplugDeviceId);
            log.info("{} - Setting {}={} on NODE MO {} (messageType={}, sparkplugDeviceId={})",
                    tenant, fragmentKey, isActive, nodeMoId, messageType, sparkplugDeviceId);
            c8yAgent.storeManagedObjectFragment(tenant, nodeMoId, fragmentKey, isActive, context.isTesting());

        } else {
            // Node-level NBIRTH/NDATA/NDEATH: store sparkPlugB_isActive on the NODE MO.
            // context.getSourceId() is set by processInventoryRequest when the Smart Function
            // returns an INVENTORY object for the NODE — reuse it to avoid an extra lookup.
            String nodeMoId = context.getSourceId();

            if (nodeMoId == null) {
                // Derive NODE external ID from topic: [Group ID]_[Edge Node ID]
                String externalIdValue = context.liveTestId(parts[1] + "_" + parts[3]);
                ID identity = new ID(externalIdType, externalIdValue);
                ExternalIDRepresentation resolved =
                        c8yAgent.resolveExternalId2GlobalId(tenant, identity, context.isTesting());
                if (resolved == null) {
                    log.debug("{} - updateSparkPlugBActiveStatus: no NODE MO found for externalId={}, skipping",
                            tenant, externalIdValue);
                    return;
                }
                nodeMoId = resolved.getManagedObject().getId().getValue();
            }

            log.info("{} - Setting {}={} on NODE MO {} (messageType={})",
                    tenant, SparkPlugBDeserializer.SPARKPLUGB_IS_ACTIVE_FRAGMENT,
                    isActive, nodeMoId, messageType);
            c8yAgent.storeManagedObjectFragment(tenant, nodeMoId,
                    SparkPlugBDeserializer.SPARKPLUGB_IS_ACTIVE_FRAGMENT,
                    isActive, context.isTesting());
        }
    }

}