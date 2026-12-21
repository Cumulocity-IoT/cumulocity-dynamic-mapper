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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import com.cumulocity.model.operation.OperationStatus;

import dynamic.mapper.configuration.ServiceConfiguration;
import dynamic.mapper.connector.core.client.AConnectorClient;
import dynamic.mapper.connector.core.client.ConnectorType;
import dynamic.mapper.connector.core.registry.ConnectorRegistry;
import dynamic.mapper.core.C8YAgent;
import dynamic.mapper.model.API;
import dynamic.mapper.model.Direction;
import dynamic.mapper.model.DynamicMapperRequest;
import dynamic.mapper.model.Mapping;
import dynamic.mapper.model.MappingType;
import dynamic.mapper.model.TransformationType;
import dynamic.mapper.model.status.MappingStatus;
import dynamic.mapper.mapping.MappingService;
import dynamic.mapper.processor.ConnectorNotConnectedException;
import dynamic.mapper.processor.ProcessingException;
import dynamic.mapper.processor.runtime.ProcessingContext;
import dynamic.mapper.processor.runtime.ProcessingResultWrapper;
import dynamic.mapper.processor.util.ProcessingResultHelper;
import lombok.extern.slf4j.Slf4j;

/**
 * Covers the FAILED/SUCCESSFUL auto-ack fix in {@link SendOutboundProcessor}: a publish
 * failure must be visible via {@code context.hasError()} (which {@code process()} checks to
 * decide the operation auto-ack status), not just recorded on the individual request. Before
 * the fix, {@code processAndPrepareRequests} only called {@code request.setError(e)} /
 * {@code context.getCurrentRequest().setError(e)} on failure, never {@code context.addError(...)}
 * — since {@code ProcessingContext.hasError()} only inspects the context-level errors list, a
 * publish failure was silently swallowed and the operation got acked SUCCESSFUL regardless.
 */
@Slf4j
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class SendOutboundProcessorTest {

    @Mock
    private C8YAgent c8yAgent;

    @Mock
    private ConnectorRegistry connectorRegistry;

    @Mock
    private MappingService mappingService;

    @Mock
    private ServiceConfiguration serviceConfiguration;

    @Mock
    private AConnectorClient connectorClient;

    private SendOutboundProcessor processor;

    private static final String TEST_TENANT = "testTenant";
    private static final String TEST_CONNECTOR = "mqtt-connector";

    private Mapping mapping;
    private ProcessingContext<Object> context;

    @BeforeEach
    void setUp() throws Exception {
        processor = new SendOutboundProcessor(c8yAgent, connectorRegistry, mappingService);

        mapping = Mapping.builder()
                .id("outbound-test-1")
                .identifier("outbound-test-ident")
                .name("Outbound Test Mapping")
                .targetAPI(API.CUSTOM)
                .direction(Direction.OUTBOUND)
                .mappingType(MappingType.JSON)
                .transformationType(TransformationType.JSONATA)
                .autoAckOperation(false)
                .debug(false)
                .build();

        when(mappingService.getMappingStatus(any(), any())).thenReturn(
                new MappingStatus("id-1", "Outbound Test Mapping", "outbound-test-ident",
                        Direction.OUTBOUND, null, "out/topic", 0L, 0L, 0L, null));

        context = ProcessingContext.<Object>builder()
                .tenant(TEST_TENANT)
                .mapping(mapping)
                .serviceConfiguration(serviceConfiguration)
                .api(API.CUSTOM)
                .sendPayload(true)
                .testing(false)
                .build();

        List<DynamicMapperRequest> requests = new ArrayList<>();
        requests.add(DynamicMapperRequest.builder()
                .predecessor(-1)
                .api(API.MEASUREMENT)
                .request("{\"value\":21.0}")
                .build());
        context.setRequests(requests);

        when(connectorRegistry.getClientForTenant(TEST_TENANT, TEST_CONNECTOR)).thenReturn(connectorClient);
        when(connectorClient.isConnected()).thenReturn(true);
        when(connectorClient.isReadyForOutbound()).thenReturn(true);
    }

    @Test
    void publishFailure_isVisibleViaContextHasError() throws Exception {
        doThrow(new RuntimeException("connector publish failed")).when(connectorClient).publishMEAO(context);

        processor.process(context, TEST_CONNECTOR);

        assertTrue(context.hasError(),
                "A publishMEAO failure must be recorded on the context so the FAILED/SUCCESSFUL "
                        + "auto-ack reflects it, not just on context.getCurrentRequest()");
    }

    @Test
    void publishSuccess_noError() throws Exception {
        doNothing().when(connectorClient).publishMEAO(context);

        processor.process(context, TEST_CONNECTOR);

        assertFalse(context.hasError(), "A successful publish must not record any context-level error");
    }

    @Test
    void customRequestFailure_isVisibleViaContextHasError() throws Exception {
        DynamicMapperRequest customRequest = DynamicMapperRequest.builder()
                .predecessor(-1)
                .api(API.CUSTOM)
                .pathCumulocity("/service/example")
                .request("{}")
                .build();
        context.setRequests(List.of(customRequest));

        when(c8yAgent.createMEAO(same(context), eq(0))).thenThrow(new RuntimeException("microservice call failed"));

        processor.process(context, TEST_CONNECTOR);

        assertNotNull(customRequest.getError(), "The failing CUSTOM request must record its own error");
        assertTrue(context.hasError(),
                "A CUSTOM request failure must also be recorded on the context, not just the request");
    }

    // ---- outbound Live Test: publishing to the real connectors ----

    private void useLiveTestContext() {
        // An outbound test always uses the mock services (testing=true) and publishes when send=true.
        context.setTesting(true);
        context.setTestRun(true);
    }

    private AConnectorClient realClient(String name, boolean connected, boolean deployed) {
        AConnectorClient client = mock(AConnectorClient.class);
        when(client.getConnectorType()).thenReturn(ConnectorType.MQTT);
        when(client.getConnectorName()).thenReturn(name);
        when(client.isConnected()).thenReturn(connected);
        when(client.isMappingAssignedToConnector(mapping)).thenReturn(deployed);
        return client;
    }

    @Test
    void liveTest_withoutAConnectedConnector_failsInsteadOfPretendingToPublish() throws Exception {
        useLiveTestContext();
        AConnectorClient offline = realClient("Broker A", false, true);
        when(connectorRegistry.getClientsForTenant(TEST_TENANT)).thenReturn(Map.of("c1", offline));

        processor.process(context, TEST_CONNECTOR);

        assertTrue(context.hasError(), "nothing was published, which a Live Test must not report as success");
        assertTrue(context.getErrors().get(0).getMessage().contains("Nothing was published"));
        assertTrue(context.getWarnings().stream().anyMatch(w -> w.contains("Broker A") && w.contains("not connected")),
                "the reason each connector was skipped must reach the user, not only the log");
    }

    private static DynamicMapperRequest customRequest() {
        return DynamicMapperRequest.builder()
                .predecessor(-1)
                .api(API.CUSTOM)
                .pathCumulocity("/service/my-processor/execute")
                .request("{\"deviceId\":\"d1\",\"command\":\"reboot\"}")
                .build();
    }

    @Test
    void liveTest_callsTheMicroserviceForACustomRouteAndNeedsNoConnector() throws Exception {
        useLiveTestContext();
        context.setRequests(List.of(customRequest()));

        processor.process(context, TEST_CONNECTOR);

        verify(c8yAgent).createMEAO(same(context), eq(0));
        verify(connectorRegistry, never()).getClientsForTenant(any());
        assertFalse(context.hasError(), "a custom route needs no connector, so none may be reported missing");
    }

    @Test
    void liveTest_aFailingMicroserviceCallIsReportedAndDoesNotAddAMissingConnectorError() throws Exception {
        useLiveTestContext();
        DynamicMapperRequest custom = customRequest();
        context.setRequests(List.of(custom));
        when(c8yAgent.createMEAO(same(context), eq(0))).thenThrow(new RuntimeException("HTTP 400 Bad Request"));

        processor.process(context, TEST_CONNECTOR);

        assertNotNull(custom.getError());
        assertEquals(1, context.getErrors().size());
        assertTrue(context.getErrors().get(0).getMessage().contains("/service/my-processor/execute"));
    }

    @Test
    void liveTest_callsTheCustomRouteAndPublishesTheOtherRequestsThroughTheConnector() throws Exception {
        useLiveTestContext();
        DynamicMapperRequest broker = DynamicMapperRequest.builder().predecessor(-1).api(API.MEASUREMENT)
                .request("{\"value\":1}").build();
        context.setRequests(List.of(customRequest(), broker));
        AConnectorClient publishing = realClient("Broker B", true, true);
        when(connectorRegistry.getClientsForTenant(TEST_TENANT)).thenReturn(Map.of("b", publishing));

        processor.process(context, TEST_CONNECTOR);

        verify(c8yAgent).createMEAO(same(context), eq(0));
        verify(publishing).publishMEAO(context);
        assertFalse(context.hasError());
    }

    @Test
    void liveTest_publishesAnInactiveMappingThatIsDeployed() throws Exception {
        useLiveTestContext();
        mapping.setActive(false);
        AConnectorClient publishing = realClient("Broker B", true, true);
        when(connectorRegistry.getClientsForTenant(TEST_TENANT)).thenReturn(Map.of("b", publishing));

        processor.process(context, TEST_CONNECTOR);

        verify(publishing).publishMEAO(context);
        assertFalse(context.hasError());
    }

    @Test
    void liveTest_saysWhyAConnectorWasSkippedWhenAnotherOnePublished() throws Exception {
        useLiveTestContext();
        AConnectorClient notDeployed = realClient("Broker A", true, false);
        AConnectorClient publishing = realClient("Broker B", true, true);
        when(connectorRegistry.getClientsForTenant(TEST_TENANT))
                .thenReturn(new LinkedHashMap<>(Map.of("a", notDeployed, "b", publishing)));

        processor.process(context, TEST_CONNECTOR);

        verify(publishing).publishMEAO(context);
        verify(notDeployed, never()).publishMEAO(any());
        assertFalse(context.hasError());
        assertTrue(context.getWarnings().stream().anyMatch(w -> w.contains("Broker A") && w.contains("not deployed")));
    }

    @Test
    void liveTest_aConnectorThatFailsToPublish_isReportedOnTheContext() throws Exception {
        useLiveTestContext();
        AConnectorClient failing = realClient("Broker A", true, true);
        doThrow(new RuntimeException("socket closed")).when(failing).publishMEAO(context);
        when(connectorRegistry.getClientsForTenant(TEST_TENANT)).thenReturn(Map.of("a", failing));

        processor.process(context, TEST_CONNECTOR);

        assertTrue(context.hasError());
        assertTrue(context.getErrors().stream().anyMatch(e -> e.getMessage().contains("Broker A")
                && e.getMessage().contains("socket closed")));
    }

    // ---- a connector that is not ready: the message must be retried, not acknowledged

    @Test
    void aConnectorThatIsNotReadyAndHoldsOutboundMakesTheMessageRetryable() throws Exception {
        when(connectorClient.isReadyForOutbound()).thenReturn(false);
        when(connectorClient.holdsOutboundWhileDisconnected()).thenReturn(true);
        when(connectorClient.getConnectorName()).thenReturn("Local Kafka (test)");

        processor.process(context, TEST_CONNECTOR);

        // without an error nothing said the message was not delivered: it was acknowledged and lost
        assertTrue(context.hasError());
        assertTrue(context.getErrors().get(0) instanceof ConnectorNotConnectedException);
        assertEquals(503, ((ProcessingException) context.getErrors().get(0))
                .getHttpStatusCode());
        assertTrue(context.getRequests().get(0).getError()
                instanceof ConnectorNotConnectedException);
        verify(connectorClient, never()).publishMEAO(any());
    }

    @Test
    void theAcknowledgementRuleReadsThatAsRetryWithoutCounting() throws Exception {
        when(connectorClient.isReadyForOutbound()).thenReturn(false);
        when(connectorClient.holdsOutboundWhileDisconnected()).thenReturn(true);
        when(connectorClient.getConnectorName()).thenReturn("Local Kafka (test)");
        processor.process(context, TEST_CONNECTOR);

        ProcessingResultWrapper<Object> result =
                ProcessingResultHelper.success(List.of(context));

        assertEquals(ProcessingResultHelper.AckOutcome.RETRY_CONNECTOR_UNAVAILABLE,
                ProcessingResultHelper.awaitOutcome(result, TEST_TENANT, "topic",
                        log, null, true));
    }

    @Test
    void aConnectorThatDoesNotHoldOutboundKeepsIgnoringTheMessage() throws Exception {
        when(connectorClient.isReadyForOutbound()).thenReturn(false);
        when(connectorClient.holdsOutboundWhileDisconnected()).thenReturn(false);

        processor.process(context, TEST_CONNECTOR);

        assertFalse(context.hasError());
        verify(connectorClient, never()).publishMEAO(any());
    }

    @Test
    void theGuardDoesNotProbeTheBrokerForEveryMessage() throws Exception {
        // isConnected() probes the broker for Kafka: once per message, on the processing thread
        processor.process(context, TEST_CONNECTOR);

        verify(connectorClient, never()).isConnected();
    }

    @Test
    void anOperationIsNotReportedSuccessfulWhenTheConnectorIsNotReady() throws Exception {
        // the operation was reported SUCCESSFUL although nothing had been published
        when(connectorClient.isReadyForOutbound()).thenReturn(false);
        when(connectorClient.holdsOutboundWhileDisconnected()).thenReturn(true);
        when(connectorClient.getConnectorName()).thenReturn("Local Kafka (test)");
        Mapping operationMapping = Mapping.builder()
                .id("op-1").identifier("op").name("Operation mapping")
                .targetAPI(API.OPERATION).direction(Direction.OUTBOUND)
                .mappingType(MappingType.JSON).transformationType(TransformationType.JSONATA)
                .autoAckOperation(true).debug(false).build();
        ProcessingContext<Object> operationContext = ProcessingContext.<Object>builder()
                .tenant(TEST_TENANT)
                .mapping(operationMapping)
                .serviceConfiguration(serviceConfiguration)
                .api(API.OPERATION)
                .sendPayload(true)
                .testing(false)
                .rawPayload("{\"id\":\"123\",\"deviceId\":\"456\",\"c8y_Restart\":{}}")
                .build();
        operationContext.setRequests(new ArrayList<>(List.of(DynamicMapperRequest.builder()
                .predecessor(-1).api(API.MEASUREMENT).request("{}").build())));

        processor.process(operationContext, TEST_CONNECTOR);

        verify(c8yAgent, never()).updateOperationStatus(any(), any(),
                eq(OperationStatus.SUCCESSFUL), any());
        verify(c8yAgent).updateOperationStatus(any(), any(),
                eq(OperationStatus.FAILED), any());
    }
}
