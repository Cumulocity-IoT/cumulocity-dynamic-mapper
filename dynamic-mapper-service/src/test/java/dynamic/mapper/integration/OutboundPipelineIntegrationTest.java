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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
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
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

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

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import dynamic.mapper.configuration.ServiceConfiguration;
import dynamic.mapper.connector.core.client.AConnectorClient;
import dynamic.mapper.connector.core.client.ConnectorType;
import dynamic.mapper.core.ServiceRegistry;
import dynamic.mapper.model.API;
import dynamic.mapper.model.Mapping;
import dynamic.mapper.model.MappingType;
import dynamic.mapper.model.Qos;
import dynamic.mapper.model.TransformationType;
import dynamic.mapper.notification.NotificationSubscriber;
import dynamic.mapper.notification.websocket.Notification;
import dynamic.mapper.processor.ConnectorNotConnectedException;
import dynamic.mapper.processor.model.C8YMessage;
import dynamic.mapper.processor.outbound.OutboundMessageDispatcher;
import dynamic.mapper.processor.outbound.OutboundMessageRouter;
import dynamic.mapper.processor.runtime.ProcessingContext;
import dynamic.mapper.processor.runtime.ProcessingResultWrapper;
import dynamic.mapper.processor.util.APITopicUtil;
import dynamic.mapper.mapping.MappingService;
import lombok.extern.slf4j.Slf4j;

/**
 * Tests of the outbound dispatcher entry point, {@link OutboundMessageDispatcher#onNotification} and
 * {@code onTestNotification}, with the downstream {@link OutboundMessageRouter} mocked out: how the
 * dispatcher converts a Notification 2.0 message into a {@link C8YMessage}, what it hands to the router
 * (connector, resolved mappings, testing flag), the QoS it reports, and the cases where it must not call
 * the router at all.
 *
 * <p>No payload is transformed here. The transformation of the outbound sample mappings (request body,
 * resolved publish topic, notification filter) is asserted with exact values in
 * MappingOutboundExecutionIntegrationTest.
 */
@Slf4j
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class OutboundPipelineIntegrationTest {

    @Mock
    private ServiceRegistry serviceRegistry;

    @Mock
    private MappingService mappingService;

    @Mock
    private ServiceConfiguration serviceConfiguration;

    @Mock
    private AConnectorClient connectorClient;

    @Mock
    private NotificationSubscriber notificationSubscriber;

    @Mock
    private OutboundMessageRouter outboundMessageRouter;

    private OutboundMessageDispatcher dispatcher;
    private ExecutorService virtualThreadPool;

    private ObjectMapper objectMapper;
    private List<Mapping> outboundMappings;

    private static final String TEST_TENANT = "testTenant";
    private static final String TEST_CONNECTOR = "mqtt";
    private static final String OUTBOUND_MAPPINGS_PATH = "dynamic-mapper-service/src/test/resources/mappings-fixture-OUTBOUND.json";

    @BeforeEach
    void setUp() throws Exception {
        objectMapper = new ObjectMapper();

        // Load sample mappings
        outboundMappings = loadMappingsFromFile(OUTBOUND_MAPPINGS_PATH);
        assertFalse(outboundMappings.isEmpty(), "Fixture " + OUTBOUND_MAPPINGS_PATH + " must contain mappings");
        log.info("Loaded {} outbound mappings for Camel pipeline tests", outboundMappings.size());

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
        when(connectorClient.getConnectorName()).thenReturn("MQTT Connector");
        when(connectorClient.getConnectorIdentifier()).thenReturn(TEST_CONNECTOR);
        when(connectorClient.isConnected()).thenReturn(true);
        when(connectorClient.isReadyForOutbound()).thenReturn(true);

        // Create dispatcher
        dispatcher = new OutboundMessageDispatcher(serviceRegistry, connectorClient, outboundMessageRouter, notificationSubscriber);

        log.info("Outbound dispatcher pipeline test setup completed");
    }

    @AfterEach
    void tearDown() throws Exception {
        if (virtualThreadPool != null) {
            virtualThreadPool.shutdown();
        }
        outboundMappings = null;
    }

    // ========== NOTIFICATION -> C8Y MESSAGE -> ROUTER ==========

    @ParameterizedTest(name = "[{index}] {0}")
    @MethodSource("notificationsPerApi")
    void onNotification_convertsTheNotificationAndHandsItToTheRouter(API api, String operation, String payload,
            String expectedMessageId, String expectedSourceId) throws Exception {
        Mapping mapping = findMapping("Mapping - 51");
        when(mappingService.resolveMappingOutbound(eq(TEST_TENANT), any(), any())).thenReturn(List.of(mapping));
        // EXACTLY_ONCE differs from the dispatcher's default (AT_LEAST_ONCE): it must come from the connector
        when(connectorClient.determineMaxQos(List.of(mapping))).thenReturn(Qos.EXACTLY_ONCE);
        Notification notification = createNotification(api, operation, payload);

        ProcessingResultWrapper<?> result = dispatcher.onNotification(notification);
        result.getProcessingResult().get(10, TimeUnit.SECONDS);

        assertEquals(Qos.EXACTLY_ONCE, result.getConsolidatedQos());
        assertEquals(0, result.getPipelineTimeoutMS(), "no code-based mapping -> no extended pipeline timeout");
        ArgumentCaptor<C8YMessage> routed = ArgumentCaptor.forClass(C8YMessage.class);
        ArgumentCaptor<List<Mapping>> mappings = ArgumentCaptor.forClass(List.class);
        verify(outboundMessageRouter, times(1)).processOutboundMessage(routed.capture(), eq(TEST_CONNECTOR),
                mappings.capture(), eq(false), eq(serviceConfiguration), same(result));
        assertEquals(List.of(mapping), mappings.getValue());
        C8YMessage message = routed.getValue();
        assertEquals(api, message.getApi(), "API");
        assertEquals(operation, message.getOperation(), "operation");
        assertEquals(TEST_TENANT, message.getTenant(), "tenant");
        assertEquals(expectedMessageId, message.getMessageId(), "message id is taken from the payload's id");
        assertEquals(expectedSourceId, message.getSourceId(), "source id is taken from the API's identifier path");
        assertEquals(Boolean.TRUE, message.getSendPayload(), "a real notification is sent");
        assertNull(message.getTestExternalIdPrefix(), "no test prefix on regular traffic");
        assertEquals(notification.getMessage(), message.getPayload(), "raw payload is forwarded unchanged");
        assertEquals(expectedMessageId, String.valueOf(message.getParsedPayload().get("id")),
                "parsed payload is the parsed notification body");
    }

    static Stream<Arguments> notificationsPerApi() {
        return Stream.of(
                Arguments.of(API.MEASUREMENT, "CREATE",
                        "{\"id\":\"12345\",\"source\":{\"id\":\"67890\"},\"type\":\"c8y_TemperatureMeasurement\","
                                + "\"time\":\"2024-01-19T10:00:00.000Z\",\"c8y_TemperatureMeasurement\":{\"T\":{\"value\":25.5,\"unit\":\"C\"}}}",
                        "12345", "67890"),
                Arguments.of(API.EVENT, "CREATE",
                        "{\"id\":\"54321\",\"source\":{\"id\":\"67891\"},\"type\":\"c8y_LocationUpdate\",\"text\":\"moved\"}",
                        "54321", "67891"),
                Arguments.of(API.ALARM, "CREATE",
                        "{\"id\":\"99999\",\"source\":{\"id\":\"67892\"},\"type\":\"c8y_HighTemperatureAlarm\",\"severity\":\"CRITICAL\"}",
                        "99999", "67892"),
                // operations carry the device in deviceId, not in source.id
                Arguments.of(API.OPERATION, "CREATE",
                        "{\"id\":\"11111\",\"deviceId\":\"67893\",\"status\":\"PENDING\",\"c8y_Restart\":{}}",
                        "11111", "67893"),
                // an UPDATE of an event is processed like a CREATE
                Arguments.of(API.EVENT, "UPDATE",
                        "{\"id\":\"54322\",\"source\":{\"id\":\"67894\"},\"type\":\"c8y_LocationUpdate\"}",
                        "54322", "67894"));
    }

    @Test
    void onNotification_routesAllMappingsResolvedForTheNotificationInOrder() throws Exception {
        Mapping mapping1 = findMapping("Mapping - 51");
        Mapping mapping2 = findMapping("Mapping - 53");
        when(mappingService.resolveMappingOutbound(eq(TEST_TENANT), any(), any()))
                .thenReturn(List.of(mapping1, mapping2));
        when(connectorClient.determineMaxQos(any())).thenReturn(Qos.AT_MOST_ONCE);

        ProcessingResultWrapper<?> result = dispatcher.onNotification(createNotification(API.EVENT, "CREATE",
                "{\"id\":\"12345\",\"source\":{\"id\":\"67890\"},\"type\":\"c8y_Event\"}"));
        result.getProcessingResult().get(10, TimeUnit.SECONDS);

        ArgumentCaptor<List<Mapping>> mappings = ArgumentCaptor.forClass(List.class);
        verify(outboundMessageRouter, times(1)).processOutboundMessage(any(), eq(TEST_CONNECTOR), mappings.capture(),
                eq(false), eq(serviceConfiguration), same(result));
        assertEquals(List.of(mapping1, mapping2), mappings.getValue(), "both mappings, in resolution order");
        assertEquals(Qos.AT_MOST_ONCE, result.getConsolidatedQos());
    }

    @Test
    void onNotification_noMappingResolvedStillRoutesAnEmptyList() throws Exception {
        when(mappingService.resolveMappingOutbound(eq(TEST_TENANT), any(), any())).thenReturn(List.of());
        when(connectorClient.determineMaxQos(List.of())).thenReturn(Qos.AT_LEAST_ONCE);

        ProcessingResultWrapper<?> result = dispatcher.onNotification(createNotification(API.EVENT, "CREATE",
                "{\"id\":\"12345\",\"source\":{\"id\":\"67890\"}}"));
        result.getProcessingResult().get(10, TimeUnit.SECONDS);

        ArgumentCaptor<List<Mapping>> mappings = ArgumentCaptor.forClass(List.class);
        verify(outboundMessageRouter, times(1)).processOutboundMessage(any(), eq(TEST_CONNECTOR), mappings.capture(),
                eq(false), eq(serviceConfiguration), same(result));
        assertTrue(mappings.getValue().isEmpty(), "the router receives no mapping to process");
    }

    // ========== NOTIFICATIONS THE DISPATCHER MUST NOT ROUTE ==========

    @Test
    void onNotification_updateOfAnOperationIsIgnored() throws Exception {
        ProcessingResultWrapper<?> result = dispatcher.onNotification(createNotification(API.OPERATION, "UPDATE",
                "{\"id\":\"11111\",\"deviceId\":\"67890\",\"status\":\"SUCCESSFUL\",\"c8y_Restart\":{}}"));

        assertIgnored(result);
    }

    @Test
    void onNotification_deleteIsIgnored() throws Exception {
        ProcessingResultWrapper<?> result = dispatcher.onNotification(createNotification(API.MEASUREMENT, "DELETE",
                "{\"id\":\"12345\",\"source\":{\"id\":\"67890\"}}"));

        assertIgnored(result);
    }

    @Test
    void onNotification_disconnectedConnectorIgnoresTheNotification() throws Exception {
        when(connectorClient.isConnected()).thenReturn(false);
        when(connectorClient.isReadyForOutbound()).thenReturn(false);
        when(connectorClient.holdsOutboundWhileDisconnected()).thenReturn(false);

        ProcessingResultWrapper<?> result = dispatcher.onNotification(createNotification(API.MEASUREMENT, "CREATE",
                "{\"id\":\"12345\",\"source\":{\"id\":\"67890\"},\"type\":\"c8y_Measurement\"}"));

        assertIgnored(result);
    }

    @Test
    void onNotification_disconnectedConnectorThatHoldsMessagesReportsThemAsUndeliverable() throws Exception {
        when(connectorClient.isReadyForOutbound()).thenReturn(false);
        when(connectorClient.holdsOutboundWhileDisconnected()).thenReturn(true);

        ProcessingResultWrapper<?> result = dispatcher.onNotification(createNotification(API.MEASUREMENT, "CREATE",
                "{\"id\":\"12345\",\"source\":{\"id\":\"67890\"},\"type\":\"c8y_Measurement\"}"));

        // the notification must not be acknowledged: the result carries a "not connected" error
        List<? extends ProcessingContext<?>> contexts = result.getProcessingResult().get(10, TimeUnit.SECONDS);
        assertEquals(1, contexts.size());
        assertEquals(1, contexts.get(0).getErrors().size());
        assertInstanceOf(ConnectorNotConnectedException.class, contexts.get(0).getErrors().get(0));
        verify(mappingService, never()).resolveMappingOutbound(any(), any(), any());
        verify(outboundMessageRouter, never()).processOutboundMessage(any(), any(), any(), anyBoolean(), any(), any());
    }

    @Test
    void onNotification_testConnectorSkipsLiveNotifications() throws Exception {
        when(connectorClient.getConnectorType()).thenReturn(ConnectorType.TEST);

        ProcessingResultWrapper<?> result = dispatcher.onNotification(createNotification(API.EVENT, "CREATE",
                "{\"id\":\"12345\",\"source\":{\"id\":\"67890\"}}"));

        assertNull(result.getProcessingResult());
        assertEquals(Qos.AT_MOST_ONCE, result.getConsolidatedQos(), "QoS 0: the notification is acknowledged, not redelivered");
        verify(mappingService, never()).resolveMappingOutbound(any(), any(), any());
        verify(outboundMessageRouter, never()).processOutboundMessage(any(), any(), any(), anyBoolean(), any(), any());
    }

    private void assertIgnored(ProcessingResultWrapper<?> result) throws Exception {
        assertNull(result.getProcessingResult(), "an ignored notification has no asynchronous result to wait for");
        assertEquals(Qos.AT_LEAST_ONCE, result.getConsolidatedQos(), "default QoS of an ignored notification");
        verify(mappingService, never()).resolveMappingOutbound(any(), any(), any());
        verify(outboundMessageRouter, never()).processOutboundMessage(any(), any(), any(), anyBoolean(), any(), any());
    }

    // ========== TEST NOTIFICATIONS ==========

    @Test
    void onTestNotification_routesTheGivenMappingWithoutResolution() throws Exception {
        Mapping mapping = findMapping("Mapping - 51");
        when(connectorClient.determineMaxQos(List.of(mapping))).thenReturn(mapping.getQos());
        Notification notification = createNotification(API.EVENT, "CREATE",
                "{\"id\":\"12345\",\"source\":{\"id\":\"67890\"},\"type\":\"c8y_BusEvent\"}");

        ProcessingResultWrapper<?> result = dispatcher.onTestNotification(notification, mapping, false);
        result.getProcessingResult().get(10, TimeUnit.SECONDS);

        verify(mappingService, never()).resolveMappingOutbound(any(), any(), any());
        ArgumentCaptor<List<Mapping>> mappings = ArgumentCaptor.forClass(List.class);
        verify(outboundMessageRouter, times(1)).processOutboundMessage(any(), eq(TEST_CONNECTOR), mappings.capture(),
                eq(true), eq(serviceConfiguration), same(result));
        assertEquals(List.of(mapping), mappings.getValue(), "only the mapping under test is routed");
    }

    @Test
    void onTestNotification_testsAnUpdateOfAnOperation() throws Exception {
        // regular traffic ignores an operation UPDATE, a test run does not (testing=true)
        Mapping mapping = findMapping("Mapping - 52");
        when(connectorClient.determineMaxQos(any())).thenReturn(mapping.getQos());

        ProcessingResultWrapper<?> result = dispatcher.onTestNotification(createNotification(API.OPERATION, "UPDATE",
                "{\"id\":\"11111\",\"deviceId\":\"67890\",\"status\":\"SUCCESSFUL\"}"), mapping, false);
        result.getProcessingResult().get(10, TimeUnit.SECONDS);

        verify(outboundMessageRouter, times(1)).processOutboundMessage(any(), eq(TEST_CONNECTOR),
                eq(List.of(mapping)), eq(true), eq(serviceConfiguration), same(result));
    }

    private C8YMessage routedMessageOfTestNotification(boolean send) throws Exception {
        Mapping mapping = findMapping("Mapping - 51");
        when(connectorClient.determineMaxQos(any())).thenReturn(mapping.getQos());
        Notification notification = createNotification(API.MEASUREMENT, "CREATE", """
                {"id": "12345", "source": {"id": "67890"}, "type": "c8y_TemperatureMeasurement"}
                """);

        dispatcher.onTestNotification(notification, mapping, send).getProcessingResult().get(10, TimeUnit.SECONDS);

        ArgumentCaptor<C8YMessage> routed = ArgumentCaptor.forClass(C8YMessage.class);
        verify(outboundMessageRouter).processOutboundMessage(routed.capture(), any(), any(), anyBoolean(), any(), any());
        assertEquals(Boolean.valueOf(send), routed.getValue().getSendPayload(), "send flag is carried on the message");
        return routed.getValue();
    }

    @Test
    void testDispatcherOnTestNotification_liveTestPrefixesTheMockExternalId() throws Exception {
        // A Live Test publishes to the real broker with a mocked identity: the prefix keeps the topic
        // away from real devices.
        C8YMessage routed = routedMessageOfTestNotification(true);
        assertEquals(dynamic.mapper.processor.runtime.ProcessingContext.TEST_EXTERNAL_ID_PREFIX,
                routed.getTestExternalIdPrefix());
    }

    @Test
    void testDispatcherOnTestNotification_dryRunKeepsTheExternalIdUnchanged() throws Exception {
        assertNull(routedMessageOfTestNotification(false).getTestExternalIdPrefix());
    }

    // ========== METRICS ==========

    private double outboundMessageCount(io.micrometer.core.instrument.simple.SimpleMeterRegistry registry) {
        return registry.find("dynmapper_outbound_message_total").counters().stream()
                .mapToDouble(io.micrometer.core.instrument.Counter::count).sum();
    }

    @Test
    void testDispatcherCountsLiveTrafficButNotTestTraffic() throws Exception {
        // Operational metrics describe real traffic: a Dry Run or Live Test must not move them.
        io.micrometer.core.instrument.simple.SimpleMeterRegistry registry =
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        io.micrometer.core.instrument.Metrics.addRegistry(registry);
        try {
            Mapping mapping = findMapping("Mapping - 51");
            when(connectorClient.determineMaxQos(any())).thenReturn(mapping.getQos());
            when(mappingService.resolveMappingOutbound(eq(TEST_TENANT), any(), any())).thenReturn(List.of(mapping));
            Notification notification = createNotification(API.MEASUREMENT, "CREATE",
                    "{\"id\": \"12345\", \"source\": {\"id\": \"67890\"}, \"type\": \"t\"}");

            dispatcher.onTestNotification(notification, mapping, true).getProcessingResult().get(10, TimeUnit.SECONDS);
            dispatcher.onTestNotification(notification, mapping, false).getProcessingResult().get(10, TimeUnit.SECONDS);
            assertEquals(0.0, outboundMessageCount(registry), "test traffic is not operational traffic");

            dispatcher.onNotification(notification).getProcessingResult().get(10, TimeUnit.SECONDS);
            assertEquals(1.0, outboundMessageCount(registry), "a regular notification is counted");
        } finally {
            io.micrometer.core.instrument.Metrics.removeRegistry(registry);
        }
    }

    // ========== SAMPLE FIXTURE ==========

    @Test
    void fixtureContainsTheExpectedOutboundMappings() {
        // guards the data the other tests depend on: a changed fixture should fail here, with a clear message
        assertEquals(List.of("Mapping - 51", "Mapping - 54", "Mapping - 52", "Mapping - 53"),
                outboundMappings.stream().map(Mapping::getName).toList());
        assertTrue(outboundMappings.stream().allMatch(m -> m.getMappingType() == MappingType.JSON));
        // DEFAULT is deprecated: MappingRepository migrates it (and a null transformationType) to JSONATA
        // on load, so no loaded mapping may carry it
        assertTrue(outboundMappings.stream().allMatch(m -> m.getTransformationType() == TransformationType.JSONATA),
                "all sample outbound mappings are JSONata mappings");
    }

    // ========== HELPER METHODS ==========

    private Notification createNotification(API api, String operation, String payload) {
        // Create notification in the format expected by Notification.parse()
        // Format: ackHeader\n/tenant/api\noperation\nsubscription-id\n\npayload
        String apiResource = APITopicUtil.convertAPIToResource(api);
        String ackHeader = String.format("/%s/test-subscription/%d", TEST_TENANT, System.currentTimeMillis());
        String tenantApiHeader = String.format("/%s/%s", TEST_TENANT, apiResource);

        String notificationMessage = String.format(
                "%s\n%s\n%s\nsubscription-test-%d\n\n%s",
                ackHeader,
                tenantApiHeader,
                operation,
                System.currentTimeMillis(),
                payload
        );
        return Notification.parse(notificationMessage);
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
        return outboundMappings.stream()
                .filter(m -> name.equals(m.getName()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Mapping '" + name + "' missing in " + OUTBOUND_MAPPINGS_PATH));
    }
}
