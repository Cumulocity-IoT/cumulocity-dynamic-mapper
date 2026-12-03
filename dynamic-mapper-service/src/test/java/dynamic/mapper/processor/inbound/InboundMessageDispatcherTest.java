/*
 * Copyright (c) 2022-2026 Cumulocity GmbH.
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package dynamic.mapper.processor.inbound;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.cumulocity.model.ID;
import com.cumulocity.sdk.client.SDKException;

import dynamic.mapper.configuration.ServiceConfiguration;
import dynamic.mapper.connector.core.callback.ConnectorMessage;
import dynamic.mapper.connector.core.client.AConnectorClient;
import dynamic.mapper.connector.core.client.ConnectorType;
import dynamic.mapper.core.CacheManager;
import dynamic.mapper.core.ServiceRegistry;
import dynamic.mapper.core.TenantRegistry;
import dynamic.mapper.mapping.MappingService;
import dynamic.mapper.model.DynamicMapperRequest;
import dynamic.mapper.model.Mapping;
import dynamic.mapper.model.Qos;
import dynamic.mapper.model.status.MappingStatus;
import dynamic.mapper.processor.runtime.ProcessingContext;
import dynamic.mapper.processor.runtime.ProcessingResultWrapper;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/**
 * Fast unit test of {@link InboundMessageDispatcher} with a mocked router: which messages are ignored, how mappings
 * and timeouts are resolved, error accounting, and the stale-device (HTTP 422) retry.
 */
@SuppressWarnings({ "unchecked", "rawtypes" })
class InboundMessageDispatcherTest {

    private static final String TENANT = "t-dispatch";
    private static final String COUNTER_TOTAL = "dynmapper_inbound_message_total";
    private static final String COUNTER_ERRORS = "dynmapper_inbound_processing_errors_total";

    private ExecutorService pool;
    private ServiceRegistry registry;
    private ServiceConfiguration configuration;
    private AConnectorClient connector;
    private MappingService mappingService;
    private MappingStatus unspecifiedStatus;
    private InboundMessageRouter router;
    private CacheManager cacheManager;
    private TenantRegistry tenantRegistry;
    private InboundMessageDispatcher dispatcher;
    private String connectorName; // unique per test: the meters live in the global registry
    // Metrics.globalRegistry hands out no-op meters until a registry is added to it
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    @BeforeEach
    void setUp() {
        Metrics.addRegistry(meters);
        pool = Executors.newVirtualThreadPerTaskExecutor();
        connectorName = "conn-" + UUID.randomUUID();
        configuration = mock(ServiceConfiguration.class);
        when(configuration.getLogPayload()).thenReturn(true);
        when(configuration.getEffectivePipelineTimeoutMS()).thenReturn(77_000);
        cacheManager = mock(CacheManager.class);
        tenantRegistry = mock(TenantRegistry.class);
        registry = mock(ServiceRegistry.class);
        when(registry.getVirtualThreadPool()).thenReturn(pool);
        when(registry.getServiceConfiguration(TENANT)).thenReturn(configuration);
        when(registry.getCacheManager()).thenReturn(cacheManager);
        when(registry.getTenantRegistry()).thenReturn(tenantRegistry);

        unspecifiedStatus = mock(MappingStatus.class);
        mappingService = mock(MappingService.class);
        when(mappingService.getMappingStatus(TENANT, Mapping.UNSPECIFIED_MAPPING)).thenReturn(unspecifiedStatus);
        connector = mock(AConnectorClient.class);
        when(connector.getMappingService()).thenReturn(mappingService);
        when(connector.getTenant()).thenReturn(TENANT);
        when(connector.getConnectorName()).thenReturn(connectorName);
        when(connector.getConnectorType()).thenReturn(ConnectorType.MQTT);
        when(connector.determineMaxQos(any())).thenReturn(Qos.AT_LEAST_ONCE);

        router = mock(InboundMessageRouter.class);
        dispatcher = new InboundMessageDispatcher(registry, connector, router);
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

    private static ConnectorMessage message(String topic, String payload) {
        return ConnectorMessage.builder().tenant(TENANT).topic(topic)
                .payload(payload == null ? null : payload.getBytes()).connectorIdentifier("id").build();
    }

    private static Mapping mapping(boolean asCode, Boolean createDevice) {
        Mapping m = mock(Mapping.class);
        when(m.isTransformationAsCode()).thenReturn(asCode);
        when(m.getCreateNonExistingDevice()).thenReturn(createDevice);
        when(m.getExternalIdType()).thenReturn("c8y_Serial");
        return m;
    }

    private static ProcessingContext<Object> context(Mapping mapping, boolean failed, DynamicMapperRequest... requests) {
        ProcessingContext<Object> c = mock(ProcessingContext.class);
        when(c.hasFailure()).thenReturn(failed);
        when(c.getMapping()).thenReturn(mapping);
        when(c.getRequests()).thenReturn(new java.util.concurrent.CopyOnWriteArrayList<>(requests));
        when(c.getErrors()).thenReturn(new java.util.concurrent.CopyOnWriteArrayList<>());
        return c;
    }

    private static List<ProcessingContext<Object>> contextsOf(ProcessingResultWrapper<?> result) throws Exception {
        return (List<ProcessingContext<Object>>) (List) result.getProcessingResult().get(5, TimeUnit.SECONDS);
    }

    // ---------- ignored messages ----------

    @Test
    void systemTopicIsIgnoredWithoutResolvingMappings() throws Exception {
        ProcessingResultWrapper<?> result = dispatcher.onMessage(message("$SYS/broker/uptime", "1"));

        assertNull(result.getProcessingResult());
        assertEquals(Qos.AT_LEAST_ONCE, result.getConsolidatedQos());
        verify(mappingService, never()).resolveMappingInbound(anyString(), anyString());
        verify(router, never()).processInboundMessage(any(), any(), anyBoolean(), any(), any());
        assertEquals(1, count(COUNTER_TOTAL), "the message still counts as received");
    }

    @Test
    void nullPayloadAndNullTopicAreIgnored() throws Exception {
        assertNull(dispatcher.onMessage(message("a/b", null)).getProcessingResult());
        assertNull(dispatcher.onMessage(message(null, "x")).getProcessingResult());

        verify(mappingService, never()).resolveMappingInbound(anyString(), any());
        verify(router, never()).processInboundMessage(any(), any(), anyBoolean(), any(), any());
    }

    @Test
    void explorerListenersAreNotifiedEvenForIgnoredMessages() {
        ConnectorMessage m = message("$SYS/x", "1");

        dispatcher.onMessage(m);

        verify(connector).notifyExplorerListeners(m);
    }

    // ---------- mapping resolution ----------

    @Test
    void resolvedMappingsAreHandedToTheRouterAndItsContextsBecomeTheResult() throws Exception {
        Mapping m1 = mapping(false, false);
        Mapping m2 = mapping(false, false);
        when(mappingService.resolveMappingInbound(TENANT, "device/1/m")).thenReturn(List.of(m1, m2));
        when(connector.determineMaxQos(List.of(m1, m2))).thenReturn(Qos.EXACTLY_ONCE);
        ProcessingContext<Object> ctx = context(m1, false);
        ConnectorMessage msg = message("device/1/m", "{}");
        when(router.processInboundMessage(eq(msg), eq(List.of(m1, m2)), eq(false), eq(configuration), any()))
                .thenReturn(List.of(ctx));

        ProcessingResultWrapper<?> result = dispatcher.onMessage(msg);

        assertEquals(List.of(ctx), contextsOf(result));
        assertEquals(Qos.EXACTLY_ONCE, result.getConsolidatedQos());
        assertEquals(0, result.getPipelineTimeoutMS(), "no Smart Function: no extended pipeline timeout");
        assertEquals(1, count(COUNTER_TOTAL));
        assertEquals(0, count(COUNTER_ERRORS));
    }

    @Test
    void aSmartFunctionMappingExtendsThePipelineTimeout() throws Exception {
        Mapping plain = mapping(false, false);
        Mapping code = mapping(true, false);
        when(mappingService.resolveMappingInbound(TENANT, "a/b")).thenReturn(List.of(plain, code));
        when(router.processInboundMessage(any(), any(), anyBoolean(), any(), any())).thenReturn(List.of());

        ProcessingResultWrapper<?> result = dispatcher.onMessage(message("a/b", "{}"));
        contextsOf(result);

        assertEquals(77_000, result.getPipelineTimeoutMS());
    }

    @Test
    void noMappingForTheTopicIsCountedOnTheCatchAllStatusAndStillRouted() throws Exception {
        when(mappingService.resolveMappingInbound(TENANT, "no/mapping")).thenReturn(List.of());
        when(router.processInboundMessage(any(), eq(List.of()), anyBoolean(), any(), any())).thenReturn(List.of());

        ProcessingResultWrapper<?> result = dispatcher.onMessage(message("no/mapping", "{}"));

        assertEquals(List.of(), contextsOf(result));
        verify(unspecifiedStatus).incrementMessagesReceived();
    }

    @Test
    void aResolutionFailureIsReportedOnTheCatchAllStatusAndNothingIsProcessed() throws Exception {
        when(mappingService.resolveMappingInbound(TENANT, "a/b")).thenThrow(new IllegalStateException("broken"));

        ProcessingResultWrapper<?> result = dispatcher.onMessage(message("a/b", "{}"));

        assertNull(result.getProcessingResult());
        verify(unspecifiedStatus).incrementErrors();
        verify(router, never()).processInboundMessage(any(), any(), anyBoolean(), any(), any());
        assertEquals(1, count(COUNTER_ERRORS));
    }

    // ---------- failures ----------

    @Test
    void aRouterFailureSurfacesThroughTheFutureAndIsCounted() throws Exception {
        Mapping m = mapping(false, false);
        when(mappingService.resolveMappingInbound(TENANT, "a/b")).thenReturn(List.of(m));
        when(router.processInboundMessage(any(), any(), anyBoolean(), any(), any()))
                .thenThrow(new IllegalArgumentException("router down"));

        ProcessingResultWrapper<?> result = dispatcher.onMessage(message("a/b", "{}"));

        ExecutionException e = assertThrows(ExecutionException.class,
                () -> result.getProcessingResult().get(5, TimeUnit.SECONDS));
        assertEquals("Inbound processing failed", e.getCause().getMessage());
        assertInstanceOf(IllegalArgumentException.class, e.getCause().getCause());
        assertEquals(1, count(COUNTER_ERRORS));
    }

    @Test
    void aFailedContextIsCountedAsErrorButStillReturned() throws Exception {
        Mapping m = mapping(false, false);
        ProcessingContext<Object> failed = context(m, true);
        when(mappingService.resolveMappingInbound(TENANT, "a/b")).thenReturn(List.of(m));
        when(router.processInboundMessage(any(), any(), anyBoolean(), any(), any())).thenReturn(List.of(failed));

        ProcessingResultWrapper<?> result = dispatcher.onMessage(message("a/b", "{}"));

        assertEquals(List.of(failed), contextsOf(result));
        assertEquals(1, count(COUNTER_ERRORS));
    }

    @Test
    void aNullRouterResultBecomesAnEmptyList() throws Exception {
        Mapping m = mapping(false, false);
        when(mappingService.resolveMappingInbound(TENANT, "a/b")).thenReturn(List.of(m));
        when(router.processInboundMessage(any(), any(), anyBoolean(), any(), any())).thenReturn(null);

        assertEquals(List.of(), contextsOf(dispatcher.onMessage(message("a/b", "{}"))));
    }

    @Test
    void processingIsSkippedWhenCancellationWasRequestedBeforeTheWorkerStarted() throws Exception {
        // park the task instead of running it, cancel, then let it run
        ExecutorService parking = mock(ExecutorService.class);
        ArgumentCaptor<Callable> task = ArgumentCaptor.forClass(Callable.class);
        when(parking.submit(task.capture())).thenReturn(null);
        when(registry.getVirtualThreadPool()).thenReturn(parking);
        InboundMessageDispatcher parked = new InboundMessageDispatcher(registry, connector, router);
        Mapping m = mapping(false, false);
        when(mappingService.resolveMappingInbound(TENANT, "a/b")).thenReturn(List.of(m));

        ProcessingResultWrapper<?> result = parked.onMessage(message("a/b", "{}"));
        result.cancelProcessing();
        Object outcome = task.getValue().call();

        assertEquals(List.of(), outcome);
        verify(router, never()).processInboundMessage(any(), any(), anyBoolean(), any(), any());
    }

    // ---------- stale device (422) retry ----------

    private static DynamicMapperRequest failedRequest(int status, String externalId) {
        return DynamicMapperRequest.builder().externalId(externalId).externalIdType("c8y_Serial")
                .error(new SDKException(status, "err")).build();
    }

    @Test
    void a422LegIsRetriedAloneAndItsDeviceIsEvictedFromBothCaches() throws Exception {
        Mapping good = mapping(false, true);
        Mapping stale = mapping(false, true);
        ProcessingContext<Object> goodCtx = context(good, false);
        ProcessingContext<Object> staleCtx = context(stale, true, failedRequest(422, "dev-1"));
        ProcessingContext<Object> retriedCtx = context(stale, false);
        when(mappingService.resolveMappingInbound(TENANT, "a/b")).thenReturn(List.of(good, stale));
        when(router.processInboundMessage(any(), eq(List.of(good, stale)), anyBoolean(), any(), any()))
                .thenReturn(List.of(goodCtx, staleCtx));
        when(router.processInboundMessage(any(), eq(List.of(stale)), anyBoolean(), any(), any()))
                .thenReturn(List.of(retriedCtx));

        List<ProcessingContext<Object>> contexts = contextsOf(dispatcher.onMessage(message("a/b", "{}")));

        assertEquals(List.of(goodCtx, retriedCtx), contexts, "the failed first attempt is replaced by its retry");
        ID id = new ID("c8y_Serial", "dev-1");
        verify(cacheManager).removeDeviceFromInboundExternalIdCache(TENANT, id);
        verify(tenantRegistry).removeFromExternalIdCache(TENANT, id);
        verify(router, times(2)).processInboundMessage(any(), anyList(), anyBoolean(), any(), any());
        assertEquals(0, count(COUNTER_ERRORS), "the retry fixed the failure");
    }

    @Test
    void a422LegWithoutAutoCreateIsEvictedButNotRetried() throws Exception {
        Mapping noCreate = mapping(false, false);
        ProcessingContext<Object> staleCtx = context(noCreate, true, failedRequest(422, "dev-2"));
        when(mappingService.resolveMappingInbound(TENANT, "a/b")).thenReturn(List.of(noCreate));
        when(router.processInboundMessage(any(), any(), anyBoolean(), any(), any())).thenReturn(List.of(staleCtx));

        List<ProcessingContext<Object>> contexts = contextsOf(dispatcher.onMessage(message("a/b", "{}")));

        assertEquals(List.of(staleCtx), contexts);
        verify(cacheManager).removeDeviceFromInboundExternalIdCache(TENANT, new ID("c8y_Serial", "dev-2"));
        verify(router, times(1)).processInboundMessage(any(), anyList(), anyBoolean(), any(), any());
        assertEquals(1, count(COUNTER_ERRORS));
    }

    @Test
    void aNon422FailureNeitherEvictsNorRetries() throws Exception {
        Mapping m = mapping(false, true);
        ProcessingContext<Object> ctx = context(m, true, failedRequest(500, "dev-3"));
        when(mappingService.resolveMappingInbound(TENANT, "a/b")).thenReturn(List.of(m));
        when(router.processInboundMessage(any(), any(), anyBoolean(), any(), any())).thenReturn(List.of(ctx));

        contextsOf(dispatcher.onMessage(message("a/b", "{}")));

        verify(cacheManager, never()).removeDeviceFromInboundExternalIdCache(anyString(), any());
        verify(router, times(1)).processInboundMessage(any(), anyList(), anyBoolean(), any(), any());
    }

    @Test
    void a422RecordedOnlyOnTheContextFallsBackToTheContextExternalId() throws Exception {
        Mapping m = mapping(false, true);
        ProcessingContext<Object> ctx = context(m, true);
        when(ctx.getErrors()).thenReturn(new java.util.concurrent.CopyOnWriteArrayList<>(
                List.of(new SDKException(422, "gone"))));
        when(ctx.getExternalId()).thenReturn("dev-4");
        ProcessingContext<Object> ok = context(m, false);
        when(mappingService.resolveMappingInbound(TENANT, "a/b")).thenReturn(List.of(m));
        when(router.processInboundMessage(any(), any(), anyBoolean(), any(), any()))
                .thenReturn(List.of(ctx)).thenReturn(List.of(ok));

        assertEquals(List.of(ok), contextsOf(dispatcher.onMessage(message("a/b", "{}"))));

        verify(tenantRegistry).removeFromExternalIdCache(TENANT, new ID("c8y_Serial", "dev-4"));
    }

    // ---------- test traffic ----------

    @Test
    void testMessageUsesTheGivenMappingWithoutResolvingAndIsNotCounted() throws Exception {
        Mapping testMapping = mapping(false, false);
        when(router.processInboundMessage(any(), any(), anyBoolean(), any(), any())).thenReturn(List.of());
        ConnectorMessage msg = message("a/b", "{}");

        ProcessingResultWrapper<?> result = dispatcher.onTestMessage(msg, testMapping);
        contextsOf(result);

        verify(mappingService, never()).resolveMappingInbound(anyString(), anyString());
        verify(router).processInboundMessage(eq(msg), eq(List.of(testMapping)), eq(true), eq(configuration), any());
        assertEquals(0, count(COUNTER_TOTAL));
    }

    @Test
    void testMessageThatIsSentForRealUsesRealIdentityResolution() throws Exception {
        Mapping testMapping = mapping(false, false);
        when(router.processInboundMessage(any(), any(), anyBoolean(), any(), any())).thenReturn(List.of());
        ConnectorMessage msg = message("a/b", "{}");
        msg.setSendPayload(true);

        contextsOf(dispatcher.onTestMessage(msg, testMapping));

        verify(router).processInboundMessage(eq(msg), anyList(), eq(false), any(), any());
    }

    @Test
    void connectorNameAndTypeFallBackToUnknownMeterTags() {
        AConnectorClient unnamed = mock(AConnectorClient.class);
        when(unnamed.getMappingService()).thenReturn(mappingService);
        when(unnamed.getTenant()).thenReturn("t-unnamed");
        when(unnamed.getConnectorName()).thenReturn(null);
        when(unnamed.getConnectorType()).thenReturn(null);

        new InboundMessageDispatcher(registry, unnamed, router);

        assertTrue(meters.find(COUNTER_TOTAL).tag("tenant", "t-unnamed")
                .tag("connectorName", "unknown").tag("connectorType", "UNKNOWN").counter() != null);
    }
}
