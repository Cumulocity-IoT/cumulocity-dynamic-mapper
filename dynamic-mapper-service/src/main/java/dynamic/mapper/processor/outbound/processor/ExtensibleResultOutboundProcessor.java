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

import java.nio.charset.StandardCharsets;

import org.springframework.stereotype.Component;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import dynamic.mapper.core.C8YAgent;
import dynamic.mapper.model.API;
import dynamic.mapper.model.Mapping;
import dynamic.mapper.model.status.MappingStatus;
import dynamic.mapper.processor.AbstractExtensibleResultProcessor;
import dynamic.mapper.processor.ProcessingException;
import dynamic.mapper.processor.model.DeviceMessage;
import dynamic.mapper.model.DynamicMapperRequest;
import dynamic.mapper.processor.runtime.OutputCollector;
import dynamic.mapper.processor.runtime.ProcessingContext;
import dynamic.mapper.processor.runtime.RoutingContext;
import dynamic.mapper.processor.model.CumulocityType;
import dynamic.mapper.processor.util.CustomRoute;
import dynamic.mapper.processor.util.OutboundRawPayload;
import dynamic.mapper.processor.util.OutboundRequestFinalizer;
import dynamic.mapper.processor.util.ProcessingResultHelper;
import dynamic.mapper.mapping.MappingService;
import lombok.extern.slf4j.Slf4j;

/**
 * Processes results from outbound Java Extensions (ProcessorExtensionOutbound).
 *
 * <p>This processor converts DeviceMessage[] returned by extensions into
 * DynamicMapperRequest[] for execution by SendOutboundProcessor. It handles:</p>
 * <ul>
 *   <li>Topic resolution</li>
 *   <li>Payload serialization</li>
 *   <li>Transport fields (e.g., Kafka keys)</li>
 *   <li>Retain flags</li>
 * </ul>
 *
 * <p>Follows the same pattern as FlowResultOutboundProcessor for consistency.</p>
 *
 * @see DeviceMessage
 * @see DynamicMapperRequest
 * @see dynamic.mapper.processor.extension.ProcessorExtensionOutbound
 */
@Slf4j
@Component
public class ExtensibleResultOutboundProcessor extends AbstractExtensibleResultProcessor {

    public ExtensibleResultOutboundProcessor(
            MappingService mappingService,
            C8YAgent c8yAgent,
            ObjectMapper objectMapper) {
        super(mappingService, objectMapper, c8yAgent);
    }

    @Override
    protected void processExtensionResults(
            RoutingContext routing,
            OutputCollector output,
            ProcessingContext<?> context) throws ProcessingException {
        // Extension results are stored in context by ExtensibleOutboundProcessor
        Object extensionResult = context.getExtensionResult();
        String tenant = routing.getTenant();

        if (extensionResult == null) {
            log.debug("{} - No extension result available, skipping extension result processing", tenant);
            context.setIgnoreFurtherProcessing(true);
            return;
        }

        if (!(extensionResult instanceof DeviceMessage[])) {
            log.warn("{} - Extension result is not DeviceMessage[], skipping", tenant);
            context.setIgnoreFurtherProcessing(true);
            return;
        }

        DeviceMessage[] results = (DeviceMessage[]) extensionResult;

        if (results.length == 0) {
            log.info("{} - Extension result is empty, skipping processing", tenant);
            context.setIgnoreFurtherProcessing(true);
            return;
        }

        // Set resolved publish topic from mapping as fallback
        // Extensions can override this by setting topic in DeviceMessage
        Mapping mapping = context.getMapping();
        if (mapping.getPublishTopic() != null && !mapping.getPublishTopic().isEmpty()) {
            context.setResolvedPublishTopic(mapping.getPublishTopic());
            log.debug("{} - Set resolved publish topic from mapping: {}", tenant, mapping.getPublishTopic());
        }

        // Process each DeviceMessage using thread-safe output collector
        for (DeviceMessage deviceMsg : results) {
            processDeviceMessage(deviceMsg, output, context);
        }

        if (output.getRequests().isEmpty()) {
            log.info("{} - No requests generated from extension result", tenant);
            context.setIgnoreFurtherProcessing(true);
        } else {
            log.info("{} - Generated {} requests from extension result{}", tenant, output.getRequests().size(),
                    CustomRoute.summary(output.getRequests()));
        }
    }

    @Override
    protected void handleProcessingError(Exception e, ProcessingContext<?> context, String tenant, Mapping mapping) {
        String location = describeJsLocation(e);
        String errorMessage = String.format(
                "Tenant %s - Error in ExtensibleResultOutboundProcessor for mapping %s: %s%s",
                tenant, mapping.getName(), e.getMessage(), location);
        log.error(errorMessage, e);

        context.addError(new ProcessingException(errorMessage, e));
        if (context.affectsMappingStatus()) {
            MappingStatus mappingStatus = mappingService.getMappingStatus(tenant, mapping);
            mappingStatus.incrementErrors();
            mappingService.increaseAndHandleFailureCount(tenant, mapping, mappingStatus);
        }
    }

    /**
     * NEW: Process a single DeviceMessage using OutputCollector.
     *
     * <p>This method handles:</p>
     * <ul>
     *   <li>Topic determination (from message or context)</li>
     *   <li>Payload serialization</li>
     *   <li>Transport fields extraction</li>
     *   <li>Retain flag handling</li>
     * </ul>
     *
     * @param deviceMsg The DeviceMessage to process
     * @param output Thread-safe output collector
     * @param context The processing context
     * @throws ProcessingException if processing fails
     */
    private void processDeviceMessage(DeviceMessage deviceMsg, OutputCollector output,
                                     ProcessingContext<?> context) throws ProcessingException {

        String tenant = context.getTenant();

        try {
            // Check if sourceId is explicitly set in DeviceMessage
            if (deviceMsg.getSourceId() != null && !deviceMsg.getSourceId().isEmpty()) {
                context.setSourceId(deviceMsg.getSourceId());
                log.debug("{} - Using explicit sourceId from DeviceMessage: {}", tenant, deviceMsg.getSourceId());
            }

            // A raw payload (text, or bytes) is sent as is and never routed to a Cumulocity API
            OutboundRawPayload.Raw raw = OutboundRawPayload.resolve(deviceMsg, objectMapper, true);

            // Custom routing: the topic is the path of a tenant-local microservice; no device is resolved
            if (raw == null && CumulocityType.CUSTOM.equals(deviceMsg.getCumulocityType())) {
                DynamicMapperRequest customRequest = CustomRoute.request(deviceMsg.getTopic(),
                        "DeviceMessage.topic", deviceMsg.getAction(), deviceMsg.getPayload(), objectMapper);
                output.addRequest(customRequest);
                log.debug("{} - Created CUSTOM route request from DeviceMessage: path={}, method={}",
                        tenant, customRequest.getPathCumulocity(), customRequest.getMethod());
                return;
            }

            // Determine the publish topic (from message or context)
            String publishTopic = deviceMsg.getTopic();
            if (publishTopic == null || publishTopic.isEmpty()) {
                publishTopic = context.getResolvedPublishTopic();
            }

            // Serialize payload if needed
            String payloadString = raw != null ? raw.text() : serializePayload(deviceMsg.getPayload());

            // Same API derivation as the Smart Function path: cumulocityType first, then the topic.
            API api = raw != null ? null : OutboundRequestFinalizer.deriveApi(deviceMsg.getCumulocityType(), publishTopic);

            // Build the request for outbound publishing. The method is required by the webhook
            // connector (it switches on it), so it is always set; the action defaults to POST.
            DynamicMapperRequest request = DynamicMapperRequest.builder()
                    .predecessor(context.getCurrentRequest() != null
                            ? context.getCurrentRequest().getPredecessor()
                            : -1)
                    .method(ProcessingResultHelper.mapActionToRequestMethod(deviceMsg.getAction()))
                    .api(api)
                    .publishTopic(publishTopic)
                    .retain(deviceMsg.getRetain())
                    .sourceId(context.getSourceId())
                    .externalIdType(context.getMapping().getExternalIdType())
                    .externalId(context.getExternalId())
                    .request(payloadString)
                    .binaryPayload(raw != null ? raw.bytes() : null)
                    .contentType(raw != null ? raw.contentType() : deviceMsg.getContentType())
                    .rawPayload(raw != null)
                    .build();
            if (api != null) {
                // Source identifier in the body and the device ID in the path for PUT/PATCH/DELETE.
                OutboundRequestFinalizer.finalizeRequest(request, context.getSourceId(), payloadString, tenant,
                        objectMapper);
                // Never enqueue a request the finalizer rejected: the webhook would fall back to the
                // collection path (e.g. DELETE /event/events).
                OutboundRequestFinalizer.throwIfRejected(request);
            }

            // Add request to thread-safe output collector
            output.addRequest(request);

            // Broker message key and retain flag on the context
            OutboundRequestFinalizer.applyTransportFields(context, deviceMsg);

            log.debug("{} - Created outbound request: topic={}, retain={}",
                    tenant, publishTopic, deviceMsg.getRetain());

        } catch (Exception e) {
            throw new ProcessingException("Failed to process DeviceMessage: " + e.getMessage(), e);
        }
    }

    /**
     * Serialize payload object to JSON string.
     *
     * <p>Only reached for a payload that {@link OutboundRawPayload} leaves to the JSON path. Handles:</p>
     * <ul>
     *   <li>String → returned as-is (JSON text starting with <code>{</code>)</li>
     *   <li>byte[] → converted to String (UTF-8, JSON bytes starting with <code>{</code>)</li>
     *   <li>Map/Object → serialized to JSON using ObjectMapper</li>
     * </ul>
     *
     * @param payload The payload to serialize
     * @return JSON string representation
     * @throws JsonProcessingException if serialization fails
     */
    private String serializePayload(Object payload) throws JsonProcessingException {
        if (payload == null) {
            return "{}";
        }

        if (payload instanceof String) {
            return (String) payload;
        }

        if (payload instanceof byte[]) {
            return new String((byte[]) payload, StandardCharsets.UTF_8);
        }

        // For Map, POJO, or any other object, serialize to JSON
        return objectMapper.writeValueAsString(payload);
    }
}
