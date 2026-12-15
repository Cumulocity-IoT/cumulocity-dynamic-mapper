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
package dynamic.mapper.processor.util;

import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.channels.ClosedChannelException;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.slf4j.Logger;
import org.springframework.stereotype.Component;

import com.cumulocity.sdk.client.SDKException;

import dynamic.mapper.processor.ConnectorNotConnectedException;
import dynamic.mapper.processor.ProcessingException;
import org.springframework.web.bind.annotation.RequestMethod;

import com.cumulocity.model.ID;
import com.cumulocity.rest.representation.inventory.ManagedObjectRepresentation;
import com.fasterxml.jackson.core.JacksonException;
import com.fasterxml.jackson.databind.ObjectMapper;

import dynamic.mapper.configuration.ServiceConfiguration;
import dynamic.mapper.core.C8YAgent;
import dynamic.mapper.model.API;
import dynamic.mapper.model.Mapping;
import dynamic.mapper.model.Qos;
import dynamic.mapper.model.DynamicMapperRequest;
import dynamic.mapper.processor.model.MappingAction;
import dynamic.mapper.processor.runtime.DeviceContext;
import dynamic.mapper.processor.runtime.ProcessingContext;
import dynamic.mapper.processor.runtime.ProcessingResultWrapper;
import dynamic.mapper.processor.runtime.RoutingContext;

/**
 * Utility class for creating and managing processing results in the dynamic mapper system.
 *
 * <p>This helper provides factory methods to construct {@link ProcessingResultWrapper} instances
 * for various processing outcomes including success, failure, and asynchronous operations.
 * It also includes utilities for device management and data manipulation during message processing.
 *
 * <p>Key responsibilities:
 * <ul>
 *   <li>Creating standardized processing result wrappers with appropriate QoS and timing information</li>
 *   <li>Managing implicit device creation when devices don't exist in Cumulocity</li>
 *   <li>Building dynamic mapper requests for C8Y API operations</li>
 *   <li>Utility methods for hierarchical data structure manipulation</li>
 * </ul>
 *
 * @author Christof Strack, Stefan Witschel
 * @see ProcessingResultWrapper
 * @see ProcessingContext
 */
@Component
public class ProcessingResultHelper {

    /**
     * Creates a successful processing result wrapper from a list of already-completed processing
     * contexts. The future is pre-completed so {@code processingTimeMS} is 0 — the caller
     * (dispatcher) is responsible for setting the actual elapsed time via
     * {@link dynamic.mapper.processor.runtime.ProcessingResultWrapper#setProcessingTimeMS}.
     *
     * @param <T> the type of payload in the processing contexts
     * @param contexts the list of processing contexts that were successfully processed
     * @return a ProcessingResultWrapper with a completed future and consolidated QoS
     */
    public static <T> ProcessingResultWrapper<T> success(List<ProcessingContext<T>> contexts) {
        CompletableFuture<List<ProcessingContext<T>>> future = CompletableFuture.completedFuture(contexts);

        Qos consolidatedQos = contexts.stream()
                .map(ProcessingContext::getQos)
                .filter(qos -> qos != null)
                .reduce(Qos::max)
                .orElse(Qos.DEFAULT);

        return ProcessingResultWrapper.<T>builder()
                .processingResult(future)
                .consolidatedQos(consolidatedQos)
                .build();
    }

    /**
     * Creates a successful processing result wrapper for asynchronous operations.
     *
     * @param <T> the type of payload in the processing contexts
     * @param future a Future containing the list of processing contexts
     * @param qos the Quality of Service level for this processing operation
     * @param pipelineTimeoutMS broker callback wait-timeout (milliseconds); 30 s for SmartFunction mappings, 0 otherwise
     * @return a ProcessingResultWrapper for the asynchronous operation
     */
    public static <T> ProcessingResultWrapper<T> successAsync(Future<List<ProcessingContext<T>>> future, Qos qos,
            int pipelineTimeoutMS) {
        return ProcessingResultWrapper.<T>builder()
                .processingResult(future)
                .consolidatedQos(qos)
                .pipelineTimeoutMS(pipelineTimeoutMS)
                .build();
    }

    /**
     * Creates a failure processing result wrapper.
     *
     * @param <T> the type of payload that would have been in the processing contexts
     * @param error the exception that caused the processing to fail
     * @return a ProcessingResultWrapper indicating failure with the provided error
     */
    public static <T> ProcessingResultWrapper<T> failure() {
        return ProcessingResultWrapper.<T>builder()
                .build();
    }

    /**
     * Creates an empty processing result wrapper indicating no processing was performed.
     *
     * @param <T> the type of payload that would have been in the processing contexts
     * @return a ProcessingResultWrapper with an empty context list and AT_MOST_ONCE QoS
     */
    public static <T> ProcessingResultWrapper<T> empty() {
        CompletableFuture<List<ProcessingContext<T>>> emptyFuture = CompletableFuture
                .completedFuture(new ArrayList<>());

        return ProcessingResultWrapper.<T>builder()
                .processingResult(emptyFuture)
                .consolidatedQos(Qos.AT_MOST_ONCE)
                .build();
    }

    /**
     * Creates an implicit device in Cumulocity when a device identity is encountered but doesn't exist yet.
     *
     * <p>This method automatically provisions a new device in Cumulocity with appropriate properties
     * when an external device sends data but hasn't been explicitly registered. The device is created
     * with properties from the processing context (if provided) or with generated defaults.
     *
     * <p>Device properties set:
     * <ul>
     *   <li>name: from context.getDeviceName() or generated as "device_{type}_{value}"</li>
     *   <li>type: from context.getDeviceType() or defaults to "c8y_GeneratedDeviceType"</li>
     *   <li>Special markers: MAPPING_GENERATED_DEVICE, c8y_IsDevice, com_cumulocity_model_Agent</li>
     * </ul>
     *
     * <p>The method creates a {@link DynamicMapperRequest} and adds it to the processing context,
     * then executes the device creation via the C8Y agent. The response is stored back in the context.
     *
     * @param identity the external identity for the device (type and value)
     * @param context the current processing context containing mapping and device information
     * @param log the logger for recording operations and errors
     * @param c8yAgent the Cumulocity agent for executing the device creation
     * @param objectMapper the Jackson ObjectMapper for JSON serialization/deserialization
     * @return the Cumulocity internal device ID (managed object ID) if successful, null if creation failed
     */
    public static String createImplicitDevice(ID identity, ProcessingContext<?> context, Logger log, C8YAgent c8yAgent,
            ObjectMapper objectMapper) {
        Map<String, Object> request = new HashMap<>();

        // Set device name to either from context (provided as part of the mapping) or
        // based on identity
        if (context.getDeviceName() != null) {
            request.put("name", context.getDeviceName());
        } else {
            request.put("name", "device_" + identity.getType() + "_" + identity.getValue());
        }

        // Set device type to either from context (provided as part of the mapping) or
        // default
        if (context.getDeviceType() != null) {
            request.put("type", context.getDeviceType());
        } else {
            request.put("type", "c8y_GeneratedDeviceType");
        }

        // update context with values from identity
        context.setExternalId(identity.getValue());
        String externalIdType = identity.getType() != null ? identity.getType()
                : context.getMapping().getExternalIdType();

        // Set device properties
        // request.put(MappingRepresentation.MAPPING_GENERATED_DEVICE, new HashMap<>());
        request.put("c8y_IsDevice",  new HashMap<>());
        request.put("com_cumulocity_model_Agent",  new HashMap<>());

        // Merge additional device fragments provided via contextData
        if (context.getDeviceFragments() != null) {
            request.putAll(context.getDeviceFragments());
        }

        try {
            int predecessor = context.getRequests().size();
            String requestString = objectMapper.writeValueAsString(request);

            // Create C8Y request for device creation
            DynamicMapperRequest deviceRequest = DynamicMapperRequest.builder()
                    .predecessor(predecessor)
                    .method(context.getMapping().getUpdateExistingDevice() ? RequestMethod.POST : RequestMethod.PATCH)
                    .api(API.INVENTORY)
                    .externalIdType(externalIdType)
                    .externalId(context.getExternalId())
                    .request(requestString)
                    .build();

            var index = context.addRequest(deviceRequest);

            // Create the device
            ManagedObjectRepresentation implicitDevice = c8yAgent.upsertDevice(context.getTenant(), identity, context,
                    index);

            // Update request with response
            String response = objectMapper.writeValueAsString(implicitDevice);
            context.getCurrentRequest().setResponse(response);
            context.getCurrentRequest().setSourceId(implicitDevice.getId().getValue());

            // Assign device to groups if specified via contextData
            if (context.getDeviceGroups() != null && !context.getDeviceGroups().isEmpty()) {
                c8yAgent.assignDeviceToGroups(context.getTenant(), implicitDevice.getId().getValue(),
                        context.getDeviceGroups(), context.isTesting());
            }

            return implicitDevice.getId().getValue();

        } catch (Exception e) {
            context.getCurrentRequest().setError(e);
            log.error("Failed to create implicit device: {}", e.getMessage(), e);
            return null;
        }
    }

    /**
     * Creates a DynamicMapperRequest and adds it to the processing context.
     *
     * <p>This method constructs a request object that represents a Cumulocity API operation
     * based on the processing context, mapping configuration, and action. The request is
     * automatically added to the context's request list for tracking and execution.
     *
     * <p>This follows the same pattern as the substituteInTargetAndSend method from
     * BaseProcessorOutbound, ensuring consistency in request creation across the system.
     *
     * <p><b>THREAD SAFETY WARNING:</b> This method calls {@link ProcessingContext#addRequest(DynamicMapperRequest)}
     * which is NOT thread-safe. If multiple threads call this method concurrently on the same
     * ProcessingContext, race conditions may occur. Review thread safety if concurrent access is needed.
     *
     * @param context the processing context containing current state and configuration
     * @param payloadJson the JSON payload to be sent in the request body
     * @param action the action type ("create", "update", "delete", "patch")
     * @param mapping the mapping configuration containing target API and external ID information
     * @return the created DynamicMapperRequest that was added to the context
     */
    public static DynamicMapperRequest createAndAddDynamicMapperRequest(ProcessingContext<?> context,
            String payloadJson,
            MappingAction action, Mapping mapping) {

        // Determine the request method based on action
        RequestMethod method = mapActionToRequestMethod(action);
        API api = context.getApi() != null ? context.getApi() : mapping.getTargetAPI();

        // Use -1 as predecessor for flow-generated requests (no predecessor in flow
        // context)
        int predecessor = context.getCurrentRequest() != null
                ? context.getCurrentRequest().getPredecessor()
                : -1;

        // Create the request using the same pattern as BaseProcessorOutbound
        DynamicMapperRequest request = DynamicMapperRequest.builder()
                .predecessor(predecessor)
                .method(method)
                .api(api)
                .externalIdType(mapping.getExternalIdType()) // External ID type from mapping
                .externalId(context.getExternalId())
                .request(payloadJson) // JSON payload
                .build();

        context.addRequest(request);
        return request;

    }

    /**
     * Sets a value hierarchically in a map using dot notation path.
     *
     * <p>This utility method creates nested map structures as needed to accommodate
     * a dot-separated path. If intermediate maps don't exist, they are created automatically.
     * If a non-map value exists at an intermediate key, it is replaced with a map.
     *
     * <p>Examples:
     * <pre>
     * Map&lt;String, Object&gt; map = new HashMap&lt;&gt;();
     * setHierarchicalValue(map, "source.id", "12345");
     * // Result: {"source": {"id": "12345"}}
     *
     * setHierarchicalValue(map, "data.temperature.value", 23.5);
     * // Result: {"data": {"temperature": {"value": 23.5}}}
     * </pre>
     *
     * @param map the root map to set the value in
     * @param path the dot-separated path (e.g., "source.id" or "data.temperature.value")
     * @param value the value to set at the specified path
     */
    public static void setHierarchicalValue(Map<String, Object> map, String path, Object value) {
        String[] keys = path.split("\\.");
        Map<String, Object> current = map;

        // Navigate/create the hierarchy up to the last key
        for (int i = 0; i < keys.length - 1; i++) {
            String key = keys[i];
            if (!current.containsKey(key) || !(current.get(key) instanceof Map)) {
                current.put(key, new HashMap<String, Object>());
            }
            current = (Map<String, Object>) current.get(key);
        }

        // Set the value at the final key
        current.put(keys[keys.length - 1], value);
    }

    /**
     * Maps an action string to the corresponding HTTP RequestMethod.
     *
     * <p>Action mappings:
     * <ul>
     *   <li>"create" → POST</li>
     *   <li>"update" → PUT</li>
     *   <li>"delete" → DELETE</li>
     *   <li>"patch" → PATCH</li>
     *   <li>default/null → POST</li>
     * </ul>
     *
     * <p><b>Note on PATCH:</b> While PATCH is a standard HTTP method, Cumulocity's REST API
     * does not universally support it. Measurements don't support PATCH (they are immutable).
     * Events and Alarms support PUT but not PATCH. Only Inventory (Managed Objects) supports PATCH.
     *
     * <p>Special handling is done in FlowResultOutboundProcessor:
     * <ul>
     *   <li>Measurements with PATCH → converted to POST (measurements are immutable)</li>
     *   <li>Other APIs with PATCH → ID appended to path, removed from body (standard PATCH behavior)</li>
     * </ul>
     *
     * @param action the action type string
     * @return the corresponding RequestMethod
     */
    public static RequestMethod mapActionToRequestMethod(MappingAction action) {
        if (action == null) {
            return RequestMethod.POST;
        }

        switch (action) {
            case CREATE:
                return RequestMethod.POST;
            case UPDATE:
                return RequestMethod.PUT;
            case PATCH:
                return RequestMethod.PATCH;
            case DELETE:
                return RequestMethod.DELETE;
            default:
                return RequestMethod.POST;
        }
    }

    /** What a connector does with a message after the pipeline ran. */
    public enum AckOutcome {
        /** The message is settled: acknowledge it (also for client errors, which a retry would repeat). */
        ACK,
        /** The pipeline failed in a way a retry may fix: do not acknowledge, let the broker redeliver. */
        RETRY,
        /**
         * Like {@link #RETRY}, but the cause is the connector's broker connection being down, not the message.
         * Do not acknowledge, and do not count the attempt toward a poison-pill limit.
         */
        RETRY_CONNECTOR_UNAVAILABLE
    }

    /**
     * Waits for the pipeline of a message and decides whether the connector may acknowledge it.
     * See {@link #awaitOutcome} for the rule.
     *
     * @return {@code true} if the message is safe to acknowledge
     */
    public static boolean awaitAckable(ProcessingResultWrapper<?> processedResults,
                                       String tenant, String topic, Logger log) {
        return awaitOutcome(processedResults, tenant, topic, log, null) == AckOutcome.ACK;
    }

    /**
     * The one rule every connector applies to the result of a pipeline run. The wait is always bounded;
     * on timeout the pipeline is cancelled and drained.
     *
     * <ul>
     *   <li>{@code RETRY}: the pipeline timed out, was interrupted or cancelled (for example a Smart
     *       Function stopped by the CPU limit), threw, reported a server-side (5xx) error, a client error that a
     *       later attempt fixes (408, 425, 429), or a network problem without a status (see
     *       {@link #isRetryableFailure}).</li>
     *   <li>{@code ACK}: everything else, including no errors, other errors without an HTTP status, and client
     *       errors (4xx), which a redelivery would only repeat, and messages the dispatcher skipped
     *       without a pipeline.</li>
     * </ul>
     *
     * A caller that retries decides separately how often (see {@code MessageFailureTracker}).
     *
     * @param timeoutOverrideMs wait this long instead of the mapping's budget (for example a longer wait on
     *                          a retransmission), or {@code null} for the default
     */
    public static AckOutcome awaitOutcome(ProcessingResultWrapper<?> processedResults,
                                          String tenant, String topic, Logger log, Long timeoutOverrideMs) {
        return awaitOutcome(processedResults, tenant, topic, log, timeoutOverrideMs, false);
    }

    /**
     * Same rule as {@link #awaitOutcome(ProcessingResultWrapper, String, String, Logger, Long)}.
     *
     * @param includeRequestErrors also read the HTTP status from errors recorded on the individual requests,
     *                             not only on the context. Outbound publishing records its failures there (a
     *                             webhook answering 503 is a server error worth a retry, a 400 is not).
     */
    public static AckOutcome awaitOutcome(ProcessingResultWrapper<?> processedResults,
                                          String tenant, String topic, Logger log, Long timeoutOverrideMs,
                                          boolean includeRequestErrors) {
        if (processedResults == null || processedResults.getProcessingResult() == null) {
            return AckOutcome.ACK;
        }
        int timeout = processedResults.getPipelineTimeoutMS();
        long effectiveTimeout = timeoutOverrideMs != null ? timeoutOverrideMs
                : timeout > 0 ? timeout : ServiceConfiguration.PROCESSING_HARD_CEILING_MS;
        try {
            List<? extends ProcessingContext<?>> results = processedResults.getProcessingResult()
                    .get(effectiveTimeout, TimeUnit.MILLISECONDS);
            if (processedResults.getCancellationRequested().get()) {
                log.warn("{} - Processing cancelled (CPU timeout), not acknowledging, topic: [{}]", tenant, topic);
                return AckOutcome.RETRY;
            }
            if (extractMaxHttpStatus(results, tenant, topic, log, includeRequestErrors) < 500
                    && !hasRetryableFailure(results, includeRequestErrors)) {
                return AckOutcome.ACK;
            }
            return hasConnectorNotConnectedError(results)
                    ? AckOutcome.RETRY_CONNECTOR_UNAVAILABLE : AckOutcome.RETRY;
        } catch (TimeoutException e) {
            boolean drained = processedResults.cancelAndDrain(ProcessingResultWrapper.DEFAULT_DRAIN_MILLIS);
            log.warn("{} - Processing timed out after {}ms, not acknowledging, topic: [{}], drained: {}",
                    tenant, effectiveTimeout, topic, drained);
            return AckOutcome.RETRY;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("{} - Interrupted while waiting for processing, not acknowledging, topic: [{}]", tenant, topic);
            return AckOutcome.RETRY;
        } catch (ExecutionException e) {
            log.warn("{} - Processing failed, not acknowledging, topic: [{}]", tenant, topic, e);
            return AckOutcome.RETRY;
        }
    }

    /**
     * Scans processing results for errors and returns the maximum HTTP status code found.
     * <p>
     * Used by broker callbacks (MQTT, Pulsar, WebSocket) to decide whether to ACK or retry:
     * <ul>
     *   <li>-1 → no errors at all → ACK</li>
     *   <li>0–499 → error without SDK exception, or a client-side (4xx) error → ACK</li>
     *   <li>≥500 → server-side error → do not ACK, trigger reconnect / negative-ACK</li>
     * </ul>
     *
     * @param results the processing contexts to scan (may be null)
     * @param tenant  tenant name for the error log line
     * @param topic   topic name for the error log line
     * @return -1 if no error, otherwise the highest HTTP status code (0 if no SDKException found)
     */
    public static int extractMaxHttpStatus(List<? extends ProcessingContext<?>> results,
                                           String tenant, String topic, Logger log) {
        return extractMaxHttpStatus(results, tenant, topic, log, false);
    }

    /**
     * As {@link #extractMaxHttpStatus(List, String, String, Logger)}, optionally also counting errors recorded
     * on the individual requests of each context. For a request error the status is taken from the
     * {@link ProcessingException} found along its cause chain, or from an {@link SDKException} there.
     *
     * @return -1 if no error, otherwise the highest HTTP status code found (0 if none carries a status)
     */
    public static int extractMaxHttpStatus(List<? extends ProcessingContext<?>> results,
                                           String tenant, String topic, Logger log,
                                           boolean includeRequestErrors) {
        if (results == null) return -1;
        boolean anyError = false;
        int maxStatus = 0;
        for (ProcessingContext<?> context : results) {
            if (context == null) continue;
            boolean contextError = context.hasError();
            if (contextError) {
                anyError = true;
                log.error("{} - Error in processing context for topic: [{}], mapping: {}, errors: {}", tenant, topic,
                        context.getMapping() != null ? context.getMapping().getName() : null,
                        context.getErrors().stream()
                                .map(er -> er.getMessage() != null ? er.getMessage() : er.getClass().getSimpleName())
                                .toList());
                for (Exception error : context.getErrors()) {
                    // Walks the cause chain: an extension may add a raw SDKException, or one wrapped in
                    // another exception, and a 5xx hidden there must still cause a retry.
                    maxStatus = Math.max(maxStatus, httpStatusOf(error));
                }
            }
            if (includeRequestErrors) {
                for (DynamicMapperRequest request : context.getRequests()) {
                    if (!request.hasError()) {
                        continue;
                    }
                    anyError = true;
                    maxStatus = Math.max(maxStatus, httpStatusOf(request.getError()));
                }
            }
        }
        return anyError ? maxStatus : -1;
    }

    /** Client errors that a later attempt can fix: the request timed out, was too early, or hit a rate limit. */
    private static boolean isRetryableClientStatus(int status) {
        return status == 408 || status == 425 || status == 429;
    }

    /**
     * Whether a failure below 500 is still worth another attempt. Such a failure used to be acknowledged, which
     * drops the message:
     * <ul>
     *   <li>408, 425 and 429 (a timeout, a request that came too early, the Cumulocity rate limit). They are
     *       client errors that a retry later fixes, unlike a 400 or 404, which a retry would only repeat.</li>
     *   <li>No status at all and a network problem as the cause: the platform could not be reached (connection
     *       refused, reset or timed out, an unknown host). A payload problem is not one: Jackson's parse errors
     *       are {@code IOException}s too, and are left out.</li>
     * </ul>
     * The retry is counted toward the poison-pill limit, with a delay between attempts, so a failure that never
     * clears still ends.
     */
    private static boolean hasRetryableFailure(List<? extends ProcessingContext<?>> results,
                                               boolean includeRequestErrors) {
        if (results == null) return false;
        for (ProcessingContext<?> context : results) {
            if (context == null) continue;
            for (Exception error : context.getErrors()) {
                if (isRetryableFailure(error)) return true;
            }
            if (includeRequestErrors) {
                for (DynamicMapperRequest request : context.getRequests()) {
                    if (request.hasError() && isRetryableFailure(request.getError())) return true;
                }
            }
        }
        return false;
    }

    static boolean isRetryableFailure(Throwable error) {
        int status = httpStatusOf(error);
        if (status > 0) {
            return isRetryableClientStatus(status);
        }
        Throwable current = error;
        for (int depth = 0; current != null && depth < 10; depth++) {
            if (current instanceof JacksonException) {
                return false; // a problem of the payload, whatever else is in the chain
            }
            if (current instanceof SocketException
                    || current instanceof SocketTimeoutException
                    || current instanceof UnknownHostException
                    || current instanceof ClosedChannelException
                    || current instanceof TimeoutException) {
                return true;
            }
            if (current.getCause() == current) break;
            current = current.getCause();
        }
        return false;
    }

    /** Whether any context or request error is a {@link ConnectorNotConnectedException}. */
    private static boolean hasConnectorNotConnectedError(List<? extends ProcessingContext<?>> results) {
        if (results == null) return false;
        for (ProcessingContext<?> context : results) {
            if (context == null) continue;
            for (Exception error : context.getErrors()) {
                if (isNotConnected(error)) return true;
            }
            for (DynamicMapperRequest request : context.getRequests()) {
                if (request.hasError() && isNotConnected(request.getError())) return true;
            }
        }
        return false;
    }

    private static boolean isNotConnected(Throwable error) {
        Throwable current = error;
        for (int depth = 0; current != null && depth < 10; depth++) {
            if (current instanceof ConnectorNotConnectedException) return true;
            if (current.getCause() == current) break;
            current = current.getCause();
        }
        return false;
    }

    /** The HTTP status carried by an error or one of its causes, 0 if none carries one. */
    public static int httpStatusOf(Throwable error) {
        int status = 0;
        Throwable current = error;
        for (int depth = 0; current != null && depth < 10; depth++) {
            if (current instanceof ProcessingException pe) {
                status = Math.max(status, pe.getHttpStatusCode());
            } else if (current instanceof SDKException sdk) {
                status = Math.max(status, sdk.getHttpStatus());
            }
            if (current.getCause() == current) {
                break;
            }
            current = current.getCause();
        }
        return status;
    }

    /**
     * Creates a DynamicMapperRequest using focused contexts without adding to collector.
     *
     * <p>This method builds a request but doesn't add it to any collector, giving the caller
     * full control over when and where to add it. Useful for conditional request creation.
     *
     * @param device the device context containing external ID
     * @param routing the routing context containing API information
     * @param payloadJson the JSON payload for the request
     * @param action the action type ("create", "update", "delete", "patch")
     * @param mapping the mapping configuration
     * @return the created DynamicMapperRequest (not yet added to any collector)
     */
    public static DynamicMapperRequest createDynamicMapperRequest(
            DeviceContext device,
            RoutingContext routing,
            String payloadJson,
            MappingAction action,
            Mapping mapping) {

        RequestMethod method = mapActionToRequestMethod(action);
        API api = routing.getApi() != null ? routing.getApi() : mapping.getTargetAPI();

        return DynamicMapperRequest.builder()
                .predecessor(-1)
                .method(method)
                .api(api)
                .externalIdType(mapping.getExternalIdType())
                .externalId(device.getExternalId())
                .request(payloadJson)
                .build();
    }
}
