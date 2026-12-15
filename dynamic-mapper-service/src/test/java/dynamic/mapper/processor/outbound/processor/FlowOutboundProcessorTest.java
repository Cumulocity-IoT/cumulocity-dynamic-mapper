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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.Value;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import dynamic.mapper.configuration.ServiceConfiguration;
import dynamic.mapper.model.API;
import dynamic.mapper.model.Direction;
import dynamic.mapper.model.Mapping;
import dynamic.mapper.model.status.MappingStatus;
import dynamic.mapper.processor.model.DeviceMessage;
import dynamic.mapper.processor.model.DataPrepContext;
import dynamic.mapper.processor.util.JavaScriptInteropHelper;
import dynamic.mapper.model.MappingType;
import dynamic.mapper.processor.ProcessingException;
import dynamic.mapper.processor.runtime.ProcessingContext;
import dynamic.mapper.model.TransformationType;
import dynamic.mapper.core.GraalVMContextService;
import dynamic.mapper.mapping.MappingService;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class FlowOutboundProcessorTest {

    @Mock
    private MappingService mappingService;

    @Mock
    private GraalVMContextService graalVMContextService;

    @Mock
    private ServiceConfiguration serviceConfiguration;

    @Mock
    private Context graalContext;

    @Mock
    private Value bindings;

    @Mock
    private Value onMessageFunction;

    @Mock
    private Value resultValue;

    @InjectMocks
    private FlowOutboundProcessor processor;

    private static final String TEST_TENANT = "testTenant";
    private static final String TEST_DEVICE_ID = "6926746";
    private static final String TEST_CLIENT_ID = "test-client-123";

    private Mapping mapping;
    private MappingStatus mappingStatus;
    private ProcessingContext<Object> processingContext;

    @BeforeEach
    void setUp() throws Exception {
        mapping = createSmartFunctionOutboundMapping();
        mappingStatus = new MappingStatus(
                "47266329", "Mapping - 54", "6ecyap6t", Direction.OUTBOUND,
                "smart/#", "external/topic", 0L, 0L, 0L, null);

        processingContext = createProcessingContext();

        // Setup basic mocks
        when(mappingService.getMappingStatus(TEST_TENANT, mapping)).thenReturn(mappingStatus);
        when(serviceConfiguration.getLogPayload()).thenReturn(false);

        // Setup GraalVM mocks
        setupGraalVMMocks();

    }

    private void setupGraalVMMocks() {
        // Mock GraalVM Context and JavaScript execution
        when(graalContext.getBindings("js")).thenReturn(bindings);
        when(bindings.getMember(anyString())).thenReturn(onMessageFunction);
        when(graalContext.asValue(any())).thenReturn(mock(Value.class));

        // Mock the JavaScript function execution result
        when(onMessageFunction.execute(any(), any())).thenReturn(resultValue);
        when(resultValue.hasArrayElements()).thenReturn(true);
        when(resultValue.getArraySize()).thenReturn(1L);

        // Mock the result array element
        Value deviceMessageValue = mock(Value.class);
        when(resultValue.getArrayElement(0)).thenReturn(deviceMessageValue);
    }

    private ProcessingContext<Object> createProcessingContext() {
        ProcessingContext<Object> context = ProcessingContext.<Object>builder()
                .tenant(TEST_TENANT)
                .mapping(mapping)
                .serviceConfiguration(serviceConfiguration)
                .topic("smart/berlin_01")
                .payload(createInputPayload())
                .build();

        // Set up the GraalVM context
        context.setGraalContext(graalContext);
        context.setFlowContext(mock(DataPrepContext.class));

        return context;
    }

    private Map<String, Object> createInputPayload() {
        Map<String, Object> payload = new HashMap<>();
        payload.put("messageId", "temp-msg-123");
        payload.put("clientId", TEST_CLIENT_ID);
        payload.put("time", "2022-08-05T00:14:49.389+02:00");
        payload.put("type", "c8y_TemperatureMeasurement");

        // Add temperature measurement
        Map<String, Object> tempMeasurement = new HashMap<>();
        Map<String, Object> tempValue = new HashMap<>();
        tempValue.put("value", 110.0);
        tempValue.put("unit", "C");
        tempMeasurement.put("T", tempValue);
        payload.put("c8y_TemperatureMeasurement", tempMeasurement);

        return payload;
    }

    /**
     * When AbstractEnrichmentProcessor fails to build the GraalVM context it records the real
     * cause and returns, but the Camel route still reaches this processor. Without a guard it
     * dereferenced a null graalContext, and its own catch block then recorded
     * {@code Cannot invoke "Context.getBindings(String)" because "graalContext" is null} as a
     * SECOND error — burying the actual diagnosis under a NullPointerException. Seen in the field
     * when a system template named a Java class that had moved package.
     *
     * <p>The observable difference is the error count, not an exception: the processor catches
     * its own NPE, so asserting "does not throw" would pass either way.
     */
    @Test
    void testProcessSkipsWhenGraalVMContextSetupFailed() throws Exception {
        processingContext.setGraalContext(null);
        ProcessingException cause = new ProcessingException("Access to host class ... does not exist");
        processingContext.addError(cause);

        processor.process(processingContext);

        assertEquals(1, processingContext.getErrors().size(),
                "The original diagnosis must be the only error; a follow-on NPE buries it");
        assertSame(cause, processingContext.getErrors().iterator().next());
    }

    @Test
    void testProcessRecordsAReasonWhenTheContextIsMissingWithoutAnError() throws Exception {
        processingContext.setGraalContext(null);

        processor.process(processingContext);

        // Never fail silently just because nobody recorded a reason.
        assertEquals(1, processingContext.getErrors().size());
        assertTrue(processingContext.getErrors().iterator().next().getMessage()
                        .contains("No GraalVM context available"),
                "Expected the guard's own reason, not a NullPointerException");
    }

    @Test
    void testProcessSmartFunctionExecution() throws Exception {
        try (MockedStatic<JavaScriptInteropHelper> mockHelper = mockStatic(JavaScriptInteropHelper.class)) {
            // Setup mock behavior
            DeviceMessage expectedMessage = new DeviceMessage();
            expectedMessage.setTopic("measurements/" + TEST_DEVICE_ID);
            expectedMessage.setClientId(TEST_CLIENT_ID);

            mockHelper.when(() -> JavaScriptInteropHelper.convertToDeviceMessage(any()))
                    .thenReturn(expectedMessage);

            // When
            processor.process(processingContext);

            // Then
            Object flowResultObj = processingContext.getFlowResult();
            assertTrue(flowResultObj instanceof List<?>, "Flow result should be a list");
            List<?> flowResult = (List<?>) flowResultObj;
            assertNotNull(flowResult, "Should have set flow result");
            assertEquals(1, flowResult.size(), "Should have one result");

            DeviceMessage result = (DeviceMessage) flowResult.get(0);
            assertEquals("measurements/" + TEST_DEVICE_ID, result.getTopic());

            log.info("✅ Smart function execution test passed");
        }
    }

    @Test
    void testProcessWithEmptyResult() throws Exception {
        // Given - JavaScript function returns empty array
        when(resultValue.getArraySize()).thenReturn(0L);

        // When
        processor.process(processingContext);

        // Then - Should ignore further processing
        assertTrue(processingContext.isIgnoreFurtherProcessing(),
                "Should ignore further processing for empty result");

        log.info("✅ Empty result test passed");
    }

    @Test
    void testProcessWithNonArrayResult() throws Exception {
        // Given - JavaScript function returns non-array
        when(resultValue.hasArrayElements()).thenReturn(false);

        // When
        processor.process(processingContext);

        // Then - Should ignore further processing
        assertFalse(processingContext.isIgnoreFurtherProcessing(),
                "Should not ignore further processing for non-array result");

        log.info("✅ Non-array result test passed");
    }

    @Test
    void testProcessWithMultipleResults() throws Exception {
        // Create test using try-with-resources
        try (MockedStatic<JavaScriptInteropHelper> mockHelper = mockStatic(JavaScriptInteropHelper.class)) {
            // Given - JavaScript function returns multiple messages
            when(resultValue.getArraySize()).thenReturn(2L);

            Value firstMessage = mock(Value.class);
            Value secondMessage = mock(Value.class);
            when(resultValue.getArrayElement(0)).thenReturn(firstMessage);
            when(resultValue.getArrayElement(1)).thenReturn(secondMessage);

            // Setup different responses for different calls
            DeviceMessage firstDeviceMsg = createDeviceMessage("device1", "client1");
            DeviceMessage secondDeviceMsg = createDeviceMessage("device2", "client2");

            // Setup mock to return different messages based on input
            mockHelper.when(() -> JavaScriptInteropHelper.convertToDeviceMessage(firstMessage))
                    .thenReturn(firstDeviceMsg);
            mockHelper.when(() -> JavaScriptInteropHelper.convertToDeviceMessage(secondMessage))
                    .thenReturn(secondDeviceMsg);

            // When
            processor.process(processingContext);

            // Then - Should process all messages
            Object flowResultObj = processingContext.getFlowResult();
            assertTrue(flowResultObj instanceof List<?>, "Flow result should be a list");
            List<?> flowResult = (List<?>) flowResultObj;
            assertNotNull(flowResult, "Flow result should not be null");
            assertEquals(2, flowResult.size(), "Should have processed two messages");

            DeviceMessage result1 = (DeviceMessage) flowResult.get(0);
            DeviceMessage result2 = (DeviceMessage) flowResult.get(1);
            assertEquals("measurements/device1", result1.getTopic());
            assertEquals("measurements/device2", result2.getTopic());

            log.info("✅ Multiple results test passed");
        }
    }

    @Test
    void testProcessWithSharedCode() throws Exception {
        // Given - Context with cached shared code Source
        String sharedCode = "var sharedFunction = function() {};";
        Source sharedSource = Source.newBuilder("js", sharedCode, "sharedCode.js")
                .cached(true)
                .buildLiteral();
        processingContext.setSharedSource(sharedSource);

        // When
        processor.process(processingContext);

        // Then - shared code + main code = 2 eval calls (atob/btoa are injected host functions, not evaluated)
        verify(graalContext, times(2)).eval(any(Source.class));

        log.info("✅ Shared code test passed");
    }

    @Test
    void testProcessWithSystemCode() throws Exception {
        // Given - Context with system code
        String systemCodeBase64 = Base64.getEncoder().encodeToString("var systemFunction = function() {};".getBytes());
        processingContext.setSystemCode(systemCodeBase64);

        // When
        processor.process(processingContext);

        // Then - main code = 1 eval call (system code cached as Source, atob/btoa injected, not evaluated)
        verify(graalContext, times(1)).eval(any(Source.class));

        log.info("✅ System code test passed");
    }

    @Test
    void testProcessHandlesJavaScriptError() throws Exception {
        // Given - JavaScript function throws error
        when(onMessageFunction.execute(any(), any())).thenThrow(new RuntimeException("JavaScript error"));

        // When
        processor.process(processingContext);

        // Then - Should handle error gracefully
        verify(mappingService).increaseAndHandleFailureCount(eq(TEST_TENANT), eq(mapping), any());
        assertFalse(processingContext.getErrors().isEmpty(), "Should have recorded error");

        log.info("✅ JavaScript error handling test passed");
    }

    @Test
    void testProcessWithDebugLogging() throws Exception {
        // Given - Mapping with debug enabled
        mapping.setDebug(true);

        // When
        processor.process(processingContext);

        // Then - Should process normally (debug logging is internal)
        verify(onMessageFunction).execute(any(), any());

        log.info("✅ Debug logging test passed");
    }

    private DeviceMessage createDeviceMessage(String deviceId, String clientId) {
        DeviceMessage msg = new DeviceMessage();
        msg.setTopic("measurements/" + deviceId);
        msg.setClientId(clientId);
        msg.setPayload(new HashMap<>());
        return msg;
    }

    private Mapping createSmartFunctionOutboundMapping() {
        String smartFunctionCode = """
                function onMessage(msg, context) {
                    var payload = msg.getPayload();
                    return [{
                        topic: `measurements/${payload["source"]["id"]}`,
                        payload: {
                            "time":  new Date().toISOString(),
                            "c8y_Steam": {
                                "Temperature": {
                                    "unit": "C",
                                    "value": payload["c8y_TemperatureMeasurement"]["T"]["value"]
                                }
                            }
                        },
                        externalSource: [{"type":"c8y_Serial", "externalId": payload.get('clientId')}]
                    }];
                }
                """;

        // Encode to Base64 as expected by the processor
        String encodedCode = Base64.getEncoder().encodeToString(smartFunctionCode.getBytes());

        return Mapping.builder()
                .id("47266329")
                .identifier("6ecyap6t")
                .name("Mapping - 54")
                .publishTopic("smart/#")
                .publishTopicSample("smart/berlin_01")
                .targetAPI(API.MEASUREMENT)
                .direction(Direction.OUTBOUND)
                .mappingType(MappingType.JSON)
                .transformationType(TransformationType.SMART_FUNCTION)
                .debug(false)
                .active(true)
                .code(encodedCode)
                .build();
    }

    @Test
    void testProcessWithNullResult() throws Exception {
        try (MockedStatic<JavaScriptInteropHelper> mockHelper = mockStatic(JavaScriptInteropHelper.class)) {
            // Given - JavaScript function returns null
            when(resultValue.isNull()).thenReturn(true);

            // When
            processor.process(processingContext);

            // Then - Should handle null gracefully
            assertTrue(processingContext.isIgnoreFurtherProcessing(),
                    "Should ignore further processing for null result");
            assertFalse(processingContext.getWarnings().isEmpty(),
                    "Should have warning about null result");

            log.info("✅ Null result test passed");
        }
    }

    @Test
    void testProcessWithUndefinedResult() throws Exception {
        try (MockedStatic<JavaScriptInteropHelper> mockHelper = mockStatic(JavaScriptInteropHelper.class)) {
            // Given - JavaScript function returns undefined
            when(resultValue.toString()).thenReturn("undefined");

            // When
            processor.process(processingContext);

            // Then - Should handle undefined gracefully
            assertTrue(processingContext.isIgnoreFurtherProcessing(),
                    "Should ignore further processing for undefined result");

            log.info("✅ Undefined result test passed");
        }
    }

    @Test
    void testProcessWithEmptyObject() throws Exception {
        try (MockedStatic<JavaScriptInteropHelper> mockHelper = mockStatic(JavaScriptInteropHelper.class)) {
            // Given - JavaScript function returns empty object
            when(resultValue.hasArrayElements()).thenReturn(false);
            when(resultValue.hasMembers()).thenReturn(true);
            when(resultValue.getMemberKeys()).thenReturn(Set.of());

            // When
            processor.process(processingContext);

            // Then - Should handle empty object gracefully
            assertTrue(processingContext.isIgnoreFurtherProcessing(),
                    "Should ignore further processing for empty object");

            log.info("✅ Empty object test passed");
        }
    }

    @Test
    void testProcessWithBothSharedAndSystemCode() throws Exception {
        try (MockedStatic<JavaScriptInteropHelper> mockHelper = mockStatic(JavaScriptInteropHelper.class)) {
            // Given - Context with both cached Source objects
            String sharedCode = "var sharedFn = function() {};";
            Source sharedSource = Source.newBuilder("js", sharedCode, "sharedCode.js")
                    .cached(true)
                    .buildLiteral();

            String systemCode = "var systemFn = function() {};";
            Source systemSource = Source.newBuilder("js", systemCode, "systemCode.js")
                    .cached(true)
                    .buildLiteral();

            processingContext.setSharedSource(sharedSource);
            processingContext.setSystemSource(systemSource);

            DeviceMessage expectedMessage = new DeviceMessage();
            expectedMessage.setTopic("test/topic");
            mockHelper.when(() -> JavaScriptInteropHelper.convertToDeviceMessage(any()))
                    .thenReturn(expectedMessage);

            // When
            processor.process(processingContext);

            // Then - shared + system + main = 3 eval calls (atob/btoa injected, not evaluated)
            verify(graalContext, times(3)).eval(any(Source.class));

            log.info("✅ Both shared and system code test passed");
        }
    }

    @Test
    void testProcessElementWithNullValue() throws Exception {
        try (MockedStatic<JavaScriptInteropHelper> mockHelper = mockStatic(JavaScriptInteropHelper.class)) {
            // Given - Result array with null element
            when(resultValue.getArraySize()).thenReturn(2L);
            when(resultValue.getArrayElement(0)).thenReturn(null);

            Value validMessage = mock(Value.class);
            when(resultValue.getArrayElement(1)).thenReturn(validMessage);

            DeviceMessage validDeviceMsg = createDeviceMessage("device1", "client1");
            mockHelper.when(() -> JavaScriptInteropHelper.convertToDeviceMessage(validMessage))
                    .thenReturn(validDeviceMsg);

            // When
            processor.process(processingContext);

            // Then - Should skip null and process valid message
            Object flowResultObj = processingContext.getFlowResult();
            assertTrue(flowResultObj instanceof List<?>, "Flow result should be a list");
            List<?> flowResult = (List<?>) flowResultObj;
            assertEquals(1, flowResult.size(), "Should have processed only one valid message");

            log.info("✅ Null element handling test passed");
        }
    }

    @Test
    void testExtractWarningsFromFlowContext() throws Exception {
        try (MockedStatic<JavaScriptInteropHelper> mockHelper = mockStatic(JavaScriptInteropHelper.class)) {
            // Given - Flow context with warnings
            DataPrepContext flowContext = mock(DataPrepContext.class);
            processingContext.setFlowContext(flowContext);

            Value warningsValue = mock(Value.class);
            when(flowContext.getState(DataPrepContext.WARNINGS)).thenReturn(warningsValue);
            when(warningsValue.hasArrayElements()).thenReturn(true);
            when(warningsValue.getArraySize()).thenReturn(2L);

            Value warning1 = mock(Value.class);
            Value warning2 = mock(Value.class);
            when(warningsValue.getArrayElement(0)).thenReturn(warning1);
            when(warningsValue.getArrayElement(1)).thenReturn(warning2);
            when(warning1.isString()).thenReturn(true);
            when(warning2.isString()).thenReturn(true);
            when(warning1.asString()).thenReturn("Warning 1");
            when(warning2.asString()).thenReturn("Warning 2");

            DeviceMessage expectedMessage = new DeviceMessage();
            mockHelper.when(() -> JavaScriptInteropHelper.convertToDeviceMessage(any()))
                    .thenReturn(expectedMessage);

            // When
            processor.process(processingContext);

            // Then - Should extract warnings
            List<String> warnings = processingContext.getWarnings();
            assertNotNull(warnings, "Warnings should be extracted");
            assertTrue(warnings.size() >= 2, "Should have at least 2 warnings");

            log.info("✅ Warning extraction test passed");
        }
    }
}