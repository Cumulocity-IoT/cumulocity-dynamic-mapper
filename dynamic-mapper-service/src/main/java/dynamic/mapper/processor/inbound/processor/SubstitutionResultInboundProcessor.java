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

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.stereotype.Component;

import com.jayway.jsonpath.DocumentContext;
import com.jayway.jsonpath.JsonPath;

import dynamic.mapper.core.C8YAgent;
import dynamic.mapper.core.DeviceToClientRegistry;
import dynamic.mapper.core.IdentityResolutionService;
import dynamic.mapper.model.API;
import dynamic.mapper.model.Mapping;
import dynamic.mapper.model.status.MappingStatus;
import dynamic.mapper.model.Substitution;
import dynamic.mapper.processor.ProcessingException;
import dynamic.mapper.processor.runtime.ProcessingContext;
import dynamic.mapper.model.RepairStrategy;
import dynamic.mapper.processor.model.SubstituteValue;
import dynamic.mapper.processor.model.SubstituteValue.TYPE;
import dynamic.mapper.processor.util.ProcessingResultHelper;
import dynamic.mapper.mapping.MappingService;
import lombok.extern.slf4j.Slf4j;

import com.cumulocity.model.ID;
import com.cumulocity.sdk.client.ProcessingMode;
import com.jayway.jsonpath.PathNotFoundException;

@Slf4j
@Component
public class SubstitutionResultInboundProcessor extends BaseProcessor {

    private final C8YAgent c8yAgent;

    private final MappingService mappingService;

    private final DeviceToClientRegistry deviceToClientRegistry;
    private final IdentityResolutionService identityResolutionService;

    public SubstitutionResultInboundProcessor(C8YAgent c8yAgent, MappingService mappingService,
            DeviceToClientRegistry deviceToClientRegistry, IdentityResolutionService identityResolutionService) {
        this.c8yAgent = c8yAgent;
        this.mappingService = mappingService;
        this.deviceToClientRegistry = deviceToClientRegistry;
        this.identityResolutionService = identityResolutionService;
    }

    public void process(ProcessingContext<Object> context) throws Exception {
        String tenant = context.getTenant();
        Mapping mapping = context.getMapping();
        Boolean testing = context.isTesting();

        try {
            validateProcessingCache(context);
            substituteInTargetAndCreateRequests(context);

            // Check inventory filter condition if specified
            // if (mapping.getFilterInventory() != null &&
            // !mapping.getCreateNonExistingDevice()) {
            if (mapping.getFilterInventory() != null) {
                boolean filterInventory = evaluateInventoryFilter(tenant, mapping.getFilterInventory(),
                        context.getSourceId(), context.isTesting());
                if (context.getSourceId() == null
                        || !filterInventory) {
                    if (mapping.getDebug()) {
                        log.info(
                                "{} - Inbound mapping {}/{} filtered out - inventory filter mismatch: filter={}, sourceId={}, result={}",
                                tenant, mapping.getName(), mapping.getIdentifier(),
                                mapping.getFilterInventory(), context.getSourceId(), filterInventory);
                    }
                    context.setIgnoreFurtherProcessing(true);
                }
            }
        } catch (Exception e) {
            String errorMessage = String.format("Tenant %s - Error in substitution processor for mapping: %s: %s",
                    tenant, mapping.getName(), e.getMessage());
            log.error(errorMessage, e);
            if (context.getErrors().isEmpty()) {
                context.addError(new ProcessingException(errorMessage, e));
            }

            if (context.affectsMappingStatus()) {
                MappingStatus mappingStatus = mappingService.getMappingStatus(tenant, mapping);
                mappingStatus.incrementErrors();
                mappingService.increaseAndHandleFailureCount(tenant, mapping, mappingStatus);
            }
        }

    }

    /**
     * Perform substitution and create C8Y requests
     */
    private void substituteInTargetAndCreateRequests(ProcessingContext<Object> context)
            throws Exception {
        Mapping mapping = context.getMapping();

        if (mapping.getTargetTemplate() == null || mapping.getTargetTemplate().trim().isEmpty()) {
            log.warn("No target template defined for mapping: {}", mapping.getName());
            return;
        }

        String targetTemplate = mapping.getTargetTemplate();
        Map<String, List<SubstituteValue>> processingCache = context.getProcessingCache();

        if (processingCache == null || processingCache.isEmpty()) {
            log.debug("Processing cache is empty for mapping: {}", mapping.getName());
            // Create single request with original template
            ProcessingResultHelper.createAndAddDynamicMapperRequest(context, targetTemplate, null, mapping);
            return;
        }

        // Determine cardinality based on expandArray values
        List<SubstituteValue> deviceEntries = context.getDeviceEntries();
        int cardinality = deviceEntries.size();
        log.debug("Determined cardinality: {} for mapping: {}", cardinality, mapping.getName());

        for (int i = 0; i < cardinality; i++) {
            try {
                getBuildProcessingContext(context, deviceEntries.get(i),
                        i, deviceEntries.size());
                log.debug("Created request {} of {} for mapping: {}", i + 1, cardinality, mapping.getName());
            } catch (Exception e) {
                String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                // One line here: the exception is rethrown and logged with its stack by the caller.
                log.error("Failed to create request {} of {} for mapping {}: {}", i + 1, cardinality,
                        mapping.getName(), msg);
                context.addError(new ProcessingException(msg, e));

                if (!context.isNeedsRepair()) {
                    throw e;
                }
            }
        }

    }

    private void prepareAndSubstituteInPayload(ProcessingContext<Object> context, DocumentContext payloadTarget,
            String pathTarget, SubstituteValue substitute) throws ProcessingException {
        Mapping mapping = context.getMapping();
        String tenant = context.getTenant();

        if ((Mapping.TOKEN_IDENTITY + ".externalId").equals(pathTarget)) {
            if (substitute.getValue() == null) {
                throw new IllegalArgumentException("External ID substitution produced null value");
            }
            // In a live test the external ID is prefixed so the test device is never the real one.
            String externalId = context.liveTestId(substitute.getValue().toString());
            context.setExternalId(externalId);
            ID identity = new ID(mapping.getExternalIdType(), externalId);
            SubstituteValue sourceId = new SubstituteValue(null,
                    TYPE.TEXTUAL, RepairStrategy.CREATE_IF_MISSING, false);
            if (!context.getApi().equals(API.INVENTORY)) {
                var resolvedSourceId = c8yAgent.resolveExternalId2GlobalId(tenant, identity, context.isTesting());
                if (resolvedSourceId == null) {
                    if (mapping.getCreateNonExistingDevice()) {
                        try {
                            String createdOrResolvedId = identityResolutionService.getOrCreateDeviceThreadSafe(
                                    tenant,
                                    identity.getType(),
                                    externalId,
                                    identity,
                                    context);
                            sourceId.setValue(createdOrResolvedId);
                        } catch (Exception e) {
                            throw new ProcessingException(
                                    String.format("Failed to resolve/create implicit device for externalId '%s' (type '%s')",
                                            externalId, identity.getType()),
                                    e);
                        }
                    }
                } else {
                    String resolvedId = resolvedSourceId.getManagedObject().getId().getValue();
                    // A Live Test only writes to devices the mapper created for testing.
                    c8yAgent.assertLiveTestMayUse(tenant, context, resolvedId);
                    sourceId.setValue(resolvedId);
                }

                if (sourceId.getValue() == null) {
                    // The "createNonExistingDevice is disabled" marker is what the UI keys its
                    // "assume the device exists" dialog on, so it must only appear when the flag is
                    // really off — otherwise confirming the dialog could never resolve the failure.
                    String reason = mapping.getCreateNonExistingDevice()
                            ? "creating the implicit device failed"
                            : "device not found in inventory and createNonExistingDevice is disabled";
                    throw new ProcessingException(
                            String.format("Device resolution failed for externalId '%s' (type '%s'): %s",
                                    externalId, identity.getType(), reason));
                }

                SubstituteValue.substituteValueInPayload(sourceId, payloadTarget,
                        mapping.transformGenericPath2C8YPath(pathTarget));
                context.setSourceId(sourceId.getValue().toString());
                // DO NOT REMOVE DeviceIsolationMQTTService feature
                // cache the mapping of device to client ID
                if (!context.isTesting() && context.getClientId() != null
                        && context.getServiceConfiguration().getDeviceIsolationMQTTServiceEnabled()) {
                    deviceToClientRegistry.addOrUpdateClientRelation(tenant,
                            context.getClientId(),
                            sourceId.getValue().toString());
                }
                substitute.setRepairStrategy(RepairStrategy.CREATE_IF_MISSING);
            }
        } else if ((Mapping.TOKEN_IDENTITY + ".c8ySourceId").equals(pathTarget)) {
            if (context.getTestExternalIdPrefix() != null) {
                throw new ProcessingException(ProcessingContext.LIVE_TEST_C8Y_ID_ERROR);
            }
            SubstituteValue sourceId = new SubstituteValue(substitute.getValue(),
                    TYPE.TEXTUAL, RepairStrategy.CREATE_IF_MISSING, false);
            // in this case the device needs to exists beforehand
            SubstituteValue.substituteValueInPayload(sourceId, payloadTarget,
                    mapping.transformGenericPath2C8YPath(pathTarget));
            context.setSourceId(sourceId.getValue().toString());
            // DO NOT REMOVE DeviceIsolationMQTTService feature
            // cache the mapping of device to client ID
            if (!context.isTesting() && context.getClientId() != null && context.getServiceConfiguration().getDeviceIsolationMQTTServiceEnabled()) {
                deviceToClientRegistry.addOrUpdateClientRelation(tenant,
                        context.getClientId(),
                        sourceId.getValue().toString());
            }
            substitute.setRepairStrategy(RepairStrategy.CREATE_IF_MISSING);
        } else if ((Mapping.TOKEN_CONTEXT_DATA + ".api").equals(pathTarget)) {
            context.setApi(API.fromString((String) substitute.getValue()));
        } else if ((Mapping.TOKEN_CONTEXT_DATA + ".attachmentName").equals(pathTarget)) {
            context.getBinaryInfo().setName((String) substitute.getValue());
        } else if ((Mapping.TOKEN_CONTEXT_DATA + ".attachmentType").equals(pathTarget)) {
            context.getBinaryInfo().setType((String) substitute.getValue());
        } else if ((Mapping.TOKEN_CONTEXT_DATA + ".attachmentData").equals(pathTarget)) {
            context.getBinaryInfo().setData((String) substitute.getValue());
        } else if ((Mapping.TOKEN_CONTEXT_DATA + ".processingMode").equals(pathTarget)) {
            context.setProcessingMode(ProcessingMode.parse((String) substitute.getValue()));
        } else if ((Mapping.TOKEN_CONTEXT_DATA + ".retain").equals(pathTarget)) {
            context.setRetain((boolean) substitute.getValue());
        } else if ((Mapping.TOKEN_CONTEXT_DATA + ".deviceName").equals(pathTarget)) {
            context.setDeviceName((String) substitute.getValue());
        } else if ((Mapping.TOKEN_CONTEXT_DATA + ".deviceType").equals(pathTarget)) {
            context.setDeviceType((String) substitute.getValue());
        } else if ((Mapping.TOKEN_CONTEXT_DATA).equals(pathTarget)) {
            // Handle the case where substitute.value is a Map containing context data keys
            if (substitute.getValue() instanceof Map) {
                @SuppressWarnings("unchecked")
                Map<String, Object> contextDataMap = (Map<String, Object>) substitute.getValue();

                // Process each key in the map
                for (Map.Entry<String, Object> entry : contextDataMap.entrySet()) {
                    String key = entry.getKey();
                    Object value = entry.getValue();

                    switch (key) {
                        case "api":
                            if (value instanceof String) {
                                context.setApi(API.fromString((String) value));
                            }
                            break;
                        case "attachmentName":
                            if (value instanceof String) {
                                context.getBinaryInfo().setName((String) value);
                            }
                            break;
                        case "attachmentType":
                            if (value instanceof String) {
                                context.getBinaryInfo().setType((String) value);
                            }
                            break;
                        case "attachmentData":
                            if (value instanceof String) {
                                context.getBinaryInfo().setData((String) value);
                            }
                            break;
                        case "processingMode":
                            if (value instanceof String) {
                                context.setProcessingMode(ProcessingMode.parse((String) value));
                            }
                            break;
                        case "deviceName":
                            if (value instanceof String) {
                                context.setDeviceName((String) value);
                            }
                            break;
                        case "deviceType":
                            if (value instanceof String) {
                                context.setDeviceType((String) value);
                            }
                            break;
                        default:
                            // Handle unknown keys - you might want to log a warning or ignore
                            // Optional: log.warn("Unknown context data key: {}", key);
                            break;
                    }
                }
            }
        } else {
            SubstituteValue.substituteValueInPayload(substitute, payloadTarget, pathTarget);
        }
    }

    /**
     * Look up the configured {@link Substitution} that writes to {@code pathTarget}.
     * Returns {@code null} for mappings that have no substitution list at all
     * (Smart Functions, Java extensions, internal protobuf), where the
     * {@link SubstituteValue}s are produced in code instead.
     */
    private static Substitution findSubstitution(Mapping mapping, String pathTarget) {
        if (mapping.getSubstitutions() == null) {
            return null;
        }
        return Arrays.stream(mapping.getSubstitutions())
                .filter(s -> pathTarget.equals(s.getPathTarget()))
                .findFirst()
                .orElse(null);
    }

    /**
     * The {@link RepairStrategy} declared on the mapping for {@code pathTarget}, or
     * {@link RepairStrategy#DEFAULT} when the mapping has no matching substitution.
     */
    private static RepairStrategy declaredRepairStrategy(Mapping mapping, String pathTarget) {
        Substitution substitution = findSubstitution(mapping, pathTarget);
        if (substitution == null || substitution.getRepairStrategy() == null) {
            return RepairStrategy.DEFAULT;
        }
        return substitution.getRepairStrategy();
    }

    private ProcessingContext<Object> getBuildProcessingContext(ProcessingContext<Object> context,
            SubstituteValue device, int finalI,
            int size) throws ProcessingException {
        Set<String> pathTargets = context.getPathTargets();
        Mapping mapping = context.getMapping();
        String tenant = context.getTenant();
        DocumentContext payloadTarget = JsonPath.parse(mapping.getTargetTemplate());
        for (String pathTarget : pathTargets) {
            SubstituteValue substitute;
            List<SubstituteValue> pathTargetSubstitute = context.getFromProcessingCache(pathTarget);
            if (finalI < pathTargetSubstitute.size()) {
                substitute = pathTargetSubstitute.get(finalI).clone();
            } else if (pathTargetSubstitute.size() == 1) {
                // This pathTarget only ever produced a single cached value (it wasn't itself
                // expanded into an array), but another pathTarget's expandArray drove a higher
                // cardinality — reuse that single value for every output. (With exactly one
                // cached value, "first" and "last" are the same element, so no repairStrategy
                // branching is needed here.)
                substitute = pathTargetSubstitute.get(0).clone();
                log.debug(
                        "{} - Broadcasting single cached value of pathTarget: '{}' to request {}, repairStrategy: '{}'.",
                        tenant, pathTarget, finalI, substitute.repairStrategy);
            } else {
                // This pathTarget produced fewer values than the cardinality of the message and
                // cannot be broadcast either (0 values, or 2 values for a cardinality of 3). The
                // declared repairStrategy decides what happens to the target node — IGNORE keeps
                // whatever the target template already holds, REMOVE_IF_MISSING_OR_NULL deletes
                // it. For DEFAULT/CREATE_IF_MISSING there is nothing sensible to write, so the
                // "NOT_DEFINED" marker is kept as before to make the gap visible in the result.
                RepairStrategy declared = declaredRepairStrategy(mapping, pathTarget);
                if (RepairStrategy.IGNORE.equals(declared)
                        || RepairStrategy.REMOVE_IF_MISSING_OR_NULL.equals(declared)) {
                    substitute = new SubstituteValue(null, TYPE.IGNORE, declared, false);
                } else {
                    substitute = new SubstituteValue("NOT_DEFINED", TYPE.TEXTUAL, RepairStrategy.DEFAULT, false);
                }
                if (finalI == pathTargetSubstitute.size()) {
                    // Once per pathTarget, so test results show the gap without one line per request.
                    context.getWarnings().add(String.format(
                            "Target '%s' has %d value(s) but %d request(s) are created; the remaining"
                                    + " request(s) use repairStrategy '%s'",
                            pathTarget, pathTargetSubstitute.size(), size, declared));
                }
                log.warn(
                        "{} - Mapping '{}' has only {} value(s) cached for pathTarget: '{}' but a cardinality of {};"
                                + " applying repairStrategy: '{}' for request {}.",
                        tenant, mapping.getName(), pathTargetSubstitute.size(), pathTarget, size,
                        substitute.repairStrategy, finalI);
            }

            try {
                prepareAndSubstituteInPayload(context, payloadTarget, pathTarget, substitute);
            } catch (Exception e) {
                Substitution matchedSub = findSubstitution(mapping, pathTarget);
                String pathSource = matchedSub != null ? matchedSub.getPathSource() : "unknown";
                boolean alreadyCreateIfMissing = matchedSub != null
                        && RepairStrategy.CREATE_IF_MISSING.equals(matchedSub.getRepairStrategy());
                if (!alreadyCreateIfMissing && e instanceof PathNotFoundException) {
                    context.getLogs().add(
                            "WARNING: Hint: set repairStrategy to 'CREATE_IF_MISSING' on substitution"
                            + " [pathSource='" + pathSource + "' -> pathTarget='" + pathTarget + "']"
                            + " to create the missing path automatically.");
                }
                throw new ProcessingException(
                        String.format("Substitution [pathSource='%s' -> pathTarget='%s']: %s in target template: %s",
                                pathSource, pathTarget, e.getMessage(), mapping.getTargetTemplate()),
                        e);
            }
        }
        ProcessingResultHelper.createAndAddDynamicMapperRequest(context, payloadTarget.jsonString(), null, mapping);
        if (context.getMapping().getDebug() || context.getServiceConfiguration().getLogPayload()) {
            log.info("{} - Transformed message sent: API: {}, numberDevices: {}, message: {}", tenant,
                    context.getApi(),
                    size,
                    payloadTarget.jsonString());
        }
        return context;
    }

}
