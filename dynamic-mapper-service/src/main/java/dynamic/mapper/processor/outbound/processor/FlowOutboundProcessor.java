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

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Value;
import org.joda.time.DateTime;
import org.springframework.stereotype.Component;

import com.cumulocity.model.idtype.GId;
import com.cumulocity.rest.representation.inventory.ManagedObjectRepresentation;

import dynamic.mapper.core.C8YAgent;
import dynamic.mapper.model.Mapping;
import dynamic.mapper.model.status.MappingStatus;
import dynamic.mapper.processor.AbstractFlowProcessor;
import dynamic.mapper.processor.ProcessingException;
import dynamic.mapper.processor.model.DeviceMessage;
import dynamic.mapper.processor.runtime.ProcessingContext;
import dynamic.mapper.processor.util.JavaScriptInteropHelper;
import dynamic.mapper.core.GraalVMContextService;
import dynamic.mapper.mapping.MappingService;
import dynamic.mapper.processor.model.InputMessage;
import dynamic.mapper.util.Utils;
import lombok.extern.slf4j.Slf4j;

/**
 * Outbound FlowProcessor that executes JavaScript smart functions
 * to transform Cumulocity operations into device messages.
 */
@Slf4j
@Component
public class FlowOutboundProcessor extends AbstractFlowProcessor {

    private final C8YAgent c8yAgent;

    public FlowOutboundProcessor(MappingService mappingService, GraalVMContextService graalVMContextService,
            C8YAgent c8yAgent) {
        super(mappingService, graalVMContextService);
        this.c8yAgent = c8yAgent;
    }

    @Override
    protected String getProcessorName() {
        return "FlowOutboundProcessor";
    }

    @Override
    protected Value createInputMessage(Context graalContext, ProcessingContext<?> context) {
        // Resolve the TypeScript C8yObjectType string from the API enum so that V2 Smart
        // Functions can do `switch (msg.cumulocityType) { case 'measurement': ... }` without
        // casting. Inbound messages leave cumulocityType null via the 4-arg constructor.
        String c8yObjectType = context.getApi() != null ? context.getApi().toC8yObjectType() : null;

        // Convert nested Map/List payload into ProxyObject/ProxyArray so Smart Functions can
        // use native JS array methods like .forEach()/.map() instead of hitting GraalVM's
        // List<->Consumer interop failure. See JavaScriptInteropHelper.toJsInterop().
        Object payload = JavaScriptInteropHelper.toJsInteropLazy(context.getPayload());

        return graalContext.asValue(new InputMessage(
                payload,
                context.getTopic(),
                null,
                context.getSourceId(),
                c8yObjectType,
                Instant.now().toString(),
                null,
                null));
    }

    @Override
    protected void processResult(Value result, ProcessingContext<?> context, String tenant)
            throws ProcessingException {
        extractWarnings(context.getFlowContext(), context.getWarnings(), tenant);
        extractLogs(context.getFlowContext(), context.getLogs(), tenant);

        // Always initialize an empty list
        List<Object> outputMessages = new ArrayList<>();

        if (isEmptyResult(result)) {
            log.warn("{} - onMessage function did not return any transformation result", tenant);
            context.getWarnings().add("onMessage function did not return any transformation result");
            context.setFlowResult(outputMessages);
            context.setIgnoreFurtherProcessing(true);
            return;
        }

        try {
            outputMessages = extractOutputMessages(result, tenant);
        } catch (Exception e) {
            log.error("{} - Error extracting output messages: {}", tenant, e.getMessage(), e);
            context.setFlowResult(new ArrayList<>());
            if (e instanceof ProcessingException) {
                throw (ProcessingException) e;
            }
            throw new ProcessingException("Error extracting output messages: " + e.getMessage(), e);
        }

        // Always set flow result (even if empty)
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

        // Create alarms for messages reported during processing
        createAlarmsForProcessing(context, tenant);

        // IMPORTANT: Don't store the Value object itself, only extracted data
        // This ensures no GraalVM Value references leak
    }

    @Override
    protected void handleProcessingError(Exception e, String errorMessage,
            ProcessingContext<?> context, String tenant, Mapping mapping) {
        context.addError(new ProcessingException(errorMessage, e));
        context.setIgnoreFurtherProcessing(true);
        if (context.affectsMappingStatus()) {
            MappingStatus mappingStatus = mappingService.getMappingStatus(tenant, mapping);
            mappingStatus.incrementErrors();
            mappingService.increaseAndHandleFailureCount(tenant, mapping, mappingStatus);
        }
    }

    /**
     * Check if the result value is empty.
     * Handles null, undefined, empty arrays, and empty objects.
     */
    private Boolean isEmptyResult(Value result) {
        // Null check
        if (result == null || result.isNull()) {
            return true;
        }

        // Check for JavaScript undefined
        if (result.toString().equals("undefined")) {
            return true;
        }

        // Empty array check
        if (result.hasArrayElements()) {
            return result.getArraySize() == 0;
        }

        // Empty object check (if applicable)
        if (result.hasMembers() && result.getMemberKeys().isEmpty()) {
            return true;
        }

        return false;
    }

    /**
     * Extract output messages from the result.
     * Handles both arrays and single items.
     */
    private List<Object> extractOutputMessages(Value result, String tenant) throws ProcessingException {
        List<Object> outputMessages = new ArrayList<>();

        // Check if result is an array
        if (result.hasArrayElements()) {
            long arraySize = result.getArraySize();
            log.debug("{} - Processing array result with {} element(s)", tenant, arraySize);

            for (long i = 0; i < arraySize; i++) {
                Value element = result.getArrayElement(i);
                processMessageElement(element, outputMessages, tenant, i);
            }
        } else {
            // Single item - process directly
            log.debug("{} - Processing single item result", tenant);
            processMessageElement(result, outputMessages, tenant, 0);
        }

        return outputMessages;
    }

    /**
     * Process a single message element and add it to the output list.
     * Objects with a {@code cumulocityType} property, except a DeviceMessage with a raw payload (which ignores
     * it), are converted to
     * {@link dynamic.mapper.processor.model.CumulocityObject} (e.g. custom routing);
     * all other objects are treated as {@link dynamic.mapper.processor.model.DeviceMessage}.
     */
    private void processMessageElement(Value element, List<Object> outputMessages, String tenant, long index)
            throws ProcessingException {
        if (element == null || element.isNull()) {
            log.debug("{} - Skipping null element", tenant);
            return;
        }

        try {
            if (!JavaScriptInteropHelper.isRawDeviceMessage(element)
                    && JavaScriptInteropHelper.isCumulocityObject(element)) {
                // e.g. cumulocityType: "custom" — route to processCumulocityObject
                var cumulocityObj = JavaScriptInteropHelper.convertToCumulocityObject(element);
                outputMessages.add(cumulocityObj);
                log.debug("{} - Processed CumulocityObject: type={}", tenant, cumulocityObj.getCumulocityType());
            } else {
                // default outbound path
                DeviceMessage deviceMsg = JavaScriptInteropHelper.convertToDeviceMessage(element);
                outputMessages.add(deviceMsg);
                log.debug("{} - Processed DeviceMessage: topic={}", tenant, deviceMsg.getTopic());
            }
        } catch (Exception e) {
            // See FlowInboundProcessor.processResultElement: dropping a malformed message and
            // carrying on hid the mistake behind a "successful" run.
            log.error("{} - Error processing message element {}: {}", tenant, index, e.getMessage(), e);
            throw new ProcessingException(
                    String.format("onMessage returned an invalid message at index %d: %s", index, e.getMessage()), e);
        }
    }

    /**
     * Create alarms for any errors or warnings that occurred during processing.
     */
    private void createAlarmsForProcessing(ProcessingContext<?> context, String tenant) {
        // A test run raises no processing alarms: the problem is in the test result already, and the
        // source may be a real device (an outbound test's source id comes from the test payload).
        if (context.affectsMappingStatus() && context.getSourceId() != null && !context.getAlarms().isEmpty()) {
            ManagedObjectRepresentation sourceMor = new ManagedObjectRepresentation();
            sourceMor.setId(new GId(context.getSourceId()));
            context.getAlarms()
                    .forEach(alarm -> c8yAgent.createAlarm("WARNING", alarm, Utils.MAPPER_PROCESSING_ALARM,
                            new DateTime(), sourceMor, tenant));
        }
    }

}
