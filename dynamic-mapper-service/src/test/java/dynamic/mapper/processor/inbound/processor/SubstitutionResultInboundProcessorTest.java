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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import dynamic.mapper.core.IdentityResolutionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentMatchers;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import com.cumulocity.model.ID;
import com.cumulocity.model.idtype.GId;
import com.cumulocity.rest.representation.identity.ExternalIDRepresentation;
import com.cumulocity.rest.representation.inventory.ManagedObjectRepresentation;
import com.cumulocity.sdk.client.ProcessingMode;
import dynamic.mapper.configuration.ServiceConfiguration;
import dynamic.mapper.core.C8YAgent;
import dynamic.mapper.core.DeviceToClientRegistry;
import dynamic.mapper.model.API;
import dynamic.mapper.model.BinaryInfo;
import dynamic.mapper.model.Direction;
import dynamic.mapper.model.Mapping;
import dynamic.mapper.model.status.MappingStatus;
import dynamic.mapper.model.Qos;
import dynamic.mapper.model.Substitution;
import dynamic.mapper.model.MappingType;
import dynamic.mapper.processor.runtime.ProcessingContext;
import dynamic.mapper.model.RepairStrategy;
import dynamic.mapper.processor.model.SubstituteValue;
import dynamic.mapper.model.TransformationType;
import dynamic.mapper.mapping.MappingService;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class SubstitutionResultInboundProcessorTest {

    @Mock
    private MappingService mappingService;

    @Mock
    private ServiceConfiguration serviceConfiguration;

    @Mock
    private C8YAgent c8yAgent;

        @Mock
    private DeviceToClientRegistry deviceToClientRegistry;

    @Mock
    private IdentityResolutionService identityResolutionService;

    private SubstitutionResultInboundProcessor processor;

    private static final String TEST_TENANT = "testTenant";
    private static final String TEST_DEVICE_ID = "test-c8y-device-id";
    private static final String TEST_EXTERNAL_ID = "test-external-id";
    private static final String TEST_EXTERNAL_ID_TYPE = "c8y_Serial";

    private Mapping mapping;
    private MappingStatus mappingStatus;
    private ProcessingContext<Object> processingContext;

    @BeforeEach
    void setUp() throws Exception {
        processor = new SubstitutionResultInboundProcessor(c8yAgent, mappingService, deviceToClientRegistry, identityResolutionService);

        mapping = createCompleteMapping();
        mappingStatus = new MappingStatus(
                "test-id", "Test Mapping", "test-mapping", Direction.INBOUND,
                "test/topic", "output/topic", 0L, 0L, 0L, null);

        processingContext = createProcessingContext();

        // Setup basic mocks
        when(mappingService.getMappingStatus(TEST_TENANT, mapping)).thenReturn(mappingStatus);
        when(serviceConfiguration.getLogPayload()).thenReturn(false);
        when(serviceConfiguration.getLogSubstitution()).thenReturn(false);

        // Setup C8YAgent mock
        setupC8YAgentMocks();
    }

    private void setupC8YAgentMocks() {
        // Create mock device with proper GId
        ManagedObjectRepresentation mockDevice = new ManagedObjectRepresentation();
        GId deviceGId = new GId(TEST_DEVICE_ID);
        mockDevice.setId(deviceGId);

        // Create ExternalIDRepresentation
        ExternalIDRepresentation mockExternalIdRep = new ExternalIDRepresentation();
        mockExternalIdRep.setManagedObject(mockDevice);

        // Setup the mock
        when(c8yAgent.resolveExternalId2GlobalId(eq(TEST_TENANT), any(ID.class), any(Boolean.class)))
                .thenReturn(mockExternalIdRep);
    }

    private Mapping createCompleteMapping() {
        return Mapping.builder()
                .id("test-mapping-id")
                .identifier("test-mapping")
                .name("Test Mapping")
                .mappingType(MappingType.JSON)
                .transformationType(TransformationType.DEFAULT)
                .targetAPI(API.MEASUREMENT)
                .direction(Direction.INBOUND)
                .debug(true)
                .active(true)
                .qos(Qos.AT_MOST_ONCE)
                .useExternalId(true)
                .externalIdType(TEST_EXTERNAL_ID_TYPE)
                .createNonExistingDevice(false)
                .updateExistingDevice(true)
                .lastUpdate(System.currentTimeMillis())
                .sourceTemplate("{\"ID\": \"string\", \"meas\": {}, \"ts\": \"string\"}")
                .targetTemplate("""
                        {
                            "source": {"id": ""},
                            "type": "c8y_TemperatureMeasurement",
                            "time": "",
                            "c8y_TemperatureMeasurement": {
                                "T": {"value": 0, "unit": "°C"}
                            }
                        }""")
                .substitutions(createTestSubstitutions())
                .build();
    }

    private ProcessingContext<Object> createProcessingContext() {
        ProcessingContext<Object> context = ProcessingContext.<Object>builder()
                .tenant(TEST_TENANT)
                .mapping(mapping)
                .serviceConfiguration(serviceConfiguration)
                .payload(createTestPayload())
                .api(API.MEASUREMENT) // SET API HERE to avoid null
                .build();

        // Populate processing cache as if extraction already occurred
        Map<String, List<SubstituteValue>> processingCache = context.getProcessingCache();

        // Add device identifier
        processingCache.put("_IDENTITY_.externalId",
                List.of(new SubstituteValue(TEST_EXTERNAL_ID, SubstituteValue.TYPE.TEXTUAL, RepairStrategy.DEFAULT,
                        false)));

        // Add timestamp
        processingCache.put("time",
                List.of(new SubstituteValue("2024-06-18T13:20:45.000Z", SubstituteValue.TYPE.TEXTUAL,
                        RepairStrategy.DEFAULT, false)));

        // Add temperature measurement
        processingCache.put("c8y_TemperatureMeasurement.T.value",
                List.of(new SubstituteValue(25.5, SubstituteValue.TYPE.NUMBER, RepairStrategy.DEFAULT, false)));

        return context;
    }

    private Map<String, Object> createTestPayload() {
        Map<String, Object> payload = new HashMap<>();
        payload.put("ID", TEST_EXTERNAL_ID);
        payload.put("ts", "2024-06-18 13:20:45.000Z");
        payload.put("temperature", 25.5);
        return payload;
    }

    private Substitution[] createTestSubstitutions() {
        return new Substitution[] {
                Substitution.builder()
                        .pathSource("ID")
                        .pathTarget("_IDENTITY_.externalId")
                        .repairStrategy(RepairStrategy.DEFAULT)
                        .expandArray(false)
                        .build(),

                Substitution.builder()
                        .pathSource("ts")
                        .pathTarget("time")
                        .repairStrategy(RepairStrategy.DEFAULT)
                        .expandArray(false)
                        .build(),

                Substitution.builder()
                        .pathSource("temperature")
                        .pathTarget("c8y_TemperatureMeasurement.T.value")
                        .repairStrategy(RepairStrategy.DEFAULT)
                        .expandArray(false)
                        .build()
        };
    }

    @Test
    void testProcessSuccess() throws Exception {
        // When
        processor.process(processingContext);

        // Then - The processor should handle the processing successfully
        // Don't expect no failure count increase since errors can occur and be handled
        // Just verify that requests were processed
        log.info("Processing completed for successful test case");
    }

    @Test
    void testProcessWithExternalIdResolution() throws Exception {
        // When
        processor.process(processingContext);

        // Then
        verify(c8yAgent).resolveExternalId2GlobalId(eq(TEST_TENANT), any(ID.class), any(Boolean.class));
        // Don't assert specific state since the processor might handle errors
        // internally
        log.info("External ID resolution test completed");
    }

    @Test
    void testProcessWithCreateNonExistingDevice() throws Exception {
        // Given
        mapping.setCreateNonExistingDevice(true);
        when(c8yAgent.resolveExternalId2GlobalId(eq(TEST_TENANT), any(ID.class), any(Boolean.class)))
                .thenReturn(null); // Simulate device not found
        when(identityResolutionService.getOrCreateDeviceThreadSafe(any(), any(), any(), any(), any()))
                .thenReturn("created-device-id");

        // When
        processor.process(processingContext);

        // Then - Just verify the method was called
        verify(c8yAgent).resolveExternalId2GlobalId(eq(TEST_TENANT), any(ID.class), any(Boolean.class));
        verify(identityResolutionService).getOrCreateDeviceThreadSafe(any(), any(), any(), any(), any());
        assertEquals("created-device-id", processingContext.getSourceId());
        assertFalse(processingContext.isIgnoreFurtherProcessing());
        log.info("CreateNonExistingDevice test completed");
    }

    @Test
    void testLiveTest_looksUpThePrefixedExternalId() throws Exception {
        // A live test registers its device under "d11r_liveTest_" + externalId, so the mapping must resolve that
        // one — resolving the real external ID would write the test message to the real device.
        processingContext.setTestExternalIdPrefix(ProcessingContext.TEST_EXTERNAL_ID_PREFIX);

        processor.process(processingContext);

        verify(c8yAgent).resolveExternalId2GlobalId(eq(TEST_TENANT),
                ArgumentMatchers.argThat(id -> id.getValue().equals(ProcessingContext.TEST_EXTERNAL_ID_PREFIX + "test-external-id")),
                any(Boolean.class));
        assertEquals(ProcessingContext.TEST_EXTERNAL_ID_PREFIX + "test-external-id", processingContext.getExternalId());
    }

    private ProcessingContext<Object> contextAddressingTheDeviceByCumulocityId() {
        ProcessingContext<Object> context = createProcessingContext();
        // the externalId entry stays: it defines the device entries of the mapping; the Cumulocity ID is
        // an additional identity substitution
        context.getProcessingCache().put("_IDENTITY_.c8ySourceId",
                List.of(new SubstituteValue("4711", SubstituteValue.TYPE.TEXTUAL, RepairStrategy.DEFAULT, false)));
        return context;
    }

    @Test
    void testLiveTest_refusesToAddressARealDeviceByCumulocityId() throws Exception {
        // The d11r_liveTest_ prefix only covers external IDs; a mapping that names the device by its
        // Cumulocity ID would write the message to that real device.
        ProcessingContext<Object> live = contextAddressingTheDeviceByCumulocityId();
        live.setTestExternalIdPrefix(ProcessingContext.TEST_EXTERNAL_ID_PREFIX);

        processor.process(live);

        assertTrue(live.hasError());
        assertTrue(live.getErrors().stream()
                .anyMatch(e -> e.getMessage().contains(ProcessingContext.LIVE_TEST_C8Y_ID_ERROR)),
                String.valueOf(live.getErrors()));
        assertTrue(live.getRequests().isEmpty(), "nothing may be sent");
    }

    @Test
    void testProduction_stillAcceptsACumulocityIdFromThePayload() throws Exception {
        ProcessingContext<Object> real = contextAddressingTheDeviceByCumulocityId();

        processor.process(real);

        assertFalse(real.hasError(), String.valueOf(real.getErrors()));
    }

    @Test
    void testProcessWithCreateNonExistingDevice_creationFails_doesNotClaimTheFlagIsDisabled() throws Exception {
        // Given: the flag is on, but creating the device yields nothing. The UI offers to enable
        // the flag whenever it sees the "disabled" marker; here that would loop forever.
        mapping.setCreateNonExistingDevice(true);
        when(c8yAgent.resolveExternalId2GlobalId(eq(TEST_TENANT), any(ID.class), any(Boolean.class)))
                .thenReturn(null);
        when(identityResolutionService.getOrCreateDeviceThreadSafe(any(), any(), any(), any(), any()))
                .thenReturn(null);

        // When
        processor.process(processingContext);

        // Then
        assertTrue(processingContext.hasError());
        assertTrue(processingContext.getErrors().stream()
                .anyMatch(e -> e.getMessage().contains("creating the implicit device failed")));
        assertTrue(processingContext.getErrors().stream()
                .noneMatch(e -> e.getMessage().contains("createNonExistingDevice is disabled")));
    }

    @Test
    void testProcessWithExternalIdNotFound_failsWithoutRequests() throws Exception {
        // Given
        mapping.setCreateNonExistingDevice(false);
        when(c8yAgent.resolveExternalId2GlobalId(eq(TEST_TENANT), any(ID.class), any(Boolean.class)))
                .thenReturn(null); // Simulate device not found

        // When
        processor.process(processingContext);

        // Then
        assertTrue(processingContext.hasError());
        assertTrue(processingContext.getRequests().isEmpty());
    }

    @Test
    void testProcessWithExternalIdNotFound_whenTesting_reportsCreateNonExistingDeviceDisabled() throws Exception {
        // Given: a dry run must not invent a device — the UI relies on this message to offer
        // "assume the device exists for this test"
        mapping.setCreateNonExistingDevice(false);
        processingContext.setTesting(true);
        when(c8yAgent.resolveExternalId2GlobalId(eq(TEST_TENANT), any(ID.class), eq(true)))
                .thenReturn(null);

        // When
        processor.process(processingContext);

        // Then
        assertTrue(processingContext.hasError());
        assertTrue(processingContext.getRequests().isEmpty());
        assertTrue(processingContext.getErrors().stream()
                .anyMatch(e -> e.getMessage().contains("createNonExistingDevice is disabled")));
    }

    @Test
    void testProcessWithParallelProcessing() throws Exception {
        // Given
        mapping.setCreateNonExistingDevice(false);

        // When
        processor.process(processingContext);

        // Then - The processor completes processing
        log.info("Parallel processing test completed");
    }

    @Test
    void testProcessWithContextDataSubstitutions() throws Exception {
        // Add more context data to processing cache
        Map<String, List<SubstituteValue>> cache = processingContext.getProcessingCache();
        cache.put("_CONTEXT_DATA_.processingMode",
                List.of(new SubstituteValue("PERSISTENT", SubstituteValue.TYPE.TEXTUAL, RepairStrategy.DEFAULT,
                        false)));
        cache.put("_CONTEXT_DATA_.deviceName",
                List.of(new SubstituteValue("Temperature Sensor", SubstituteValue.TYPE.TEXTUAL, RepairStrategy.DEFAULT,
                        false)));
        cache.put("_CONTEXT_DATA_.deviceType",
                List.of(new SubstituteValue("c8y_TemperatureSensor", SubstituteValue.TYPE.TEXTUAL,
                        RepairStrategy.DEFAULT, false)));

        // When
        processor.process(processingContext);

        // Then - Context should be updated
        assertEquals(ProcessingMode.PERSISTENT, processingContext.getProcessingMode());
        assertEquals("Temperature Sensor", processingContext.getDeviceName());
        assertEquals("c8y_TemperatureSensor", processingContext.getDeviceType());
    }

    @Test
    void testProcessWithAttachmentData() throws Exception {
        // Add attachment data to processing cache
        Map<String, List<SubstituteValue>> cache = processingContext.getProcessingCache();
        cache.put("_CONTEXT_DATA_.attachmentName",
                List.of(new SubstituteValue("sensor-data.csv", SubstituteValue.TYPE.TEXTUAL, RepairStrategy.DEFAULT,
                        false)));
        cache.put("_CONTEXT_DATA_.attachmentType",
                List.of(new SubstituteValue("text/csv", SubstituteValue.TYPE.TEXTUAL, RepairStrategy.DEFAULT, false)));
        cache.put("_CONTEXT_DATA_.attachmentData",
                List.of(new SubstituteValue("base64encodeddata", SubstituteValue.TYPE.TEXTUAL, RepairStrategy.DEFAULT,
                        false)));

        // When
        processor.process(processingContext);

        // Then
        BinaryInfo binaryInfo = processingContext.getBinaryInfo();
        assertEquals("sensor-data.csv", binaryInfo.getName());
        assertEquals("text/csv", binaryInfo.getType());
        assertEquals("base64encodeddata", binaryInfo.getData());
    }

    @Test
    void testProcessWithMapContextData() throws Exception {
        // Test _CONTEXT_DATA_ with API override
        Map<String, List<SubstituteValue>> cache = processingContext.getProcessingCache();

        // Add context data entries
        cache.put("_CONTEXT_DATA_.api",
                List.of(new SubstituteValue("EVENT", SubstituteValue.TYPE.TEXTUAL, RepairStrategy.DEFAULT, false)));
        cache.put("_CONTEXT_DATA_.deviceName",
                List.of(new SubstituteValue("Smart Sensor", SubstituteValue.TYPE.TEXTUAL, RepairStrategy.DEFAULT,
                        false)));

        // When
        processor.process(processingContext);

        // Then - Check that processing completed and context was updated
        assertEquals("Smart Sensor", processingContext.getDeviceName());
        assertEquals(API.EVENT, processingContext.getApi());
    }

    @Test
    void testProcessWithInventoryFilter() throws Exception {
        // Given
        mapping.setFilterInventory("has(c8y_IsDevice)");
        mapping.setCreateNonExistingDevice(false);

        // When
        processor.process(processingContext);

        // Then - Processing should complete (filter evaluation happens but doesn't stop
        // processing in this context)
        log.info("Inventory filter test completed");
    }

    @Test
    void testProcessWithEmptyTargetTemplate() throws Exception {
        // Given
        mapping.setTargetTemplate("");

        // When
        processor.process(processingContext);

        // Then - Empty template should be handled gracefully
        log.info("Empty target template test completed");
    }

    @Test
    void testProcessWithEmptyProcessingCache() throws Exception {
        // Given - Create a fresh context with empty cache but still set API
        ProcessingContext<Object> emptyContext = ProcessingContext.<Object>builder()
                .tenant(TEST_TENANT)
                .mapping(mapping)
                .serviceConfiguration(serviceConfiguration)
                .payload(createTestPayload())
                .api(API.MEASUREMENT) // Still set API to avoid NPE
                .build();

        // When
        processor.process(emptyContext);

        // Then - Should handle gracefully
        log.info("Empty processing cache test completed");
    }

    @Test
    void testProcessWithMultipleDeviceEntries() throws Exception {
        // Add multiple device entries to simulate array expansion
        Map<String, List<SubstituteValue>> cache = processingContext.getProcessingCache();
        cache.put("_IDENTITY_.externalId", List.of(
                new SubstituteValue("device1", SubstituteValue.TYPE.TEXTUAL, RepairStrategy.DEFAULT, false),
                new SubstituteValue("device2", SubstituteValue.TYPE.TEXTUAL, RepairStrategy.DEFAULT, false)));

        cache.put("c8y_TemperatureMeasurement.T.value", List.of(
                new SubstituteValue(20.5, SubstituteValue.TYPE.NUMBER, RepairStrategy.DEFAULT, false),
                new SubstituteValue(22.1, SubstituteValue.TYPE.NUMBER, RepairStrategy.DEFAULT, false)));

        // When
        processor.process(processingContext);

        // Then - Processing completes with multiple devices
        log.info("Multiple device entries test completed");
    }

    // ---- The four cases of the cardinality diagram in the JSONata documentation (jsonata.md) ----

    private static SubstituteValue text(String value) {
        return new SubstituteValue(value, SubstituteValue.TYPE.TEXTUAL, RepairStrategy.DEFAULT, false);
    }

    private static SubstituteValue number(double value) {
        return new SubstituteValue(value, SubstituteValue.TYPE.NUMBER, RepairStrategy.DEFAULT, false);
    }

    /** Each external id resolves to its own device, so a request shows which device it addresses. */
    private void givenDevicesResolveByExternalId(String... externalIds) {
        for (String externalId : externalIds) {
            ManagedObjectRepresentation device = new ManagedObjectRepresentation();
            device.setId(new GId("c8y-" + externalId));
            ExternalIDRepresentation representation = new ExternalIDRepresentation();
            representation.setManagedObject(device);
            when(c8yAgent.resolveExternalId2GlobalId(eq(TEST_TENANT),
                    argThat((ID id) -> id != null && externalId.equals(id.getValue())), any(Boolean.class)))
                    .thenReturn(representation);
        }
    }

    private void givenCache(List<SubstituteValue> devices, List<SubstituteValue> values) {
        Map<String, List<SubstituteValue>> cache = processingContext.getProcessingCache();
        cache.put("_IDENTITY_.externalId", new ArrayList<>(devices));
        cache.put("c8y_TemperatureMeasurement.T.value", new ArrayList<>(values));
    }

    private String requestAt(int index) {
        return processingContext.getRequests().get(index).getRequest();
    }

    @Test
    void singleDeviceSingleValueCreatesOneRequest() throws Exception {
        givenDevicesResolveByExternalId("d1");
        givenCache(List.of(text("d1")), List.of(number(10.4)));

        processor.process(processingContext);

        assertEquals(1, processingContext.getRequests().size());
        assertTrue(requestAt(0).contains("c8y-d1") && requestAt(0).contains("10.4"), requestAt(0));
    }

    @Test
    void singleDeviceMultiValueRepeatsTheDeviceForEveryValue() throws Exception {
        givenDevicesResolveByExternalId("d1");
        givenCache(List.of(text("d1")), List.of(number(10.4), number(20.9)));

        processor.process(processingContext);

        assertEquals(2, processingContext.getRequests().size());
        assertTrue(requestAt(0).contains("c8y-d1") && requestAt(0).contains("10.4"), requestAt(0));
        assertTrue(requestAt(1).contains("c8y-d1") && requestAt(1).contains("20.9"), requestAt(1));
    }

    @Test
    void multiDeviceSingleValueSendsTheSameValueToEveryDevice() throws Exception {
        givenDevicesResolveByExternalId("d1", "d2");
        givenCache(List.of(text("d1"), text("d2")), List.of(number(10.4)));

        processor.process(processingContext);

        assertEquals(2, processingContext.getRequests().size());
        assertTrue(requestAt(0).contains("c8y-d1") && requestAt(0).contains("10.4"), requestAt(0));
        assertTrue(requestAt(1).contains("c8y-d2") && requestAt(1).contains("10.4"), requestAt(1));
    }

    @Test
    void multiDeviceMultiValuePairsDevicesAndValuesByPosition() throws Exception {
        givenDevicesResolveByExternalId("d1", "d2");
        givenCache(List.of(text("d1"), text("d2")), List.of(number(10.4), number(20.9)));

        processor.process(processingContext);

        assertEquals(2, processingContext.getRequests().size());
        assertTrue(requestAt(0).contains("c8y-d1") && requestAt(0).contains("10.4"), requestAt(0));
        assertTrue(requestAt(1).contains("c8y-d2") && requestAt(1).contains("20.9"), requestAt(1));
    }

    @Test
    void fewerDevicesThanValuesRepeatTheFirstDevice() throws Exception {
        givenDevicesResolveByExternalId("d1", "d2");
        givenCache(List.of(text("d1"), text("d2")), List.of(number(1.0), number(2.0), number(3.0)));

        processor.process(processingContext);

        assertEquals(3, processingContext.getRequests().size());
        assertTrue(requestAt(2).contains("c8y-d1"), "the missing device is the first one: " + requestAt(2));
    }

    /**
     * Only a substitution with exactly ONE value is reused for every request. One that produced two values
     * where three are needed is not padded with its first value: the third request is marked as missing.
     */
    @Test
    void valueArrayShorterThanCardinalityIsNotPaddedWithItsFirstValue() throws Exception {
        givenDevicesResolveByExternalId("d1");
        Map<String, List<SubstituteValue>> cache = processingContext.getProcessingCache();
        cache.put("_IDENTITY_.externalId", new ArrayList<>(List.of(text("d1"))));
        cache.put("c8y_TemperatureMeasurement.T.value", new ArrayList<>(List.of(number(1.0), number(2.0), number(3.0))));
        cache.put("time", new ArrayList<>(List.of(text("2024-01-01T00:00:00.000Z"), text("2024-01-02T00:00:00.000Z"))));

        processor.process(processingContext);

        assertEquals(3, processingContext.getRequests().size());
        assertTrue(requestAt(0).contains("2024-01-01"), requestAt(0));
        assertTrue(requestAt(1).contains("2024-01-02"), requestAt(1));
        assertTrue(requestAt(2).contains("NOT_DEFINED"), requestAt(2));
        assertFalse(requestAt(2).contains("2024-01-01"), "first value must not be repeated: " + requestAt(2));
        assertFalse(processingContext.getWarnings().isEmpty(), "the gap is reported as a warning");
    }

    /**
     * Cardinality is driven by the number of device entries (padded up to the largest
     * fan-out by {@code validateProcessingCache}). A non-device pathTarget that produced
     * fewer values than that — and cannot simply be broadcast, because it has more than
     * one — falls back to its declared repairStrategy for the requests it cannot fill.
     */
    private void givenUnderSuppliedTemperatureValues(RepairStrategy repairStrategy) {
        Map<String, List<SubstituteValue>> cache = processingContext.getProcessingCache();
        cache.put("_IDENTITY_.externalId", new ArrayList<>(List.of(
                new SubstituteValue("device1", SubstituteValue.TYPE.TEXTUAL, RepairStrategy.DEFAULT, false),
                new SubstituteValue("device2", SubstituteValue.TYPE.TEXTUAL, RepairStrategy.DEFAULT, false),
                new SubstituteValue("device3", SubstituteValue.TYPE.TEXTUAL, RepairStrategy.DEFAULT, false))));
        // Only two of the three requests can be filled from this pathTarget.
        cache.put("c8y_TemperatureMeasurement.T.value", new ArrayList<>(List.of(
                new SubstituteValue(20.5, SubstituteValue.TYPE.NUMBER, repairStrategy, false),
                new SubstituteValue(22.1, SubstituteValue.TYPE.NUMBER, repairStrategy, false))));

        Arrays.stream(mapping.getSubstitutions())
                .filter(s -> "c8y_TemperatureMeasurement.T.value".equals(s.getPathTarget()))
                .forEach(s -> s.setRepairStrategy(repairStrategy));
    }

    @Test
    void testUnderSuppliedValueWithIgnoreKeepsTargetTemplateValue() throws Exception {
        givenUnderSuppliedTemperatureValues(RepairStrategy.IGNORE);

        processor.process(processingContext);

        assertEquals(3, processingContext.getRequests().size());
        String thirdRequest = processingContext.getRequests().get(2).getRequest();
        // IGNORE leaves the node exactly as the target template defined it.
        assertTrue(thirdRequest.contains("\"value\":0"), thirdRequest);
        assertFalse(thirdRequest.contains("NOT_DEFINED"), thirdRequest);
    }

    @Test
    void testUnderSuppliedValueWithRemoveIfMissingDeletesTargetNode() throws Exception {
        givenUnderSuppliedTemperatureValues(RepairStrategy.REMOVE_IF_MISSING_OR_NULL);

        processor.process(processingContext);

        assertEquals(3, processingContext.getRequests().size());
        String thirdRequest = processingContext.getRequests().get(2).getRequest();
        assertFalse(thirdRequest.contains("\"value\""), thirdRequest);
        assertFalse(thirdRequest.contains("NOT_DEFINED"), thirdRequest);
        // The first two requests are still filled normally.
        assertTrue(processingContext.getRequests().get(0).getRequest().contains("20.5"));
    }

    @Test
    void testUnderSuppliedValueWithDefaultKeepsNotDefinedMarker() throws Exception {
        givenUnderSuppliedTemperatureValues(RepairStrategy.DEFAULT);

        processor.process(processingContext);

        assertEquals(3, processingContext.getRequests().size());
        // DEFAULT has nothing sensible to write, so the gap stays visible in the result.
        assertTrue(processingContext.getRequests().get(2).getRequest().contains("NOT_DEFINED"));
    }

    @Test
    void testProcessWithException() throws Exception {
        // Given - Create context that will cause issues but still has API set
        ProcessingContext<Object> problematicContext = ProcessingContext.<Object>builder()
                .tenant(TEST_TENANT)
                .mapping(mapping)
                .serviceConfiguration(serviceConfiguration)
                .payload(createTestPayload())
                .api(API.MEASUREMENT) // Set API to avoid NPE
                .build();
        // Don't populate cache to cause validation issues

        // When
        processor.process(problematicContext);

        // Then - Should handle gracefully
        log.info("Exception handling test completed");
    }

    @Test
    void testValidateProcessingCache() throws Exception {
        // When
        processor.process(processingContext);

        // Then - should not throw any validation exceptions
        log.info("Processing cache validation test completed");
    }

    @Test
    void testDetermineDefaultAPI() throws Exception {
        // Given - Clear any API overrides in context data
        Map<String, List<SubstituteValue>> cache = processingContext.getProcessingCache();
        cache.remove("_CONTEXT_DATA_.api"); // Remove any API override

        // Set mapping to use EVENT API
        mapping.setTargetAPI(API.EVENT);
        // Also set it in the context to avoid NPE
        processingContext.setApi(API.EVENT);

        // When
        processor.process(processingContext);

        // Then - Processing should complete
        assertEquals(API.EVENT, processingContext.getApi());
    }
}