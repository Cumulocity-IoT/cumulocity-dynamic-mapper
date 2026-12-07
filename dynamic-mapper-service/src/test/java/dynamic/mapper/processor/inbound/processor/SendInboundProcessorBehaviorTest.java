/*
 * Copyright (c) 2022-2026 Cumulocity GmbH.
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package dynamic.mapper.processor.inbound.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.web.bind.annotation.RequestMethod;

import com.cumulocity.model.ID;
import com.cumulocity.model.idtype.GId;
import com.cumulocity.rest.representation.identity.ExternalIDRepresentation;
import com.cumulocity.rest.representation.inventory.ManagedObjectRepresentation;
import com.fasterxml.jackson.databind.ObjectMapper;

import dynamic.mapper.configuration.ServiceConfiguration;
import dynamic.mapper.core.C8YAgent;
import dynamic.mapper.core.DeviceToClientRegistry;
import dynamic.mapper.core.IdentityResolutionService;
import dynamic.mapper.mapping.MappingService;
import dynamic.mapper.model.API;
import dynamic.mapper.model.Direction;
import dynamic.mapper.model.DynamicMapperRequest;
import dynamic.mapper.model.Mapping;
import dynamic.mapper.model.MappingType;
import dynamic.mapper.model.status.MappingStatus;
import dynamic.mapper.processor.runtime.ProcessingContext;
import dynamic.mapper.processor.runtime.ProcessingResultWrapper;

/**
 * Behaviour of {@link SendInboundProcessor} beyond request indexing: bulk-merging of measurements,
 * INVENTORY upserts, source injection, error bookkeeping, deferred state commit and the SparkPlug B
 * birth/active-flag persistence.
 */
@ExtendWith(MockitoExtension.class)
class SendInboundProcessorBehaviorTest {

    private static final String TENANT = "t1";

    @Mock
    private C8YAgent c8yAgent;
    @Mock
    private DeviceToClientRegistry registry;
    @Mock
    private IdentityResolutionService identityResolutionService;
    @Mock
    private MappingService mappingService;

    private final ObjectMapper om = new ObjectMapper();
    private SendInboundProcessor processor;
    private ServiceConfiguration config;
    private MappingStatus status;

    @BeforeEach
    void setUp() {
        processor = new SendInboundProcessor(c8yAgent, registry, identityResolutionService, om, mappingService);
        config = new ServiceConfiguration();
        status = new MappingStatus("id-1", "m", "ident", Direction.INBOUND, "a/b", null, 0L, 0L, 0L, null);
    }

    private Mapping mapping(MappingType type) {
        return Mapping.builder().id("m1").identifier("ident").name("m").direction(Direction.INBOUND)
                .mappingType(type).debug(false).createNonExistingDevice(false).externalIdType("c8y_Serial")
                .build();
    }

    private ProcessingContext<Object> ctx(Mapping m, List<DynamicMapperRequest> requests) {
        ProcessingContext<Object> c = ProcessingContext.<Object>builder().tenant(TENANT).mapping(m)
                .serviceConfiguration(config).topic("a/b").build();
        c.setSendPayload(true);
        c.setRequests(requests);
        return c;
    }

    private DynamicMapperRequest req(API api, String json) {
        return DynamicMapperRequest.builder().predecessor(-1).method(RequestMethod.POST).api(api).request(json)
                .sourceId("42").build();
    }

    private ExternalIDRepresentation extId(String moId) {
        ManagedObjectRepresentation mo = new ManagedObjectRepresentation();
        mo.setId(new GId(moId));
        ExternalIDRepresentation e = new ExternalIDRepresentation();
        e.setManagedObject(mo);
        return e;
    }

    private void expectStatusLookup() {
        when(mappingService.getMappingStatus(eq(TENANT), any())).thenReturn(status);
    }

    // ---- bulk measurement merge ----

    @Test
    void multipleMeasurements_areMergedIntoOneBulkRequestAtTheFirstMeasurementPosition() throws Exception {
        DynamicMapperRequest m1 = req(API.MEASUREMENT, "{\"type\":\"a\"}");
        DynamicMapperRequest ev = req(API.EVENT, "{\"type\":\"e\"}");
        DynamicMapperRequest m2 = req(API.MEASUREMENT, "{\"measurements\":[{\"type\":\"b\"},{\"type\":\"c\"},\"junk\"]}");
        ProcessingContext<Object> c = ctx(mapping(MappingType.JSON), new ArrayList<>(List.of(m1, ev, m2)));
        List<String> sent = new ArrayList<>();
        when(c8yAgent.createMEAO(any(), anyInt())).thenAnswer(inv -> {
            ProcessingContext<?> pc = inv.getArgument(0);
            sent.add(pc.getRequests().get(inv.getArgument(1)).getApi() + ":"
                    + pc.getRequests().get(inv.getArgument(1)).getRequest());
            return null;
        });

        processor.process(c);

        assertEquals(2, c.getRequests().size());
        assertEquals(API.MEASUREMENT, c.getRequests().get(0).getApi());
        assertSame(ev, c.getRequests().get(1));
        Map<?, ?> bulk = om.readValue(c.getRequests().get(0).getRequest(), Map.class);
        List<?> ms = (List<?>) bulk.get("measurements");
        assertEquals(3, ms.size());
        assertEquals("a", ((Map<?, ?>) ms.get(0)).get("type"));
        assertEquals("c", ((Map<?, ?>) ms.get(2)).get("type"));
        assertEquals(2, sent.size());
        assertFalse(c.hasError());
    }

    @Test
    void singleMeasurementAmongOthers_isNotMerged() throws Exception {
        DynamicMapperRequest m1 = req(API.MEASUREMENT, "{\"type\":\"a\"}");
        DynamicMapperRequest ev = req(API.EVENT, "{\"type\":\"e\"}");
        ProcessingContext<Object> c = ctx(mapping(MappingType.JSON), new ArrayList<>(List.of(m1, ev)));

        processor.process(c);

        assertSame(m1, c.getRequests().get(0));
        assertEquals("{\"type\":\"a\"}", m1.getRequest());
    }

    @Test
    void unparsableMeasurementPayload_failsTheWholeMessageAndCountsOneMappingError() throws Exception {
        DynamicMapperRequest m1 = req(API.MEASUREMENT, "{\"type\":\"a\"}");
        DynamicMapperRequest m2 = req(API.MEASUREMENT, "not json");
        ProcessingContext<Object> c = ctx(mapping(MappingType.JSON), new ArrayList<>(List.of(m1, m2)));
        expectStatusLookup();

        processor.process(c);

        assertTrue(c.hasError());
        assertEquals("Failed to parse measurement request for bulk processing", c.getErrors().get(0).getMessage());
        verify(c8yAgent, never()).createMEAO(any(), anyInt());
        assertEquals(1L, status.errors);
        verify(mappingService).increaseAndHandleFailureCount(TENANT, c.getMapping(), status);
    }

    @Test
    void failureInATestRun_doesNotTouchMappingStatus() throws Exception {
        DynamicMapperRequest m1 = req(API.MEASUREMENT, "{\"type\":\"a\"}");
        DynamicMapperRequest m2 = req(API.MEASUREMENT, "not json");
        ProcessingContext<Object> c = ctx(mapping(MappingType.JSON), new ArrayList<>(List.of(m1, m2)));
        c.setTestRun(true);

        processor.process(c);

        assertTrue(c.hasError());
        verify(mappingService, never()).getMappingStatus(any(), any());
        verify(mappingService, never()).increaseAndHandleFailureCount(any(), any(), any());
    }

    // ---- cancellation ----

    @Test
    void cancelledByTimeout_skipsEverything() throws Exception {
        DynamicMapperRequest ev = req(API.EVENT, "{\"type\":\"e\"}");
        ProcessingContext<Object> c = ctx(mapping(MappingType.JSON), new ArrayList<>(List.of(ev)));
        ProcessingResultWrapper<Object> w = ProcessingResultWrapper.<Object>builder().build();
        w.getCancellationRequested().set(true);
        c.setProcessingResultWrapper(w);
        AtomicInteger committed = new AtomicInteger();
        c.setDeferredStateCommit(committed::incrementAndGet);

        processor.process(c);

        verify(c8yAgent, never()).createMEAO(any(), anyInt());
        assertEquals(0, committed.get());
        assertNull(ev.getResponse());
    }

    // ---- non-inventory requests ----

    @Test
    void externalIdResolved_injectsSourceIntoPayloadAndRegistersClientRelation() throws Exception {
        config.setDeviceIsolationMQTTServiceEnabled(true);
        DynamicMapperRequest ev = DynamicMapperRequest.builder().predecessor(-1).method(RequestMethod.POST)
                .api(API.EVENT).request("{\"type\":\"e\"}").externalId("ext-1").externalIdType("c8y_Serial")
                .build();
        ProcessingContext<Object> c = ctx(mapping(MappingType.JSON), new ArrayList<>(List.of(ev)));
        c.setClientId("client-9");
        when(c8yAgent.resolveExternalId2GlobalId(eq(TENANT), any(ID.class), eq(false))).thenReturn(extId("777"));

        processor.process(c);

        Map<?, ?> payload = om.readValue(ev.getRequest(), Map.class);
        assertEquals("777", ((Map<?, ?>) payload.get("source")).get("id"));
        assertEquals("777", ev.getSourceId());
        verify(registry).addOrUpdateClientRelation(TENANT, "client-9", "777");
    }

    @Test
    void externalIdResolved_forMeasurementBulk_leavesPayloadUntouched() throws Exception {
        String bulk = "{\"measurements\":[{\"type\":\"a\"}]}";
        DynamicMapperRequest m = DynamicMapperRequest.builder().predecessor(-1).method(RequestMethod.POST)
                .api(API.MEASUREMENT).request(bulk).externalId("ext-1").externalIdType("c8y_Serial").build();
        ProcessingContext<Object> c = ctx(mapping(MappingType.JSON), new ArrayList<>(List.of(m)));
        when(c8yAgent.resolveExternalId2GlobalId(eq(TENANT), any(ID.class), anyBoolean())).thenReturn(extId("5"));

        processor.process(c);

        assertEquals(bulk, m.getRequest());
        assertEquals("5", m.getSourceId());
        verify(registry, never()).addOrUpdateClientRelation(any(), any(), any());
    }

    @Test
    void sendPayloadDisabled_resolvesButDoesNotSend() throws Exception {
        DynamicMapperRequest ev = req(API.EVENT, "{\"type\":\"e\"}");
        ProcessingContext<Object> c = ctx(mapping(MappingType.JSON), new ArrayList<>(List.of(ev)));
        c.setSendPayload(false);

        processor.process(c);

        verify(c8yAgent, never()).createMEAO(any(), anyInt());
        assertNull(ev.getResponse());
        assertFalse(c.hasError());
    }

    @Test
    void createMeaoResult_isStoredAsJsonResponse() throws Exception {
        DynamicMapperRequest ev = req(API.EVENT, "{\"type\":\"e\"}");
        ProcessingContext<Object> c = ctx(mapping(MappingType.JSON), new ArrayList<>(List.of(ev)));
        com.cumulocity.rest.representation.event.EventRepresentation created =
                new com.cumulocity.rest.representation.event.EventRepresentation();
        created.setType("created-type");
        when(c8yAgent.createMEAO(c, 0)).thenReturn(created);

        processor.process(c);

        assertTrue(ev.getResponse().contains("created-type"));
    }

    @Test
    void failingRequest_isMarkedAndWrappedInAProcessingException() throws Exception {
        DynamicMapperRequest ev = req(API.EVENT, "{\"type\":\"e\"}");
        ProcessingContext<Object> c = ctx(mapping(MappingType.JSON), new ArrayList<>(List.of(ev)));
        when(c8yAgent.createMEAO(any(), anyInt())).thenThrow(new IllegalStateException("boom"));
        expectStatusLookup();

        processor.process(c);

        assertEquals("boom", ev.getError().getMessage());
        assertTrue(c.getErrors().get(0).getMessage().contains("Error sending request: boom"));
        assertEquals(1L, status.errors);
    }

    // ---- deferred state ----

    @Test
    void deferredStateIsCommittedOnSuccessAndRolledBackOnFailure() throws Exception {
        AtomicInteger commit = new AtomicInteger();
        AtomicInteger rollback = new AtomicInteger();
        DynamicMapperRequest ok = req(API.EVENT, "{}");
        ProcessingContext<Object> good = ctx(mapping(MappingType.JSON), new ArrayList<>(List.of(ok)));
        good.setDeferredStateCommit(commit::incrementAndGet);
        good.setDeferredStateRollback(rollback::incrementAndGet);
        processor.process(good);
        assertEquals(1, commit.get());
        assertEquals(0, rollback.get());

        DynamicMapperRequest bad = req(API.ALARM, "{}");
        ProcessingContext<Object> failing = ctx(mapping(MappingType.JSON), new ArrayList<>(List.of(bad)));
        failing.setDeferredStateCommit(commit::incrementAndGet);
        failing.setDeferredStateRollback(rollback::incrementAndGet);
        when(c8yAgent.createMEAO(failing, 0)).thenThrow(new RuntimeException("x"));
        expectStatusLookup();
        processor.process(failing);
        assertEquals(1, commit.get());
        assertEquals(1, rollback.get());
    }

    // ---- processing alarms ----

    @Test
    void alarmCreationFailure_isSwallowedAndRemainingAlarmsStillRaised() throws Exception {
        ProcessingContext<Object> c = ctx(mapping(MappingType.JSON), new ArrayList<>());
        c.setSourceId("9");
        c.getAlarms().add("first");
        c.getAlarms().add("second");
        when(c8yAgent.createAlarm(any(), eq("first"), any(), any(), any(), any()))
                .thenThrow(new RuntimeException("down"));

        processor.process(c);

        verify(c8yAgent).createAlarm(any(), eq("first"), any(), any(), any(), any());
        verify(c8yAgent).createAlarm(any(), eq("second"), any(), any(), any(), any());
        assertFalse(c.hasError());
    }

    // ---- inventory ----

    @Test
    void inventoryRequest_upsertsDeviceAndPropagatesTheResolvedId() throws Exception {
        config.setDeviceIsolationMQTTServiceEnabled(true);
        DynamicMapperRequest inv = DynamicMapperRequest.builder().predecessor(-1).method(RequestMethod.POST)
                .api(API.INVENTORY).request("{\"name\":\"d\"}").externalId("ext").externalIdType("c8y_Serial")
                .build();
        ProcessingContext<Object> c = ctx(mapping(MappingType.JSON), new ArrayList<>(List.of(inv)));
        c.setClientId("cl");
        when(c8yAgent.resolveExternalId2GlobalId(eq(TENANT), any(ID.class), eq(false))).thenReturn(extId("100"));
        ManagedObjectRepresentation device = new ManagedObjectRepresentation();
        device.setId(new GId("101"));
        device.setName("dev");
        when(c8yAgent.upsertDevice(eq(TENANT), any(ID.class), same(c), eq(0))).thenReturn(device);

        processor.process(c);

        assertEquals("101", inv.getSourceId());
        assertEquals("101", c.getSourceId());
        assertTrue(inv.getResponse().contains("\"name\":\"dev\""));
        verify(registry).addOrUpdateClientRelation(TENANT, "cl", "100");
    }

    @Test
    void inventoryRequestWithoutExternalId_upsertsWithNullIdentity() throws Exception {
        DynamicMapperRequest inv = req(API.INVENTORY, "{}");
        ProcessingContext<Object> c = ctx(mapping(MappingType.JSON), new ArrayList<>(List.of(inv)));
        ManagedObjectRepresentation device = new ManagedObjectRepresentation();
        device.setId(new GId("55"));
        when(c8yAgent.upsertDevice(TENANT, null, c, 0)).thenReturn(device);

        processor.process(c);

        verify(c8yAgent, never()).resolveExternalId2GlobalId(any(), any(), anyBoolean());
        assertEquals("55", c.getSourceId());
    }

    @Test
    void inventoryUpsertFailure_isRecordedOnRequestAndContext() throws Exception {
        DynamicMapperRequest inv = req(API.INVENTORY, "{}");
        ProcessingContext<Object> c = ctx(mapping(MappingType.JSON), new ArrayList<>(List.of(inv)));
        when(c8yAgent.upsertDevice(any(), any(), any(), anyInt())).thenThrow(new IllegalArgumentException("nope"));
        expectStatusLookup();

        processor.process(c);

        assertEquals("nope", inv.getError().getMessage());
        assertTrue(c.hasError());
        assertNull(c.getSourceId());
    }

    // ---- SparkPlug B ----

    private ProcessingContext<Object> sparkplug(String topic, Object payload) {
        ProcessingContext<Object> c = ctx(mapping(MappingType.SPARKPLUGB), new ArrayList<>());
        c.setTopic(topic);
        c.setPayload(payload);
        return c;
    }

    private Map<String, Object> birthPayload() {
        Map<String, Object> m1 = new LinkedHashMap<>();
        m1.put("alias", 1L);
        m1.put("name", "temp");
        m1.put("dataType", "Float");
        Map<String, Object> noAlias = new LinkedHashMap<>();
        noAlias.put("name", "ignored");
        Map<String, Object> m2 = new LinkedHashMap<>();
        m2.put("alias", 2L);
        List<Object> metrics = new ArrayList<>(List.of(m1, noAlias, "junk", m2));
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("metrics", metrics);
        return p;
    }

    @SuppressWarnings("unchecked")
    private Map<Long, Map<String, Object>> capturedAliasMap(String moId, String key) {
        ArgumentCaptor<Object> cap = ArgumentCaptor.forClass(Object.class);
        verify(c8yAgent).storeManagedObjectFragment(eq(TENANT), eq(moId), eq(key), cap.capture(), eq(false));
        return (Map<Long, Map<String, Object>>) cap.getValue();
    }

    @Test
    void nbirth_withInventorySourceId_storesAliasMapOnThatDevice() throws Exception {
        ProcessingContext<Object> c = sparkplug("spBv1.0/g/NBIRTH/n", birthPayload());
        c.setSourceId("200");

        processor.process(c);

        Map<Long, Map<String, Object>> alias = capturedAliasMap("200", "sparkPlugB_NBIRTH");
        assertEquals(2, alias.size());
        assertEquals(Map.of("name", "temp", "dataType", "Float"), alias.get(1L));
        assertTrue(alias.get(2L).isEmpty());
        verify(c8yAgent).storeManagedObjectFragment(TENANT, "200", "sparkPlugB_isActive", true, false);
    }

    @Test
    void nbirth_withoutSourceId_resolvesNodeByGroupAndEdgeNodeId() throws Exception {
        ProcessingContext<Object> c = sparkplug("spBv1.0/grp/NBIRTH/edge", birthPayload());
        c.setTestExternalIdPrefix("T_");
        ArgumentCaptor<ID> id = ArgumentCaptor.forClass(ID.class);
        when(c8yAgent.resolveExternalId2GlobalId(eq(TENANT), id.capture(), eq(false))).thenReturn(extId("300"));

        processor.process(c);

        assertEquals("T_grp_edge", id.getAllValues().get(0).getValue());
        assertEquals("c8y_Serial", id.getAllValues().get(0).getType());
        capturedAliasMap("300", "sparkPlugB_NBIRTH");
    }

    @Test
    void nbirth_unknownNode_createNonExistingDeviceOff_storesNothing() throws Exception {
        ProcessingContext<Object> c = sparkplug("spBv1.0/g/NBIRTH/n", birthPayload());

        processor.process(c);

        verify(c8yAgent, never()).storeManagedObjectFragment(any(), any(), any(), any(), anyBoolean());
        verify(identityResolutionService, never()).getOrCreateDeviceThreadSafe(any(), any(), any(), any(), any());
        assertFalse(c.hasError());
    }

    @Test
    void nbirth_unknownNode_createNonExistingDeviceOn_autoCreatesAndStores() throws Exception {
        ProcessingContext<Object> c = sparkplug("spBv1.0/g/NBIRTH/n", birthPayload());
        c.getMapping().setCreateNonExistingDevice(true);
        when(identityResolutionService.getOrCreateDeviceThreadSafe(eq(TENANT), eq("c8y_Serial"), eq("g_n"),
                any(ID.class), same(c))).thenReturn("901");

        processor.process(c);

        capturedAliasMap("901", "sparkPlugB_NBIRTH");
        // the auto-created NODE becomes the context's device, so the isActive update targets it without a
        // second lookup of the (still unresolvable) external id
        assertEquals("901", c.getSourceId());
        verify(c8yAgent).storeManagedObjectFragment(eq(TENANT), eq("901"), eq("sparkPlugB_isActive"),
                eq(true), anyBoolean());
    }

    @Test
    void nbirth_autoCreateReturnsNullOrThrows_storesNoAliasMap() throws Exception {
        ProcessingContext<Object> nullId = sparkplug("spBv1.0/g/NBIRTH/n", birthPayload());
        nullId.getMapping().setCreateNonExistingDevice(true);
        when(identityResolutionService.getOrCreateDeviceThreadSafe(any(), any(), any(), any(), any()))
                .thenReturn(null).thenThrow(new RuntimeException("c8y down"));

        processor.process(nullId);
        ProcessingContext<Object> thrown = sparkplug("spBv1.0/g/NBIRTH/n", birthPayload());
        thrown.getMapping().setCreateNonExistingDevice(true);
        processor.process(thrown);

        verify(c8yAgent, never()).storeManagedObjectFragment(any(), any(), eq("sparkPlugB_NBIRTH"), any(),
                anyBoolean());
        assertFalse(thrown.hasError());
    }

    @Test
    void nbirth_payloadWithoutMetricsList_storesNoAliasMap() throws Exception {
        ProcessingContext<Object> notMap = sparkplug("spBv1.0/g/NBIRTH/n", "string payload");
        notMap.setSourceId("1");
        ProcessingContext<Object> noList = sparkplug("spBv1.0/g/NBIRTH/n", Map.of("metrics", "x"));
        noList.setSourceId("1");

        processor.process(notMap);
        processor.process(noList);

        verify(c8yAgent, never()).storeManagedObjectFragment(any(), any(), eq("sparkPlugB_NBIRTH"), any(),
                anyBoolean());
    }

    @Test
    void dbirth_storesAliasMapOnTheNodeUnderADeviceSpecificKey() throws Exception {
        ProcessingContext<Object> c = sparkplug("spBv1.0/g/DBIRTH/n/sensor1", birthPayload());
        when(c8yAgent.resolveExternalId2GlobalId(eq(TENANT), any(ID.class), eq(false))).thenReturn(extId("400"));

        processor.process(c);

        capturedAliasMap("400", "sparkPlugB_DBIRTH_sensor1");
        verify(c8yAgent).storeManagedObjectFragment(TENANT, "400", "sparkPlugB_isActive_sensor1", true, false);
    }

    @Test
    void dbirth_withoutDeviceSegmentOrWithoutNode_storesNothing() throws Exception {
        ProcessingContext<Object> shortTopic = sparkplug("spBv1.0/g/DBIRTH/n", birthPayload());
        ProcessingContext<Object> noNode = sparkplug("spBv1.0/g/DBIRTH/n/d", birthPayload());

        processor.process(shortTopic);
        processor.process(noNode);

        verify(c8yAgent, never()).storeManagedObjectFragment(any(), any(), any(), any(), anyBoolean());
    }

    @Test
    void ndeath_setsActiveFlagFalseOnResolvedNode() throws Exception {
        ProcessingContext<Object> c = sparkplug("spBv1.0/g/NDEATH/n", Map.of());
        when(c8yAgent.resolveExternalId2GlobalId(eq(TENANT), any(ID.class), eq(false))).thenReturn(extId("500"));

        processor.process(c);

        verify(c8yAgent).storeManagedObjectFragment(TENANT, "500", "sparkPlugB_isActive", false, false);
    }

    @Test
    void ndeath_unknownNode_isIgnored() throws Exception {
        ProcessingContext<Object> c = sparkplug("spBv1.0/g/NDEATH/n", Map.of());

        processor.process(c);

        verify(c8yAgent, never()).storeManagedObjectFragment(any(), any(), any(), any(), anyBoolean());
    }

    @Test
    void ddeathAndDdata_setDeviceLevelActiveFlagOnNode() throws Exception {
        when(c8yAgent.resolveExternalId2GlobalId(eq(TENANT), any(ID.class), eq(false))).thenReturn(extId("600"));

        processor.process(sparkplug("spBv1.0/g/DDEATH/n/d1", Map.of()));
        processor.process(sparkplug("spBv1.0/g/DDATA/n/d1", Map.of()));

        verify(c8yAgent).storeManagedObjectFragment(TENANT, "600", "sparkPlugB_isActive_d1", false, false);
        verify(c8yAgent).storeManagedObjectFragment(TENANT, "600", "sparkPlugB_isActive_d1", true, false);
    }

    @Test
    void ddataOnShortTopicOrUnknownNode_isIgnored() throws Exception {
        processor.process(sparkplug("spBv1.0/g/DDATA/n", Map.of()));
        processor.process(sparkplug("spBv1.0/g/DDATA/n/d", Map.of()));

        verify(c8yAgent, never()).storeManagedObjectFragment(any(), any(), any(), any(), anyBoolean());
    }

    @Test
    void commandAndStateMessages_doNotChangeAnyFlag() throws Exception {
        processor.process(sparkplug("spBv1.0/g/NCMD/n", Map.of()));
        processor.process(sparkplug("spBv1.0/g/DCMD/n/d", Map.of()));
        processor.process(sparkplug("spBv1.0/STATE/host/x", Map.of()));
        processor.process(sparkplug("short/topic", Map.of()));

        verify(c8yAgent, never()).storeManagedObjectFragment(any(), any(), any(), any(), anyBoolean());
        verify(c8yAgent, never()).resolveExternalId2GlobalId(any(), any(), anyBoolean());
    }

    @Test
    void nonSparkplugMapping_neverTouchesSparkplugFragments() throws Exception {
        ProcessingContext<Object> c = ctx(mapping(MappingType.JSON), new ArrayList<>());
        c.setTopic("spBv1.0/g/NBIRTH/n");
        c.setPayload(birthPayload());

        processor.process(c);

        verify(c8yAgent, never()).storeManagedObjectFragment(any(), any(), any(), any(), anyBoolean());
    }

    @Test
    void sparkplugPersistenceFailure_countsAsMappingErrorAndRollsBack() throws Exception {
        ProcessingContext<Object> c = sparkplug("spBv1.0/g/NBIRTH/n", birthPayload());
        c.setSourceId("700");
        AtomicInteger rollback = new AtomicInteger();
        c.setDeferredStateRollback(rollback::incrementAndGet);
        doThrow(new IllegalStateException("store failed")).when(c8yAgent)
                .storeManagedObjectFragment(anyString(), anyString(), anyString(), any(), anyBoolean());
        expectStatusLookup();

        processor.process(c);

        assertTrue(c.hasError());
        assertTrue(c.getErrors().get(0).getMessage().contains("store failed"));
        assertEquals(1, rollback.get());
        assertEquals(1L, status.errors);
        verify(mappingService, times(1)).increaseAndHandleFailureCount(TENANT, c.getMapping(), status);
    }
}
