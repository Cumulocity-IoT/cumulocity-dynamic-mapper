/*
 * Copyright (c) 2022-2026 Cumulocity GmbH.
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package dynamic.mapper.processor.inbound.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.bind.annotation.RequestMethod;

import com.cumulocity.model.ID;
import com.cumulocity.model.idtype.GId;
import com.cumulocity.rest.representation.identity.ExternalIDRepresentation;
import com.cumulocity.rest.representation.inventory.ManagedObjectRepresentation;
import com.cumulocity.sdk.client.ProcessingMode;
import com.fasterxml.jackson.databind.ObjectMapper;

import dynamic.mapper.configuration.ServiceConfiguration;
import dynamic.mapper.core.C8YAgent;
import dynamic.mapper.core.IdentityResolutionService;
import dynamic.mapper.mapping.MappingService;
import dynamic.mapper.mapping.resolver.InventoryFilterEvaluator;
import dynamic.mapper.model.API;
import dynamic.mapper.model.Direction;
import dynamic.mapper.model.DynamicMapperRequest;
import dynamic.mapper.model.Mapping;
import dynamic.mapper.model.MappingType;
import dynamic.mapper.model.Qos;
import dynamic.mapper.model.Substitution;
import dynamic.mapper.model.TransformationType;
import dynamic.mapper.model.status.MappingStatus;
import dynamic.mapper.processor.CommonProcessor;
import dynamic.mapper.processor.model.CumulocityObject;
import dynamic.mapper.processor.model.CumulocityType;
import dynamic.mapper.processor.model.ExternalId;
import dynamic.mapper.processor.model.MappingAction;
import dynamic.mapper.processor.runtime.ProcessingContext;

/**
 * Flow-result (Smart Function) handling of {@link FlowResultInboundProcessor} beyond the basic
 * paths in {@code FlowResultInboundProcessorTest}: batching of measurements, event/alarm fan-out,
 * CUSTOM routing, managed-object identity merge, implicit device creation, skip conditions,
 * inventory filter and error accounting. Uses the production processor and a real
 * {@link ObjectMapper}.
 */
class FlowResultInboundProcessorBehaviorTest {

    private static final String TENANT = "tenantA";
    private static final String EXT_TYPE = "c8y_Serial";
    private static final ObjectMapper JSON = new ObjectMapper();

    private MappingService mappingService;
    private C8YAgent c8yAgent;
    private IdentityResolutionService identityService;
    private InventoryFilterEvaluator filterEvaluator;
    private FlowResultInboundProcessor processor;
    private Mapping mapping;
    private MappingStatus mappingStatus;
    private ProcessingContext<Object> context;

    @BeforeEach
    void setUp() throws Exception {
        mappingService = mock(MappingService.class);
        c8yAgent = mock(C8YAgent.class);
        identityService = mock(IdentityResolutionService.class);
        filterEvaluator = mock(InventoryFilterEvaluator.class);
        processor = new FlowResultInboundProcessor(mappingService, c8yAgent, JSON, identityService);
        ReflectionTestUtils.setField(processor, CommonProcessor.class, "inventoryFilterEvaluator", filterEvaluator,
                InventoryFilterEvaluator.class);
        ReflectionTestUtils.setField(processor, CommonProcessor.class, "c8yAgent", c8yAgent, C8YAgent.class);

        mapping = Mapping.builder()
                .id("m1").identifier("map-1").name("Mapping 1")
                .mappingType(MappingType.JSON).transformationType(TransformationType.SMART_FUNCTION)
                .targetAPI(API.MEASUREMENT).direction(Direction.INBOUND)
                .debug(true).active(true).qos(Qos.AT_MOST_ONCE)
                .useExternalId(true).externalIdType(EXT_TYPE)
                .createNonExistingDevice(false).updateExistingDevice(true)
                .substitutions(new Substitution[0])
                .build();
        mappingStatus = new MappingStatus("m1", "Mapping 1", "map-1", Direction.INBOUND, "t/#", "out",
                0L, 0L, 0L, null);
        when(mappingService.getMappingStatus(TENANT, mapping)).thenReturn(mappingStatus);
        context = ProcessingContext.<Object>builder()
                .tenant(TENANT).mapping(mapping)
                .serviceConfiguration(mock(ServiceConfiguration.class))
                .payload(new HashMap<String, Object>()).topic("t/a").clientId("client").build();
        resolves("dev-1", "4711");
    }

    private void resolves(String externalId, String c8yId) throws Exception {
        ManagedObjectRepresentation mo = new ManagedObjectRepresentation();
        mo.setId(new GId(c8yId));
        ExternalIDRepresentation rep = new ExternalIDRepresentation();
        rep.setManagedObject(mo);
        when(c8yAgent.resolveExternalId2GlobalId(eq(TENANT), eq(new ID(EXT_TYPE, externalId)), any()))
                .thenReturn(rep);
    }

    private static CumulocityObject obj(CumulocityType type, Object payload) {
        CumulocityObject o = new CumulocityObject();
        o.setCumulocityType(type);
        o.setAction(MappingAction.CREATE);
        o.setPayload(payload);
        o.setExternalSource(new ArrayList<>(List.of(new ExternalId("dev-1", EXT_TYPE))));
        return o;
    }

    private static Map<String, Object> map(Object... kv) {
        Map<String, Object> m = new HashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    private void run(Object flowResult) throws Exception {
        context.setFlowResult(flowResult);
        processor.process(context);
    }

    private static Map<?, ?> body(DynamicMapperRequest r) throws Exception {
        return JSON.readValue(r.getRequest(), Map.class);
    }

    // ---- skip conditions --------------------------------------------------------------------

    @Test
    void missingOrEmptyFlowResultIsIgnored() throws Exception {
        run(null);
        assertTrue(context.isIgnoreFurtherProcessing());

        context.setIgnoreFurtherProcessing(false);
        run(new ArrayList<>());
        assertTrue(context.isIgnoreFurtherProcessing());
        assertTrue(context.getRequests().isEmpty());
    }

    @Test
    void messageThatIsNotACumulocityObjectProducesNoRequestAndIgnoresFurtherProcessing() throws Exception {
        run(List.of("just a string"));

        assertTrue(context.getRequests().isEmpty());
        assertTrue(context.isIgnoreFurtherProcessing());
        assertFalse(context.hasError());
    }

    @Test
    void messageWithoutCumulocityTypeAddsWarning() throws Exception {
        run(obj(null, map("a", 1)));

        assertTrue(context.getRequests().isEmpty());
        assertEquals(1, context.getWarnings().size());
        assertTrue(context.getWarnings().get(0).contains("missing cumulocityType"), context.getWarnings().get(0));
    }

    @Test
    void unknownDeviceWithoutImplicitCreationAddsWarning() throws Exception {
        when(c8yAgent.resolveExternalId2GlobalId(eq(TENANT), eq(new ID(EXT_TYPE, "ghost")), any())).thenReturn(null);
        CumulocityObject o = obj(CumulocityType.EVENT, map("type", "x"));
        o.setExternalSource(new ArrayList<>(List.of(new ExternalId("ghost", EXT_TYPE))));

        run(o);

        assertTrue(context.getRequests().isEmpty());
        assertTrue(context.getWarnings().get(0).contains("'ghost'"), context.getWarnings().get(0));
        assertTrue(context.isIgnoreFurtherProcessing());
    }

    @Test
    void messageWithoutExternalSourceOrSourceIdIsSkippedWithAWarning() throws Exception {
        CumulocityObject o = obj(CumulocityType.EVENT, map("type", "x"));
        o.setExternalSource(null); // obj() gives every object an external source

        run(o);

        // never addressed to the mapping's generic device identifier token ("_IDENTITY_.externalId")
        assertTrue(context.getRequests().isEmpty(), "got: " + context.getRequests());
        assertEquals(1, context.getWarnings().size());
        assertTrue(context.getWarnings().get(0).contains("no externalSource provided"), context.getWarnings().get(0));
    }

    // ---- implicit device --------------------------------------------------------------------

    @Test
    void unknownDeviceIsCreatedThroughTheThreadSafeIdentityServiceWhenEnabled() throws Exception {
        mapping.setCreateNonExistingDevice(true);
        when(c8yAgent.resolveExternalId2GlobalId(eq(TENANT), eq(new ID(EXT_TYPE, "new")), any())).thenReturn(null);
        when(identityService.getOrCreateDeviceThreadSafe(eq(TENANT), eq(EXT_TYPE), eq("new"),
                eq(new ID(EXT_TYPE, "new")), any())).thenReturn("8888");
        CumulocityObject o = obj(CumulocityType.EVENT, map("type", "x"));
        o.setExternalSource(new ArrayList<>(List.of(new ExternalId("new", EXT_TYPE))));

        run(o);

        assertEquals(1, context.getRequests().size());
        DynamicMapperRequest r = context.getRequests().get(0);
        assertEquals("8888", r.getSourceId());
        assertEquals("new", r.getExternalId());
        assertEquals("8888", ((Map<?, ?>) body(r).get("source")).get("id"));
    }

    @Test
    void failedImplicitDeviceCreationAddsWarningAndNoRequest() throws Exception {
        mapping.setCreateNonExistingDevice(true);
        when(c8yAgent.resolveExternalId2GlobalId(eq(TENANT), eq(new ID(EXT_TYPE, "new")), any())).thenReturn(null);
        when(identityService.getOrCreateDeviceThreadSafe(anyString(), anyString(), anyString(), any(), any()))
                .thenReturn(null);
        CumulocityObject o = obj(CumulocityType.EVENT, map("type", "x"));
        o.setExternalSource(new ArrayList<>(List.of(new ExternalId("new", EXT_TYPE))));

        run(o);

        assertTrue(context.getRequests().isEmpty());
        assertTrue(context.getWarnings().get(0).contains("Failed to create implicit device"),
                context.getWarnings().get(0));
    }

    // ---- request shapes ---------------------------------------------------------------------

    @Test
    void singleMeasurementIsWrappedIntoACollectionWithSourceId() throws Exception {
        run(obj(CumulocityType.MEASUREMENT, map("type", "temp")));

        DynamicMapperRequest r = context.getRequests().get(0);
        assertEquals(API.MEASUREMENT, r.getApi());
        assertEquals("4711", r.getSourceId());
        List<?> measurements = (List<?>) body(r).get("measurements");
        assertEquals(1, measurements.size());
        Map<?, ?> m = (Map<?, ?>) measurements.get(0);
        assertEquals("temp", m.get("type"));
        assertEquals("4711", ((Map<?, ?>) m.get("source")).get("id"));
    }

    @Test
    void measurementCollectionGetsSourceInjectedIntoEveryEntry() throws Exception {
        List<Map<String, Object>> entries = new ArrayList<>();
        entries.add(map("type", "a"));
        entries.add(map("type", "b", "source", map("id", "forged")));

        run(obj(CumulocityType.MEASUREMENT, map("measurements", entries)));

        List<?> measurements = (List<?>) body(context.getRequests().get(0)).get("measurements");
        assertEquals(2, measurements.size());
        for (Object m : measurements) {
            assertEquals("4711", ((Map<?, ?>) ((Map<?, ?>) m).get("source")).get("id"));
        }
    }

    @Test
    void eventsArrayFansOutToOneRequestPerEvent() throws Exception {
        List<Map<String, Object>> events = new ArrayList<>();
        events.add(map("type", "e1"));
        events.add(map("type", "e2"));

        run(obj(CumulocityType.EVENT, map("events", events)));

        assertEquals(2, context.getRequests().size());
        assertEquals("e1", body(context.getRequests().get(0)).get("type"));
        assertEquals("e2", body(context.getRequests().get(1)).get("type"));
        for (DynamicMapperRequest r : context.getRequests()) {
            assertEquals(API.EVENT, r.getApi());
            assertEquals("4711", r.getSourceId());
            assertEquals("dev-1", r.getExternalId());
            assertEquals("4711", ((Map<?, ?>) body(r).get("source")).get("id"));
        }
    }

    @Test
    void alarmsArrayFansOutToOneRequestPerAlarm() throws Exception {
        List<Map<String, Object>> alarms = new ArrayList<>();
        alarms.add(map("type", "a1"));
        alarms.add(map("type", "a2"));
        alarms.add(map("type", "a3"));

        run(obj(CumulocityType.ALARM, map("alarms", alarms)));

        assertEquals(3, context.getRequests().size());
        assertEquals(List.of("a1", "a2", "a3"), context.getRequests().stream().map(r -> {
            try {
                return (String) body(r).get("type");
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }).toList());
        assertEquals(API.ALARM, context.getRequests().get(0).getApi());
    }

    @Test
    void singleAlarmIsSentAsOneRequestWithAction() throws Exception {
        CumulocityObject o = obj(CumulocityType.ALARM, map("type", "a1", "severity", "MAJOR"));
        o.setAction(MappingAction.UPDATE);

        run(o);

        DynamicMapperRequest r = context.getRequests().get(0);
        assertEquals(RequestMethod.PUT, r.getMethod());
        assertEquals("MAJOR", body(r).get("severity"));
        assertEquals("4711", ((Map<?, ?>) body(r).get("source")).get("id"));
    }

    @Test
    void explicitSourceIdIsUsedWithoutLookup() throws Exception {
        CumulocityObject o = obj(CumulocityType.EVENT, map("type", "x"));
        o.setSourceId("123");

        run(o);

        assertEquals("123", context.getRequests().get(0).getSourceId());
        verify(c8yAgent, never()).resolveExternalId2GlobalId(anyString(), any(), any());
    }

    @Test
    void uint8ArrayPayloadIsParsedAsJson() throws Exception {
        byte[] json = "{\"type\":\"fromBytes\"}".getBytes(StandardCharsets.UTF_8);
        List<Integer> bytes = new ArrayList<>();
        for (byte b : json) {
            bytes.add((int) b);
        }

        run(obj(CumulocityType.EVENT, bytes));

        assertEquals("fromBytes", body(context.getRequests().get(0)).get("type"));
    }

    @Test
    void nullPayloadBecomesEmptyObjectWithSource() throws Exception {
        run(obj(CumulocityType.EVENT, null));

        Map<?, ?> b = body(context.getRequests().get(0));
        assertEquals(1, b.size());
        assertEquals("4711", ((Map<?, ?>) b.get("source")).get("id"));
    }

    @Test
    void managedObjectPatchCarriesDeviceIdentityFromContextData() throws Exception {
        CumulocityObject o = obj(CumulocityType.MANAGED_OBJECT, map("c8y_Hardware", map("model", "X")));
        o.setAction(MappingAction.PATCH);
        o.setContextData(map("deviceName", "Pump 1", "deviceType", "pump",
                "deviceFragments", map("c8y_Extra", map("a", 1))));

        run(o);

        DynamicMapperRequest r = context.getRequests().get(0);
        assertEquals(API.INVENTORY, r.getApi());
        assertEquals(RequestMethod.PATCH, r.getMethod());
        Map<?, ?> b = body(r);
        assertEquals("Pump 1", b.get("name"));
        assertEquals("pump", b.get("type"));
        assertEquals(Map.of("a", 1), b.get("c8y_Extra"));
        assertEquals(Map.of("model", "X"), b.get("c8y_Hardware"));
    }

    @Test
    void contextDataSetsProcessingModeAndAttachment() throws Exception {
        CumulocityObject o = obj(CumulocityType.EVENT, map("type", "x"));
        o.setContextData(map("processingMode", "TRANSIENT", "attachmentName", "f.bin",
                "attachmentType", "application/octet-stream", "attachmentData", "AAEC",
                "deviceGroups", List.of("g1")));

        run(o);

        assertEquals(ProcessingMode.TRANSIENT, context.getProcessingMode());
        assertEquals("f.bin", context.getBinaryInfo().getName());
        assertEquals("application/octet-stream", context.getBinaryInfo().getType());
        assertEquals("AAEC", context.getBinaryInfo().getData());
        assertEquals(List.of("g1"), context.getDeviceGroups());
    }

    @Test
    void objectsWithDeviceCreationContextDataAreProcessedFirst() throws Exception {
        CumulocityObject plain = obj(CumulocityType.ALARM, map("type", "a"));
        CumulocityObject creating = obj(CumulocityType.EVENT, map("type", "e"));
        creating.setContextData(map("deviceType", "t"));

        run(List.of(plain, "ignored", creating));

        assertEquals(List.of(API.EVENT, API.ALARM),
                context.getRequests().stream().map(DynamicMapperRequest::getApi).toList());
    }

    // ---- CUSTOM routing ---------------------------------------------------------------------

    @Test
    void customRouteCallsTheTenantLocalServicePathWithoutDeviceResolution() throws Exception {
        CumulocityObject o = obj(CumulocityType.CUSTOM, map("k", "v"));
        o.setTargetPath("/service/my-ms/hook");
        o.setAction(MappingAction.UPDATE);

        run(o);

        DynamicMapperRequest r = context.getRequests().get(0);
        assertEquals(API.CUSTOM, r.getApi());
        assertEquals("/service/my-ms/hook", r.getPathCumulocity());
        assertEquals(RequestMethod.PUT, r.getMethod());
        assertEquals("v", body(r).get("k"));
        verify(c8yAgent, never()).resolveExternalId2GlobalId(anyString(), any(), any());
    }

    @Test
    void theActionDecidesTheHttpMethodOfACustomRoute() throws Exception {
        List<CumulocityObject> objects = new ArrayList<>();
        for (MappingAction action : List.of(MappingAction.CREATE, MappingAction.UPDATE, MappingAction.PATCH,
                MappingAction.DELETE)) {
            CumulocityObject o = obj(CumulocityType.CUSTOM, map("k", "v"));
            o.setTargetPath("/service/my-ms/hook");
            o.setAction(action);
            objects.add(o);
        }

        run(objects);

        assertEquals(List.of(RequestMethod.POST, RequestMethod.PUT, RequestMethod.PATCH, RequestMethod.DELETE),
                context.getRequests().stream().map(DynamicMapperRequest::getMethod).toList());
    }

    @Test
    void aMeasurementAndACustomRouteCanBeReturnedTogether() throws Exception {
        CumulocityObject measurement = obj(CumulocityType.MEASUREMENT, map("type", "c8y_Temp"));
        CumulocityObject forward = obj(CumulocityType.CUSTOM, map("reading", 21.5));
        forward.setTargetPath("/service/my-ms/ingest");

        run(List.of(measurement, forward));

        assertEquals(List.of(API.MEASUREMENT, API.CUSTOM),
                context.getRequests().stream().map(DynamicMapperRequest::getApi).toList());
        assertEquals("/service/my-ms/ingest", context.getRequests().get(1).getPathCumulocity());
        assertEquals("4711", context.getRequests().get(0).getSourceId());
        // The custom route's body is sent as returned: no collection wrapper, no source injected.
        assertEquals(21.5, body(context.getRequests().get(1)).get("reading"));
        assertFalse(body(context.getRequests().get(1)).containsKey("source"));
    }

    @Test
    void aCustomRouteIgnoresExternalSource() throws Exception {
        CumulocityObject o = obj(CumulocityType.CUSTOM, map("k", "v"));
        o.setTargetPath("/service/my-ms/hook");
        o.setExternalSource(new ArrayList<>(List.of(new ExternalId("unknown-device", EXT_TYPE))));

        run(o);

        assertEquals(1, context.getRequests().size());
        assertFalse(context.hasError());
        verify(c8yAgent, never()).resolveExternalId2GlobalId(anyString(), any(), any());
    }

    @Test
    void customRouteOutsideServicePrefixIsRejected() throws Exception {
        CumulocityObject o = obj(CumulocityType.CUSTOM, map("k", "v"));
        o.setTargetPath("/inventory/managedObjects");

        run(o);

        assertTrue(context.getRequests().isEmpty());
        assertTrue(context.hasError());
        assertTrue(context.getErrors().get(0).getMessage().contains("must start with /service/"),
                context.getErrors().get(0).getMessage());
    }

    @Test
    void customRouteWithoutTargetPathIsRejected() throws Exception {
        run(obj(CumulocityType.CUSTOM, map("k", "v")));

        assertTrue(context.getRequests().isEmpty());
        assertTrue(context.hasError());
    }

    // ---- inventory filter -------------------------------------------------------------------

    @Test
    void inventoryFilterMismatchIgnoresFurtherProcessing() throws Exception {
        mapping.setFilterInventory("has(x)");
        when(filterEvaluator.evaluate(TENANT, "has(x)", "4711", false)).thenReturn(false);

        run(obj(CumulocityType.EVENT, map("type", "x")));

        assertTrue(context.isIgnoreFurtherProcessing());
    }

    @Test
    void inventoryFilterMatchKeepsTheRequests() throws Exception {
        mapping.setFilterInventory("has(x)");
        when(filterEvaluator.evaluate(TENANT, "has(x)", "4711", false)).thenReturn(true);

        run(obj(CumulocityType.EVENT, map("type", "x")));

        assertFalse(context.isIgnoreFurtherProcessing());
        assertEquals(1, context.getRequests().size());
    }

    // ---- error accounting -------------------------------------------------------------------

    @Test
    void failureIsRecordedAndCountedOnMappingStatusForRealRuns() throws Exception {
        when(c8yAgent.resolveExternalId2GlobalId(eq(TENANT), any(ID.class), anyBoolean()))
                .thenThrow(new IllegalStateException("inventory down"));

        run(obj(CumulocityType.EVENT, map("type", "x")));

        assertTrue(context.hasError());
        assertTrue(context.getErrors().get(0).getMessage().contains("Failed to process CumulocityObject"));
        assertEquals(1, mappingStatus.getErrors());
        verify(mappingService).increaseAndHandleFailureCount(TENANT, mapping, mappingStatus);
    }

    @Test
    void failureInADryRunIsRecordedButNotCounted() throws Exception {
        context.setTesting(true);
        when(c8yAgent.resolveExternalId2GlobalId(eq(TENANT), any(ID.class), anyBoolean()))
                .thenThrow(new IllegalStateException("x"));

        run(obj(CumulocityType.EVENT, map("type", "x")));

        assertTrue(context.hasError());
        assertEquals(0, mappingStatus.getErrors());
        verify(mappingService, never()).increaseAndHandleFailureCount(anyString(), any(), any());
    }

    @Test
    void liveTestPrefixesExternalIdAndRefusesRealCumulocityIds() throws Exception {
        context.setTestExternalIdPrefix(ProcessingContext.TEST_EXTERNAL_ID_PREFIX);
        CumulocityObject o = obj(CumulocityType.EVENT, map("type", "x"));
        o.setSourceId("4711");

        run(o);

        assertTrue(context.getErrors().get(0).getMessage().contains(ProcessingContext.LIVE_TEST_C8Y_ID_ERROR));
        assertTrue(context.getRequests().isEmpty());
    }
}
