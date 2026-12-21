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

package dynamic.mapper.processor.outbound.processor;

import java.util.HashMap;
import java.util.Map;

import org.springframework.stereotype.Component;

import dynamic.mapper.core.C8YAgent;

import dynamic.mapper.model.Direction;
import dynamic.mapper.model.extension.ExtensionEntry;
import dynamic.mapper.model.Mapping;
import dynamic.mapper.model.status.MappingStatus;
import dynamic.mapper.processor.AbstractExtensibleProcessor;
import dynamic.mapper.processor.ProcessingException;
import dynamic.mapper.processor.extension.ProcessorExtensionOutbound;
import dynamic.mapper.processor.flow.FlowStateStore;
import dynamic.mapper.processor.flow.JavaExtensionContextImpl;
import dynamic.mapper.processor.model.JavaExtensionContext;
import dynamic.mapper.processor.model.DeviceMessage;
import dynamic.mapper.processor.model.Message;
import dynamic.mapper.processor.runtime.ProcessingContext;
import dynamic.mapper.model.TransformationType;
import dynamic.mapper.core.ExtensionInboundRegistry;
import dynamic.mapper.mapping.MappingService;
import dynamic.mapper.processor.inbound.MessageDeduplicationService;
import lombok.extern.slf4j.Slf4j;

/**
 * Outbound extensible processor that delegates processing to external Java extensions.
 * Used when mappings are configured with extension-based processing for outbound direction.
 *
 * Only supports EXTENSION_JAVA transformation type:
 * - EXTENSION_JAVA: Calls ProcessorExtensionOutbound.onMessage() to prepare outbound requests (Smart Java Function pattern)
 *
 * Any other transformation type will result in a ProcessingException being thrown.
 * The extension prepares requests which are then sent by SendOutboundProcessor.
 */
@Slf4j
@Component
public class ExtensibleOutboundProcessor extends AbstractExtensibleProcessor<Object> {

    private final FlowStateStore flowStateStore;

    private final C8YAgent c8yAgent;

    private final MessageDeduplicationService deduplication;

    public ExtensibleOutboundProcessor(
            MappingService mappingService,
            ExtensionInboundRegistry extensionInboundRegistry,
            FlowStateStore flowStateStore) {
        this(mappingService, extensionInboundRegistry, flowStateStore, null, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public ExtensibleOutboundProcessor(
            MappingService mappingService,
            ExtensionInboundRegistry extensionInboundRegistry,
            FlowStateStore flowStateStore,
            C8YAgent c8yAgent,
            @org.springframework.context.annotation.Lazy
            MessageDeduplicationService deduplication) {
        super(mappingService, extensionInboundRegistry);
        this.flowStateStore = flowStateStore;
        this.c8yAgent = c8yAgent;
        this.deduplication = deduplication;
    }

    @Override
    protected void processWithExtension(ProcessingContext<Object> context)
            throws ProcessingException {
        String tenant = context.getTenant();
        Mapping mapping = context.getMapping();
        ExtensionEntry extensionEntry = mapping.getExtension();

        // Validate direction
        validateExtensionDirection(tenant, extensionEntry, Direction.OUTBOUND);

        // Check transformation type - only EXTENSION_JAVA is supported
        TransformationType transformationType = mapping.getTransformationType();

        if (transformationType == TransformationType.EXTENSION_JAVA) {
            // Complete processing with connector access (Smart Java Function pattern)
            processWithExtensionOutboundImpl(context, tenant, extensionEntry);
        } else {
            // Invalid transformation type for extension processing
            String errorMsg = String.format(
                "%s - Invalid transformation type '%s' for extension processing. " +
                "Expected EXTENSION_JAVA for mapping '%s' with extension '%s'. " +
                "Note: EXTENSION_SOURCE (substitution-based pattern) has been removed.",
                tenant, transformationType, mapping.getName(), extensionEntry.getExtensionName());
            log.error(errorMsg);
            throw new ProcessingException(errorMsg);
        }
    }

    /**
     * Process using ProcessorExtensionOutbound to prepare outbound requests.
     * The actual sending is handled by SendOutboundProcessor.
     * Uses the SMART Java Function pattern (return-value based).
     */
    @SuppressWarnings({"rawtypes", "unchecked"})
    private void processWithExtensionOutboundImpl(ProcessingContext<Object> context,
                                             String tenant,
                                             ExtensionEntry extensionEntry)
            throws ProcessingException {
        // Get the extension from registry (same pattern as inbound)
        ProcessorExtensionOutbound extension = getProcessorExtensionOutbound(tenant, extensionEntry);

        try {
            // Process using return-value based pattern
            // 1. Create Message wrapper
            Message<Object> message = Message.from(context);

            // 2. Create JavaExtensionContext
            // Note: For outbound, C8YAgent is typically not needed, but we provide it for consistency
            // A test run neither reads nor overwrites the state production traffic keeps for this mapping.
            boolean isolateState = !context.affectsMappingStatus();
            Map<String, Object> initialState = isolateState
                    ? new HashMap<String, Object>()
                    : flowStateStore.loadState(tenant, context.getMapping().getIdentifier());
            JavaExtensionContextImpl prepContext = new JavaExtensionContextImpl(
                context.getFlowContext(),
                c8yAgent, // for getManagedObjectAsMap: an outbound message carries the internal id of its device
                tenant,
                context.isTesting(),
                context.getMapping(),
                context,
                isolateState ? null : flowStateStore,
                initialState,
                duplicateCheck(deduplication, context, tenant, isolateState)
            );

            // The enrichment step resolved the external id of the device; the extension reads it from its context
            prepContext.setExternalId(context.getExternalId());

            // 3. Call new pattern method
            DeviceMessage[] results;
            try {
                results = extension.onMessage(message, prepContext);
            } catch (Throwable t) {
                // A group the extension took before it failed would otherwise be lost with the failed message
                prepContext.restoreCollectedGroups();
                throw t;
            }

            // 4. Store results in context for processing by ExtensibleResultOutboundProcessor
            if (results != null && results.length > 0) {
                log.debug("{} - Extension returned {} DeviceMessage(s)", tenant, results.length);
                context.setExtensionResult(results);
                // Returning normally does not mean the publish succeeded: commit the state after
                // sending, so a redelivery after a failure is not treated as a duplicate.
                context.setDeferredStateCommit(prepContext::persistNativeState);
            context.setDeferredStateRollback(prepContext::restoreCollectedGroups);
            } else {
                String errorMsg = String.format(
                    "%s - Extension '%s' (class: %s) onMessage() returned null or empty array - nothing to publish, ignoring",
                    tenant, extensionEntry.getEventName(), extensionEntry.getFqnClassName());
                log.info(errorMsg);
                // An empty result means "nothing to do" (e.g. deduplication), as for Smart Functions; not a failure.
                // Nothing is published, so deduplication extensions record what they saw right away.
                prepContext.persistNativeState();
                context.setIgnoreFurtherProcessing(true);
            }

        } catch (ProcessingException e) {
            throw e;
        } catch (AbstractMethodError e) {
            String message = String.format(
                "%s - Extension '%s' (class: %s) is incompatible with the current interface. " +
                "The extension JAR was compiled against an older version of ProcessorExtensionOutbound " +
                "whose onMessage() signature has changed. " +
                "Please recompile the extension against the current dynamic-mapper-service JAR and redeploy it.",
                tenant,
                extensionEntry.getEventName(),
                extensionEntry.getFqnClassName());
            log.error(message, e);
            throw new ProcessingException(message, e);
        } catch (LinkageError e) {
            // e.g. NoClassDefFoundError when the extension jar was replaced or deleted while processing
            String message = String.format("%s - Extension '%s' (class: %s) failed with a class loading error: %s",
                tenant, extensionEntry.getEventName(), extensionEntry.getFqnClassName(), e);
            log.error(message, e);
            throw new ProcessingException(message, e);
        } catch (Exception e) {
            String message = String.format(
                    "Tenant %s - Error in outbound extension processing: %s",
                    tenant, e.getMessage());
            log.error(message, e);
            throw new ProcessingException(message, e);
        }
    }

    private void validateExtensionDirection(String tenant, ExtensionEntry extension, Direction expectedDirection)
            throws ProcessingException {
        Direction extensionDirection = extension.getDirection();

        if (extensionDirection != Direction.UNSPECIFIED && extensionDirection != expectedDirection) {
            String message = String.format(
                    "Tenant %s - Extension %s:%s has direction %s but is being used in %s processing",
                    tenant,
                    extension.getExtensionName(),
                    extension.getEventName(),
                    extensionDirection,
                    expectedDirection);
            log.error(message);
            throw new ProcessingException(message);
        }
    }

    @Override
    protected void handleProcessingError(
            Exception e,
            ProcessingContext<Object> context,
            String tenant,
            Mapping mapping,
            Boolean testing) {
        log.error("{} - Error in extensible outbound processor for mapping: {}",
                tenant, context.getMapping().getName(), e);

        if (e instanceof ProcessingException) {
            context.addError((ProcessingException) e);
        } else {
            context.addError(new ProcessingException("Extensible outbound processing failed: " + e.getMessage(), e));
        }

        if (context.affectsMappingStatus()) {
            MappingStatus mappingStatus = mappingService.getMappingStatus(tenant, mapping);
            mappingStatus.incrementErrors();
            mappingService.increaseAndHandleFailureCount(tenant, mapping, mappingStatus);
        }
    }
}
