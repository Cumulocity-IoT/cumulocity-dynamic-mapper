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

package dynamic.mapper.integration;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import com.cumulocity.model.idtype.GId;
import com.cumulocity.rest.representation.identity.ExternalIDRepresentation;
import com.cumulocity.rest.representation.inventory.ManagedObjectRepresentation;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import dynamic.mapper.configuration.ServiceConfiguration;
import dynamic.mapper.connector.core.callback.ConnectorMessage;
import dynamic.mapper.connector.core.client.AConnectorClient;
import dynamic.mapper.core.C8YAgent;
import dynamic.mapper.core.ServiceRegistry;
import dynamic.mapper.model.Mapping;
import dynamic.mapper.model.MappingType;
import dynamic.mapper.model.Direction;
import dynamic.mapper.model.Qos;
import dynamic.mapper.model.status.MappingStatus;
import dynamic.mapper.model.TransformationType;
import dynamic.mapper.processor.inbound.InboundMessageDispatcher;
import dynamic.mapper.processor.inbound.InboundMessageRouter;
import dynamic.mapper.processor.runtime.ProcessingResultWrapper;
import dynamic.mapper.mapping.MappingService;
import lombok.extern.slf4j.Slf4j;

/**
 * Tests of the inbound dispatcher entry point, {@link InboundMessageDispatcher#onMessage} and
 * {@code onTestMessage}, with the downstream {@link InboundMessageRouter} mocked out: what the
 * dispatcher hands to the router (message, resolved mappings, testing flag), the QoS and timeout it
 * reports, and the cases where it must not call the router at all.
 *
 * <p>No payload is transformed here. The transformation of the sample mappings is asserted, with exact
 * extracted values and request bodies, in MappingInboundExecutionIntegrationTest. Fast dispatcher unit
 * tests live in InboundMessageDispatcherTest; this class runs them against the sample mappings.
 */
@Slf4j
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class InboundPipelineIntegrationTest {

    @Mock
    private ServiceRegistry serviceRegistry;

    @Mock
    private MappingService mappingService;

    @Mock
    private C8YAgent c8yAgent;

    @Mock
    private ServiceConfiguration serviceConfiguration;

    @Mock
    private AConnectorClient connectorClient;

    @Mock
    private InboundMessageRouter inboundMessageRouter;

    private InboundMessageDispatcher dispatcher;
    private ExecutorService virtualThreadPool;

    private ObjectMapper objectMapper;
    private List<Mapping> inboundMappings;

    private static final String TEST_TENANT = "testTenant";
    private static final String TEST_CONNECTOR = "mqtt";
    private static final String INBOUND_MAPPINGS_PATH = "dynamic-mapper-service/src/test/resources/mappings-fixture-INBOUND.json";

    @BeforeEach
    void setUp() throws Exception {
        objectMapper = new ObjectMapper();

        // Load sample mappings
        inboundMappings = loadMappingsFromFile(INBOUND_MAPPINGS_PATH);
        assertFalse(inboundMappings.isEmpty(), "Fixture " + INBOUND_MAPPINGS_PATH + " must contain mappings");
        log.info("Loaded {} inbound mappings for Camel pipeline tests", inboundMappings.size());

        virtualThreadPool = Executors.newVirtualThreadPerTaskExecutor();

        // Setup ServiceRegistry mocks
        when(serviceRegistry.getVirtualThreadPool()).thenReturn(virtualThreadPool);
        when(connectorClient.getMappingService()).thenReturn(mappingService);
        when(serviceRegistry.getServiceConfiguration(TEST_TENANT)).thenReturn(serviceConfiguration);

        // Setup ServiceConfiguration mocks
        when(serviceConfiguration.getLogPayload()).thenReturn(false);
        when(serviceConfiguration.getLogSubstitution()).thenReturn(false);
        when(serviceConfiguration.getMaxCPUTimeMS()).thenReturn(5000);

        // Setup ConnectorClient mocks
        when(connectorClient.getTenant()).thenReturn(TEST_TENANT);
        when(connectorClient.getConnectorIdentifier()).thenReturn(TEST_CONNECTOR);
        when(connectorClient.getC8yAgent()).thenReturn(c8yAgent);

        // Setup C8Y Agent mock for device resolution
        ManagedObjectRepresentation mockDevice = new ManagedObjectRepresentation();
        mockDevice.setId(new GId("12345"));
        ExternalIDRepresentation mockExternalIdRep = new ExternalIDRepresentation();
        mockExternalIdRep.setManagedObject(mockDevice);
        when(c8yAgent.resolveExternalId2GlobalId(eq(TEST_TENANT), any(), anyBoolean()))
                .thenReturn(mockExternalIdRep);

        // NOTE: For full integration, we would need to configure all processors
        // and register Camel routes. This is a simplified setup focusing on
        // the dispatcher entry point.

        // Create dispatcher
        dispatcher = new InboundMessageDispatcher(serviceRegistry, connectorClient, inboundMessageRouter);

        log.info("Dispatcher pipeline test setup completed");
    }

    @AfterEach
    void tearDown() throws Exception {
        if (virtualThreadPool != null) {
            virtualThreadPool.shutdown();
        }
        inboundMappings = null;
    }

    // ========== METRICS ==========

    @Test
    void testDispatcherCountsLiveTrafficButNotTestTraffic() throws Exception {
        // Operational metrics describe real traffic: a Dry Run or Live Test must not move them.
        io.micrometer.core.instrument.simple.SimpleMeterRegistry registry =
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        io.micrometer.core.instrument.Metrics.addRegistry(registry);
        try {
            Mapping mapping = findMapping("Mapping - 01");
            when(mappingService.resolveMappingInbound(TEST_TENANT, "fleet/bus_amsterdam"))
                    .thenReturn(List.of(mapping));
            when(connectorClient.determineMaxQos(any())).thenReturn(mapping.getQos());
            byte[] payload = "{\"fuel\":365,\"mea\":\"c8y_FuelMeasurement\"}".getBytes();

            dispatcher.onTestMessage(createConnectorMessage("fleet/bus_amsterdam", payload), mapping)
                    .getProcessingResult().get(10, TimeUnit.SECONDS);
            assertEquals(0.0, inboundMessageCount(registry), "test traffic is not operational traffic");

            dispatcher.onMessage(createConnectorMessage("fleet/bus_amsterdam", payload)).getProcessingResult()
                    .get(10, TimeUnit.SECONDS);
            assertEquals(1.0, inboundMessageCount(registry), "a regular message is counted");
        } finally {
            io.micrometer.core.instrument.Metrics.removeRegistry(registry);
        }
    }

    private double inboundMessageCount(io.micrometer.core.instrument.simple.SimpleMeterRegistry registry) {
        return registry.find("dynmapper_inbound_message_total").counters().stream()
                .mapToDouble(io.micrometer.core.instrument.Counter::count).sum();
    }

    // ========== ROUTING OF A RESOLVED MESSAGE ==========

    @Test
    void onMessage_handsMessageAndResolvedMappingToTheRouter() throws Exception {
        Mapping mapping = findMapping("Mapping - 01");
        when(mappingService.resolveMappingInbound(TEST_TENANT, "fleet/bus_amsterdam"))
                .thenReturn(List.of(mapping));
        // EXACTLY_ONCE differs from the dispatcher's default (AT_LEAST_ONCE), so the assertion below proves
        // the consolidated QoS comes from the connector, not from the default
        when(connectorClient.determineMaxQos(List.of(mapping))).thenReturn(Qos.EXACTLY_ONCE);
        byte[] payload = "{\"fuel\":365,\"mea\":\"c8y_FuelMeasurement\"}".getBytes();
        ConnectorMessage message = createConnectorMessage("fleet/bus_amsterdam", payload);

        ProcessingResultWrapper<?> result = dispatcher.onMessage(message);
        result.getProcessingResult().get(10, TimeUnit.SECONDS);

        assertEquals(Qos.EXACTLY_ONCE, result.getConsolidatedQos(), "QoS determined by the connector for the resolved mappings");
        assertEquals(0, result.getPipelineTimeoutMS(), "no code-based mapping -> no extended pipeline timeout");
        ArgumentCaptor<List<Mapping>> mappings = ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<Boolean> testing = ArgumentCaptor.forClass(Boolean.class);
        ArgumentCaptor<ConnectorMessage> routed = ArgumentCaptor.forClass(ConnectorMessage.class);
        verify(inboundMessageRouter, times(1)).processInboundMessage(routed.capture(), mappings.capture(),
                testing.capture(), eq(serviceConfiguration), same(result));
        assertSame(message, routed.getValue(), "the unchanged connector message is routed");
        assertArrayEquals(payload, routed.getValue().getPayload(), "payload bytes are forwarded unchanged");
        assertEquals("fleet/bus_amsterdam", routed.getValue().getTopic());
        assertEquals(TEST_TENANT, routed.getValue().getTenant());
        assertEquals(List.of(mapping), mappings.getValue(), "exactly the resolved mapping");
        assertFalse(testing.getValue(), "regular traffic is not a test run");
    }

    @Test
    void onMessage_routesAllMappingsResolvedForTheTopicInOrder() throws Exception {
        Mapping mapping1 = findMapping("Mapping - 01");
        Mapping mapping2 = findMapping("Mapping - 03");
        when(mappingService.resolveMappingInbound(TEST_TENANT, "test/topic"))
                .thenReturn(List.of(mapping1, mapping2));
        when(connectorClient.determineMaxQos(any())).thenReturn(Qos.AT_MOST_ONCE);

        ProcessingResultWrapper<?> result = dispatcher.onMessage(
                createConnectorMessage("test/topic", "{\"test\":\"data\"}".getBytes()));
        result.getProcessingResult().get(10, TimeUnit.SECONDS);

        ArgumentCaptor<List<Mapping>> mappings = ArgumentCaptor.forClass(List.class);
        verify(inboundMessageRouter, times(1)).processInboundMessage(any(), mappings.capture(), eq(false),
                eq(serviceConfiguration), same(result));
        assertEquals(List.of(mapping1, mapping2), mappings.getValue(), "both mappings, in resolution order");
        assertEquals(Qos.AT_MOST_ONCE, result.getConsolidatedQos());
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @MethodSource("payloadVariants")
    void onMessage_forwardsAnyPayloadBytesUnchanged(String description, byte[] payload) throws Exception {
        Mapping mapping = findMapping("Mapping - 01");
        when(mappingService.resolveMappingInbound(eq(TEST_TENANT), anyString())).thenReturn(List.of(mapping));
        when(connectorClient.determineMaxQos(any())).thenReturn(mapping.getQos());

        ProcessingResultWrapper<?> result = dispatcher.onMessage(createConnectorMessage("test/payload", payload));
        result.getProcessingResult().get(10, TimeUnit.SECONDS);

        ArgumentCaptor<ConnectorMessage> routed = ArgumentCaptor.forClass(ConnectorMessage.class);
        verify(inboundMessageRouter, times(1)).processInboundMessage(routed.capture(), eq(List.of(mapping)), eq(false),
                eq(serviceConfiguration), same(result));
        assertArrayEquals(payload, routed.getValue().getPayload(), description + ": payload bytes");
    }

    static Stream<Arguments> payloadVariants() {
        StringBuilder large = new StringBuilder("{\"timestamp\":\"2025-01-19T10:30:00Z\",\"type\":\"c8y_BulkMeasurement\"");
        for (int i = 0; i < 100; i++) {
            large.append(String.format(",\"sensor_%d\":%d", i, i * 10));
        }
        large.append('}');
        return Stream.of(
                Arguments.of("empty JSON object", "{}".getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                Arguments.of("minimal JSON", "{\"value\":1}".getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                Arguments.of("non-ASCII characters",
                        "{\"description\":\"Test with special chars: äöü, €, @, #\",\"value\":42}"
                                .getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                Arguments.of("array root", "[{\"a\":1},{\"a\":2}]".getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                Arguments.of("nested structure",
                        "{\"device\":{\"id\":\"s1\",\"location\":{\"lat\":51.5,\"lng\":-0.12}},\"readings\":{\"t\":{\"value\":23.5}}}"
                                .getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                Arguments.of("102 fields", large.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                Arguments.of("flat file (not JSON)",
                        "165, 14.5, \"2022-08-06T00:14:50.000+02:00\",\"c8y_FuelMeasurement\""
                                .getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                Arguments.of("binary bytes", new byte[] { 0, 1, 2, (byte) 0xff, (byte) 0xfe }));
    }

    // ========== MESSAGES THE DISPATCHER MUST NOT ROUTE ==========

    @Test
    void onMessage_systemTopicIsNotResolvedNorRouted() throws Exception {
        ProcessingResultWrapper<?> result = dispatcher.onMessage(createConnectorMessage("$SYS/broker/stats", "test".getBytes()));

        assertNull(result.getProcessingResult(), "an ignored message has no asynchronous result to wait for");
        assertEquals(Qos.AT_LEAST_ONCE, result.getConsolidatedQos(), "default QoS of an ignored message");
        verify(mappingService, never()).resolveMappingInbound(any(), any());
        verify(inboundMessageRouter, never()).processInboundMessage(any(), any(), anyBoolean(), any(), any());
    }

    @Test
    void onMessage_nullPayloadIsNotResolvedNorRouted() throws Exception {
        ProcessingResultWrapper<?> result = dispatcher.onMessage(createConnectorMessage("test/topic", null));

        assertNull(result.getProcessingResult(), "an ignored message has no asynchronous result to wait for");
        assertEquals(Qos.AT_LEAST_ONCE, result.getConsolidatedQos(), "default QoS of an ignored message");
        verify(mappingService, never()).resolveMappingInbound(any(), any());
        verify(inboundMessageRouter, never()).processInboundMessage(any(), any(), anyBoolean(), any(), any());
    }

    @Test
    void onMessage_noMatchingMappingIsCountedOnTheCatchAllStatusAndRoutedWithoutMappings() throws Exception {
        MappingStatus catchAll = new MappingStatus(Mapping.UNSPECIFIED_MAPPING.getId(), "unspecified", "unspecified",
                Direction.INBOUND, "", "", 0L, 0L, 0L, null);
        when(mappingService.getMappingStatus(TEST_TENANT, Mapping.UNSPECIFIED_MAPPING)).thenReturn(catchAll);
        when(mappingService.resolveMappingInbound(TEST_TENANT, "unknown/topic")).thenReturn(List.of());
        when(connectorClient.determineMaxQos(List.of())).thenReturn(Qos.AT_LEAST_ONCE);

        ProcessingResultWrapper<?> result = dispatcher.onMessage(createConnectorMessage("unknown/topic", "test".getBytes()));
        result.getProcessingResult().get(10, TimeUnit.SECONDS);

        assertEquals(1L, catchAll.getMessagesReceived(), "the message must be counted as received on the catch-all status");
        assertEquals(0L, catchAll.getErrors(), "no mapping is not an error");
        ArgumentCaptor<List<Mapping>> mappings = ArgumentCaptor.forClass(List.class);
        verify(inboundMessageRouter, times(1)).processInboundMessage(any(), mappings.capture(), eq(false),
                eq(serviceConfiguration), same(result));
        assertTrue(mappings.getValue().isEmpty(), "the router receives no mapping to process");
    }

    // ========== TEST MESSAGES ==========

    @Test
    void onTestMessage_routesTheGivenMappingWithoutResolution() throws Exception {
        Mapping mapping = findMapping("Mapping - 01");
        when(connectorClient.determineMaxQos(List.of(mapping))).thenReturn(mapping.getQos());
        byte[] payload = "{\"fuel\":365,\"mea\":\"c8y_FuelMeasurement\"}".getBytes();
        // sendPayload=false: a dry run that must use mocked identity/inventory lookups
        ConnectorMessage message = ConnectorMessage.builder().tenant(TEST_TENANT).connectorIdentifier(TEST_CONNECTOR)
                .topic("fleet/bus_amsterdam").payload(payload).clientId("test-client").sendPayload(false).build();

        ProcessingResultWrapper<?> result = dispatcher.onTestMessage(message, mapping);
        result.getProcessingResult().get(10, TimeUnit.SECONDS);

        verify(mappingService, never()).resolveMappingInbound(any(), any());
        ArgumentCaptor<List<Mapping>> mappings = ArgumentCaptor.forClass(List.class);
        verify(inboundMessageRouter, times(1)).processInboundMessage(same(message), mappings.capture(), eq(true),
                eq(serviceConfiguration), same(result));
        assertEquals(List.of(mapping), mappings.getValue(), "only the mapping under test is routed");
    }

    @Test
    void onTestMessage_withSendPayloadUsesRealIdentityResolution() throws Exception {
        Mapping mapping = findMapping("Mapping - 01");
        when(connectorClient.determineMaxQos(any())).thenReturn(mapping.getQos());
        // createConnectorMessage sets sendPayload=true: the test device really exists, so testing=false
        ConnectorMessage message = createConnectorMessage("fleet/bus_amsterdam", "{\"fuel\":1}".getBytes());

        ProcessingResultWrapper<?> result = dispatcher.onTestMessage(message, mapping);
        result.getProcessingResult().get(10, TimeUnit.SECONDS);

        verify(inboundMessageRouter, times(1)).processInboundMessage(same(message), eq(List.of(mapping)), eq(false),
                eq(serviceConfiguration), same(result));
    }

    // ========== SAMPLE FIXTURE ==========

    @Test
    void fixtureContainsTheExpectedMappingTypes() {
        // guards the data the other tests depend on: a changed fixture should fail here, with a clear message
        assertEquals(26, inboundMappings.size(), "number of sample inbound mappings");
        assertEquals(19, countType(MappingType.JSON));
        assertEquals(2, countType(MappingType.HEX));
        assertEquals(1, countType(MappingType.FLAT_FILE));
        assertEquals(1, countType(MappingType.PROTOBUF_INTERNAL));
        assertEquals(3, countType(MappingType.EXTENSION_JAVA));
        // DEFAULT is deprecated: MappingRepository migrates it (and a null transformationType) to JSONATA
        // on load, so no loaded mapping may carry it
        assertEquals(0, inboundMappings.stream()
                .filter(m -> m.getTransformationType() == TransformationType.DEFAULT).count());
        assertEquals(0, inboundMappings.stream()
                .filter(m -> m.getTransformationType() == TransformationType.SMART_FUNCTION).count(),
                "the sample file contains no Smart Function mapping");
    }

    private long countType(MappingType type) {
        return inboundMappings.stream().filter(m -> m.getMappingType() == type).count();
    }

    // ========== HELPER METHODS ==========

    private ConnectorMessage createConnectorMessage(String topic, byte[] payload) {
        return ConnectorMessage.builder()
                .tenant(TEST_TENANT)
                .connectorIdentifier(TEST_CONNECTOR)
                .topic(topic)
                .payload(payload)
                .clientId("test-client-" + System.currentTimeMillis())
                .sendPayload(true)
                .build();
    }

    private List<Mapping> loadMappingsFromFile(String relativePath) throws IOException {
        // Get the project root directory by navigating up from the test class location
        Path testClassPath = Paths.get(getClass().getProtectionDomain().getCodeSource().getLocation().getPath());

        // Navigate up to project root: target/test-classes -> target -> dynamic-mapper-service -> project root
        Path projectRoot = testClassPath.getParent().getParent().getParent();

        // Resolve the relative path from project root
        Path filePath = projectRoot.resolve(relativePath).normalize();

        File file = filePath.toFile();
        if (!file.exists()) {
            log.warn("Mapping file not found: {} (resolved to: {})", relativePath, filePath);
            return List.of();
        }

        String content = Files.readString(file.toPath());
        return objectMapper.readValue(content, new TypeReference<List<Mapping>>() {
        });
    }

    private Mapping findMapping(String name) {
        return inboundMappings.stream()
                .filter(m -> name.equals(m.getName()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Mapping '" + name + "' missing in " + INBOUND_MAPPINGS_PATH));
    }
}
