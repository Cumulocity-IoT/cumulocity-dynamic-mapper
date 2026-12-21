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

import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.List;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Value;
import org.springframework.stereotype.Component;

import dynamic.mapper.model.Mapping;
import dynamic.mapper.model.MappingType;
import dynamic.mapper.model.status.MappingStatus;
import dynamic.mapper.processor.AbstractFlowProcessor;
import dynamic.mapper.processor.ProcessingException;
import dynamic.mapper.processor.model.CumulocityObject;
import dynamic.mapper.processor.runtime.ProcessingContext;
import dynamic.mapper.processor.util.JavaScriptInteropHelper;
import dynamic.mapper.core.GraalVMContextService;
import dynamic.mapper.mapping.MappingService;
import dynamic.mapper.processor.model.InputMessage;
import lombok.extern.slf4j.Slf4j;

/**
 * Inbound FlowProcessor that executes JavaScript smart functions
 * to transform device messages into Cumulocity objects.
 */
@Slf4j
@Component
public class FlowInboundProcessor extends AbstractFlowProcessor {

    public FlowInboundProcessor(MappingService mappingService, GraalVMContextService graalVMContextService) {
        super(mappingService, graalVMContextService);
    }

    @Override
    protected String getProcessorName() {
        return "FlowInboundProcessor";
    }

    @Override
    protected Value createInputMessage(Context graalContext, ProcessingContext<?> context) {
        // Use InputMessage (no Lombok) so GraalVM's allowPublicAccess(true) reliably exposes
        // getPayload(), getTopic(), getClientId() to JavaScript as msg.getPayload() etc.
        //
        // For ANY_PAYLOAD mappings the deserializer keeps the payload as raw byte[].
        // Encode only those payloads as Base64 so JavaScript Smart Functions receive a
        // stable text representation for ANY_PAYLOAD without changing the payload type
        // for other byte-based mapping types.
        Object payload = context.getPayload();
        if (payload instanceof byte[] && context.getMapping() != null
                && MappingType.ANY_PAYLOAD.equals(context.getMapping().getMappingType())) {
            payload = Base64.getEncoder().encodeToString((byte[]) payload);
        }
        // Convert nested Map/List (e.g. JSONata's LinkedHashMap/ArrayList payload tree) into
        // ProxyObject/ProxyArray so Smart Functions can use native JS array methods like
        // .forEach()/.map() instead of hitting GraalVM's List<->Consumer interop failure.
        payload = JavaScriptInteropHelper.toJsInteropLazy(payload);
        Map<String, String> transportFields = context.buildTransportFields();
        return graalContext.asValue(new InputMessage(
                payload,
                context.getTopic(),
                context.getClientId(),
                null,
                null,
                Instant.now().toString(),
                context.getConnectorIdentifier(),
                transportFields));
    }

    @Override
    protected void processResult(Value result, ProcessingContext<?> context, String tenant)
            throws ProcessingException {
        extractWarnings(context.getFlowContext(), context.getWarnings(), tenant);
        extractLogs(context.getFlowContext(), context.getLogs(), tenant);

        // Check if result is null or undefined
        if (result == null || result.isNull()) {
            log.warn("{} - onMessage function did not return any transformation result (null)", tenant);
            context.getWarnings().add("onMessage function did not return any transformation result");
            context.setFlowResult(new ArrayList<>());
            context.setIgnoreFurtherProcessing(true);
            return;
        }

        List<Object> outputMessages = new ArrayList<>();

        try {
            // Handle both array and single object returns
            if (result.hasArrayElements()) {
                processArrayResult(result, outputMessages, tenant);
            } else if (result.hasMembers()) {
                processSingleObjectResult(result, outputMessages, tenant);
            } else {
                // A value that is neither an array nor an object (a string, a number, ...) is a
                // bug in the function, not "nothing to do": report it as an error. As a warning
                // plus "ignore" it was counted as a filtered message and the author never learned
                // that the function returned the wrong shape.
                throw new ProcessingException(
                        "onMessage must return a message object or an array of message objects, but returned: "
                                + result.getMetaObject());
            }
        } catch (ProcessingException e) {
            context.setFlowResult(new ArrayList<>());
            throw e;
        } catch (Exception e) {
            log.error("{} - Error processing onMessage result: {}", tenant, e.getMessage(), e);
            context.setFlowResult(new ArrayList<>());
            throw new ProcessingException("Error processing onMessage result: " + e.getMessage(), e);
        }

        // Always set flow result, even if empty
        context.setFlowResult(outputMessages);

        if (outputMessages.isEmpty()) {
            log.info("{} - No valid messages produced from onMessage function", tenant);
            context.getWarnings().add("No valid messages produced from onMessage function");
            context.setIgnoreFurtherProcessing(true);
            return;
        }

        if (context.getMapping().getDebug() || context.getServiceConfiguration().getLogPayload()) {
            log.info("{} - onMessage function returned {} complete message(s)", tenant, outputMessages.size());
        }
    }

    @Override
    protected void handleProcessingError(Exception e, String errorMessage,
            ProcessingContext<?> context, String tenant, Mapping mapping) {
        if (e instanceof ProcessingException) {
            context.addError((ProcessingException) e);
        } else {
            context.addError(new ProcessingException(errorMessage, e));
        }

        if (context.affectsMappingStatus()) {
            MappingStatus mappingStatus = mappingService.getMappingStatus(tenant, mapping);
            mappingStatus.incrementErrors();
            mappingService.increaseAndHandleFailureCount(tenant, mapping, mappingStatus);
        }
    }

    /**
     * Process an array result from JavaScript function.
     */
    private void processArrayResult(Value result, List<Object> outputMessages, String tenant)
            throws ProcessingException {
        long arraySize = result.getArraySize();

        if (arraySize == 0) {
            log.info("{} - onMessage function returned empty array", tenant);
            return;
        }

        log.debug("{} - Processing array result with {} elements", tenant, arraySize);

        for (int i = 0; i < arraySize; i++) {
            Value element = null;
            try {
                element = result.getArrayElement(i);
                processResultElement(element, outputMessages, tenant, i);
            } finally {
                // CRITICAL FIX: Clear element reference in each iteration
                element = null;
            }
        }
    }

    /**
     * Process a single object result from JavaScript function.
     */
    private void processSingleObjectResult(Value result, List<Object> outputMessages, String tenant)
            throws ProcessingException {
        log.debug("{} - Processing single object result", tenant);
        processResultElement(result, outputMessages, tenant, 0);
    }

    /**
     * Process a single result element and add it to the output list.
     * Handles CumulocityObject types for inbound processing.
     */
    private void processResultElement(Value element, List<Object> outputMessages, String tenant, int index)
            throws ProcessingException {
        if (element == null || element.isNull()) {
            log.debug("{} - Skipping null element", tenant);
            return;
        }

        try {
            CumulocityObject cumulocityObj = JavaScriptInteropHelper.convertToCumulocityObject(element);
            outputMessages.add(cumulocityObj);
            log.debug("{} - Processed CumulocityObject: type={}",
                    tenant, cumulocityObj.getCumulocityType());
        } catch (Exception e) {
            // Dropping the element and carrying on made a typo in a returned message (unknown
            // cumulocityType, wrong field shape, ...) look like a successful run that produced
            // fewer messages. Say which message is wrong and why.
            log.error("{} - Error processing result element {}: {}", tenant, index, e.getMessage(), e);
            throw new ProcessingException(
                    String.format("onMessage returned an invalid message at index %d: %s", index, e.getMessage()), e);
        }
    }

}
