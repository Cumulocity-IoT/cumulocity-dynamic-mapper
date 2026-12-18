/*
 * Copyright (c) 2022-2026 Cumulocity GmbH.
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package dynamic.mapper.processor.outbound;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import dynamic.mapper.configuration.ServiceConfiguration;
import dynamic.mapper.connector.core.callback.ConnectorMessage;
import dynamic.mapper.connector.core.client.AConnectorClient;
import dynamic.mapper.connector.core.client.ConnectorType;
import dynamic.mapper.core.ServiceRegistry;
import dynamic.mapper.mapping.MappingService;
import dynamic.mapper.model.API;
import dynamic.mapper.model.Mapping;
import dynamic.mapper.model.Qos;
import dynamic.mapper.model.status.MappingStatus;
import dynamic.mapper.notification.NotificationSubscriber;
import dynamic.mapper.notification.websocket.Notification;
import dynamic.mapper.processor.model.C8YMessage;
import dynamic.mapper.processor.runtime.ProcessingContext;
import dynamic.mapper.processor.runtime.ProcessingResultWrapper;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/**
 * Fast unit test of {@link OutboundMessageDispatcher} with a mocked router (the "connector down" case has its own
 * test): which notifications are ignored, how the notification becomes a {@link C8YMessage}, mapping/timeout
 * resolution, error accounting, explorer fan-out, test traffic and WebSocket lifecycle callbacks.
 */
@SuppressWarnings({ "unchecked", "rawtypes" })
class OutboundMessageDispatcherTest {

    private static final String TENANT = "t-out";
    private static final String BODY = "{\"id\":\"55\",\"source\":{\"id\":\"42\"},\"type\":\"temp\"}";
    private static final String COUNTER_ERRORS = "dynmapper_outbound_processing_errors_total";
    private static final String COUNTER_TOTAL = "dynmapper_outbound_message_total";

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private ExecutorService pool;
    private ServiceRegistry registry;
    private ServiceConfiguration configuration;
    private AConnectorClient connector;
    private MappingService mappingService;
    private MappingStatus unspecifiedStatus;
    private OutboundMessageRouter router;
    private NotificationSubscriber subscriber;
    private OutboundMessageDispatcher dispatcher;
    private String connectorName;

    @BeforeEach
    void setUp() throws Exception {
        Metrics.addRegistry(meters);
        pool = Executors.newVirtualThreadPerTaskExecutor();
        connectorName = "conn-" + UUID.randomUUID();
        configuration = mock(ServiceConfiguration.class);
        when(configuration.getLogPayload()).thenReturn(true);
        when(configuration.getEffectivePipelineTimeoutMS()).thenReturn(66_000);
        registry = mock(ServiceRegistry.class);
        when(registry.getVirtualThreadPool()).thenReturn(pool);
        when(registry.getServiceConfiguration(TENANT)).thenReturn(configuration);

        unspecifiedStatus = mock(MappingStatus.class);
        mappingService = mock(MappingService.class);
        when(mappingService.getMappingStatus(TENANT, Mapping.UNSPECIFIED_MAPPING)).thenReturn(unspecifiedStatus);
        connector = mock(AConnectorClient.class);
        when(connector.getMappingService()).thenReturn(mappingService);
        when(connector.getTenant()).thenReturn(TENANT);
        when(connector.getConnectorName()).thenReturn(connectorName);
        when(connector.getConnectorIdentifier()).thenReturn("conn-id");
        when(connector.getConnectorType()).thenReturn(ConnectorType.MQTT);
        when(connector.isReadyForOutbound()).thenReturn(true);
        when(connector.determineMaxQos(any())).thenReturn(Qos.AT_LEAST_ONCE);

        router = mock(OutboundMessageRouter.class);
        subscriber = mock(NotificationSubscriber.class);
        dispatcher = new OutboundMessageDispatcher(registry, connector, router, subscriber);
    }

    @AfterEach
    void tearDown() throws Exception {
        Metrics.removeRegistry(meters);
        pool.shutdown();
        pool.awaitTermination(5, TimeUnit.SECONDS);
    }

    private double count(String name) {
        var counter = meters.find(name).tag("connectorName", connectorName).counter();
        return counter == null ? 0 : counter.count();
    }

    private static Notification notification(String resource, String operation, String body) {
        return Notification.parse("ack-1\n/" + TENANT + "/" + resource + "\n" + operation + "\n\n" + body);
    }

    private static Mapping mapping(boolean asCode) {
        Mapping m = mock(Mapping.class);
        when(m.isTransformationAsCode()).thenReturn(asCode);
        return m;
    }

    private static ProcessingContext<Object> context(boolean failed) {
        ProcessingContext<Object> c = mock(ProcessingContext.class);
        when(c.hasFailure()).thenReturn(failed);
        return c;
    }

    private static List<ProcessingContext<Object>> contextsOf(ProcessingResultWrapper<?> result) throws Exception {
        return (List<ProcessingContext<Object>>) (List) result.getProcessingResult().get(5, TimeUnit.SECONDS);
    }

    // ---------- filtering ----------

    @Test
    void onlyCreateAndUpdateNotificationsAreProcessed() throws Exception {
        ProcessingResultWrapper<?> result = dispatcher.onNotification(notification("measurements", "DELETE", BODY));

        assertNull(result.getProcessingResult());
        assertEquals(Qos.AT_LEAST_ONCE, result.getConsolidatedQos());
        verify(mappingService, never()).resolveMappingOutbound(anyString(), any(), any());
        verify(router, never()).processOutboundMessage(any(), any(), any(), anyBoolean(), any(), any());
    }

    @Test
    void operationUpdatesAreIgnoredButOperationCreatesAreProcessed() throws Exception {
        Mapping m = mapping(false);
        when(mappingService.resolveMappingOutbound(eq(TENANT), any(), any())).thenReturn(List.of(m));
        when(router.processOutboundMessage(any(), any(), any(), anyBoolean(), any(), any())).thenReturn(List.of());
        String op = "{\"id\":\"9\",\"deviceId\":\"42\"}";

        ProcessingResultWrapper<?> update = dispatcher.onNotification(notification("operations", "UPDATE", op));
        assertNull(update.getProcessingResult(), "the platform's own status updates must not loop back");
        verify(router, never()).processOutboundMessage(any(), any(), any(), anyBoolean(), any(), any());

        ProcessingResultWrapper<?> create = dispatcher.onNotification(notification("operations", "CREATE", op));
        contextsOf(create);
        verify(router).processOutboundMessage(any(), any(), any(), anyBoolean(), any(), any());
    }

    @Test
    void testConnectorSkipsLiveNotificationsButStillFeedsTheExplorer() throws Exception {
        when(connector.getConnectorType()).thenReturn(ConnectorType.TEST);
        when(connector.hasOutboundExplorerListeners()).thenReturn(true);

        ProcessingResultWrapper<?> result = dispatcher.onNotification(notification("measurements", "CREATE", BODY));

        assertNull(result.getProcessingResult());
        assertEquals(Qos.AT_MOST_ONCE, result.getConsolidatedQos());
        verify(router, never()).processOutboundMessage(any(), any(), any(), anyBoolean(), any(), any());
        verify(connector).notifyOutboundExplorerListeners(any(ConnectorMessage.class));
    }

    @Test
    void anUnparseableNotificationIsAcknowledgedInsteadOfRetriedForever() throws Exception {
        ProcessingResultWrapper<?> result = dispatcher.onNotification(notification("measurements", "CREATE", "not json"));

        assertNull(result.getProcessingResult());
        assertEquals(Qos.AT_MOST_ONCE, result.getConsolidatedQos(), "QoS 0 makes the callback acknowledge it");
        verify(router, never()).processOutboundMessage(any(), any(), any(), anyBoolean(), any(), any());
    }

    // ---------- explorer ----------

    @Test
    void explorerReceivesApiOperationTenantAndSourceId() throws Exception {
        when(connector.hasOutboundExplorerListeners()).thenReturn(true);
        when(mappingService.resolveMappingOutbound(eq(TENANT), any(), any())).thenReturn(List.of());
        when(router.processOutboundMessage(any(), any(), any(), anyBoolean(), any(), any())).thenReturn(List.of());

        contextsOf(dispatcher.onNotification(notification("measurements", "CREATE", BODY)));

        ArgumentCaptor<ConnectorMessage> captor = ArgumentCaptor.forClass(ConnectorMessage.class);
        verify(connector).notifyOutboundExplorerListeners(captor.capture());
        ConnectorMessage m = captor.getValue();
        assertEquals("MEASUREMENT/CREATE", m.getTopic());
        assertEquals(TENANT, m.getTenant());
        assertEquals("42", m.getSourceId());
        assertEquals("conn-id", m.getConnectorIdentifier());
        assertEquals(BODY, new String(m.getPayload(), StandardCharsets.UTF_8));
    }

    @Test
    void explorerIsNotNotifiedWithoutListenersOrForOperationUpdates() throws Exception {
        when(connector.hasOutboundExplorerListeners()).thenReturn(false);
        dispatcher.onNotification(notification("measurements", "CREATE", BODY));
        verify(connector, never()).notifyOutboundExplorerListeners(any());

        when(connector.hasOutboundExplorerListeners()).thenReturn(true);
        dispatcher.onNotification(notification("operations", "UPDATE", "{\"id\":\"1\",\"deviceId\":\"2\"}"));
        verify(connector, never()).notifyOutboundExplorerListeners(any());
    }

    // ---------- processing ----------

    @Test
    void notificationIsConvertedToAC8yMessageAndRoutedWithTheResolvedMappings() throws Exception {
        Mapping m = mapping(false);
        ProcessingContext<Object> ctx = context(false);
        when(mappingService.resolveMappingOutbound(eq(TENANT), any(), eq(configuration))).thenReturn(List.of(m));
        when(connector.determineMaxQos(List.of(m))).thenReturn(Qos.EXACTLY_ONCE);
        ArgumentCaptor<C8YMessage> captor = ArgumentCaptor.forClass(C8YMessage.class);
        when(router.processOutboundMessage(captor.capture(), eq("conn-id"), eq(List.of(m)), eq(false),
                eq(configuration), any())).thenReturn(List.of(ctx));

        ProcessingResultWrapper<?> result = dispatcher.onNotification(notification("measurements", "CREATE", BODY));

        assertEquals(List.of(ctx), contextsOf(result));
        assertEquals(Qos.EXACTLY_ONCE, result.getConsolidatedQos());
        assertEquals(0, result.getPipelineTimeoutMS());
        C8YMessage c = captor.getValue();
        assertEquals(API.MEASUREMENT, c.getApi());
        assertEquals("CREATE", c.getOperation());
        assertEquals("55", c.getMessageId());
        assertEquals("42", c.getSourceId());
        assertEquals(TENANT, c.getTenant());
        assertEquals(BODY, c.getPayload());
        assertEquals(true, c.getSendPayload());
        assertNull(c.getTestExternalIdPrefix());
        assertEquals(1, count(COUNTER_TOTAL));
        assertEquals(0, count(COUNTER_ERRORS));
    }

    @Test
    void aSmartFunctionMappingExtendsThePipelineTimeout() throws Exception {
        Mapping plain = mapping(false);
        Mapping code = mapping(true);
        when(mappingService.resolveMappingOutbound(eq(TENANT), any(), any())).thenReturn(List.of(plain, code));
        when(router.processOutboundMessage(any(), any(), any(), anyBoolean(), any(), any())).thenReturn(List.of());

        ProcessingResultWrapper<?> result = dispatcher.onNotification(notification("measurements", "CREATE", BODY));
        contextsOf(result);

        assertEquals(66_000, result.getPipelineTimeoutMS());
    }

    @Test
    void aResolutionFailureIsReportedOnTheCatchAllStatusAndNothingIsRouted() throws Exception {
        when(mappingService.resolveMappingOutbound(eq(TENANT), any(), any()))
                .thenThrow(new IllegalStateException("bad filter"));

        ProcessingResultWrapper<?> result = dispatcher.onNotification(notification("measurements", "CREATE", BODY));

        assertNull(result.getProcessingResult());
        verify(unspecifiedStatus).incrementErrors();
        verify(router, never()).processOutboundMessage(any(), any(), any(), anyBoolean(), any(), any());
        assertEquals(1, count(COUNTER_ERRORS));
    }

    @Test
    void aRouterFailureSurfacesThroughTheFutureAndIsCounted() throws Exception {
        Mapping m = mapping(false);
        when(mappingService.resolveMappingOutbound(eq(TENANT), any(), any())).thenReturn(List.of(m));
        when(router.processOutboundMessage(any(), any(), any(), anyBoolean(), any(), any()))
                .thenThrow(new IllegalArgumentException("router down"));

        ProcessingResultWrapper<?> result = dispatcher.onNotification(notification("measurements", "CREATE", BODY));

        ExecutionException e = assertThrows(ExecutionException.class,
                () -> result.getProcessingResult().get(5, TimeUnit.SECONDS));
        assertEquals("Outbound processing failed", e.getCause().getMessage());
        assertInstanceOf(IllegalArgumentException.class, e.getCause().getCause());
        assertEquals(1, count(COUNTER_ERRORS));
    }

    @Test
    void aFailedContextIsCountedButStillReturned() throws Exception {
        ProcessingContext<Object> failed = context(true);
        ProcessingContext<Object> fine = context(false);
        Mapping m = mapping(false);
        when(mappingService.resolveMappingOutbound(eq(TENANT), any(), any())).thenReturn(List.of(m));
        when(router.processOutboundMessage(any(), any(), any(), anyBoolean(), any(), any()))
                .thenReturn(List.of(fine, failed));

        List<ProcessingContext<Object>> contexts = contextsOf(
                dispatcher.onNotification(notification("measurements", "CREATE", BODY)));

        assertEquals(2, contexts.size());
        assertEquals(1, count(COUNTER_ERRORS), "one error per message, not per failed context");
    }

    @Test
    void aNullRouterResultBecomesAnEmptyList() throws Exception {
        Mapping m = mapping(false);
        when(mappingService.resolveMappingOutbound(eq(TENANT), any(), any())).thenReturn(List.of(m));
        when(router.processOutboundMessage(any(), any(), any(), anyBoolean(), any(), any())).thenReturn(null);

        assertEquals(List.of(),
                contextsOf(dispatcher.onNotification(notification("measurements", "CREATE", BODY))));
    }

    @Test
    void processingIsSkippedWhenCancellationWasRequestedBeforeTheWorkerStarted() throws Exception {
        ExecutorService parking = mock(ExecutorService.class);
        ArgumentCaptor<Callable> task = ArgumentCaptor.forClass(Callable.class);
        when(parking.submit(task.capture())).thenReturn(null);
        when(registry.getVirtualThreadPool()).thenReturn(parking);
        OutboundMessageDispatcher parked = new OutboundMessageDispatcher(registry, connector, router, subscriber);
        Mapping m = mapping(false);
        when(mappingService.resolveMappingOutbound(eq(TENANT), any(), any())).thenReturn(List.of(m));

        ProcessingResultWrapper<?> result = parked.onNotification(notification("measurements", "CREATE", BODY));
        result.cancelProcessing();
        Object outcome = task.getValue().call();

        assertEquals(List.of(), outcome);
        verify(router, never()).processOutboundMessage(any(), any(), any(), anyBoolean(), any(), any());
    }

    // ---------- test traffic ----------

    @Test
    void liveTestUsesTheGivenMappingWithMockedIdentityAndPrefixesTheExternalId() throws Exception {
        Mapping testMapping = mapping(false);
        ArgumentCaptor<C8YMessage> captor = ArgumentCaptor.forClass(C8YMessage.class);
        when(router.processOutboundMessage(captor.capture(), any(), eq(List.of(testMapping)), eq(true), any(), any()))
                .thenReturn(List.of());

        contextsOf(dispatcher.onTestNotification(notification("measurements", "CREATE", BODY), testMapping, true));

        verify(mappingService, never()).resolveMappingOutbound(anyString(), any(), any());
        assertEquals(ProcessingContext.TEST_EXTERNAL_ID_PREFIX, captor.getValue().getTestExternalIdPrefix());
        assertEquals(true, captor.getValue().getSendPayload());
        assertEquals(0, count(COUNTER_TOTAL), "test traffic is not operational traffic");
    }

    @Test
    void dryRunTestHasNoPrefixAndDoesNotSend() throws Exception {
        Mapping testMapping = mapping(false);
        ArgumentCaptor<C8YMessage> captor = ArgumentCaptor.forClass(C8YMessage.class);
        when(router.processOutboundMessage(captor.capture(), any(), any(), anyBoolean(), any(), any()))
                .thenReturn(List.of());

        contextsOf(dispatcher.onTestNotification(notification("measurements", "CREATE", BODY), testMapping, false));

        assertNull(captor.getValue().getTestExternalIdPrefix());
        assertEquals(false, captor.getValue().getSendPayload());
    }

    @Test
    void testNotificationsBypassTheConnectionGuardAndTheOperationUpdateFilter() throws Exception {
        when(connector.isReadyForOutbound()).thenReturn(false);
        Mapping testMapping = mapping(false);
        when(router.processOutboundMessage(any(), any(), any(), anyBoolean(), any(), any())).thenReturn(List.of());

        contextsOf(dispatcher.onTestNotification(
                notification("operations", "UPDATE", "{\"id\":\"1\",\"deviceId\":\"2\"}"), testMapping, false));

        verify(router).processOutboundMessage(any(), any(), eq(List.of(testMapping)), eq(true), any(), any());
    }

    // ---------- tenant from headers ----------

    @Test
    void tenantComesFromTheFirstNotificationHeaderWithTheConnectorTenantAsFallback() {
        assertEquals("other", dispatcher.getTenantFromNotificationHeaders(List.of("/other/measurements")));
        assertEquals(TENANT, dispatcher.getTenantFromNotificationHeaders(null));
        assertEquals(TENANT, dispatcher.getTenantFromNotificationHeaders(List.of()));
        assertEquals(TENANT, dispatcher.getTenantFromNotificationHeaders(List.of("noslash")));
    }

    // ---------- WebSocket lifecycle ----------

    @Test
    void openingTheSocketMarksTheConnectorsNotificationStatusConnected() {
        dispatcher.onOpen(URI.create("wss://example.com/notification2"));

        verify(subscriber).setDeviceConnectionStatus(TENANT, "conn-id", 200);
    }

    @Test
    void closingWithAnAuthFailureRecords401AndAnyOtherCloseClearsTheStatus() {
        dispatcher.onClose(1008, "HTTP 401 Unauthorized");
        verify(subscriber).setDeviceConnectionStatus(TENANT, "conn-id", 401);

        dispatcher.onClose(1000, "normal");
        dispatcher.onClose(1006, null);
        verify(subscriber, Mockito.times(2)).setDeviceConnectionStatus(eq(TENANT), eq("conn-id"),
                isNull());
    }
}
