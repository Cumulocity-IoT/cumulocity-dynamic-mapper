/*
 * Copyright (c) 2022-2026 Cumulocity GmbH.
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package dynamic.mapper.processor.inbound.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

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
import com.fasterxml.jackson.databind.ObjectMapper;

import dynamic.mapper.configuration.ServiceConfiguration;
import dynamic.mapper.core.C8YAgent;
import dynamic.mapper.mapping.MappingService;
import dynamic.mapper.processor.CommonProcessor;
import dynamic.mapper.mapping.resolver.InventoryFilterEvaluator;
import dynamic.mapper.model.API;
import dynamic.mapper.model.Direction;
import dynamic.mapper.model.DynamicMapperRequest;
import dynamic.mapper.model.Mapping;
import dynamic.mapper.model.MappingType;
import dynamic.mapper.model.Qos;
import dynamic.mapper.model.TransformationType;
import dynamic.mapper.model.status.MappingStatus;
import dynamic.mapper.processor.model.CumulocityObject;
import dynamic.mapper.processor.model.CumulocityType;
import dynamic.mapper.processor.model.ExternalId;
import dynamic.mapper.processor.model.MappingAction;
import dynamic.mapper.processor.runtime.ProcessingContext;

/**
 * The inbound extension-result step: turns the {@code CumulocityObject[]} returned by a Java
 * extension into requests (device resolution, implicit device creation, context data, ordering),
 * and its skip / warning / error paths. Uses a real {@link ObjectMapper}.
 */
class ExtensibleResultInboundProcessorTest {

    private static final String TENANT = "tenantA";
    private static final String EXT_TYPE = "c8y_Serial";

    private MappingService mappingService;
    private C8YAgent c8yAgent;
    private InventoryFilterEvaluator filterEvaluator;
    private ExtensibleResultInboundProcessor processor;
    private Mapping mapping;
    private MappingStatus mappingStatus;
    private ProcessingContext<Object> context;

    @BeforeEach
    void setUp() throws Exception {
        mappingService = mock(MappingService.class);
        c8yAgent = mock(C8YAgent.class);
        filterEvaluator = mock(InventoryFilterEvaluator.class);
        processor = new ExtensibleResultInboundProcessor(mappingService, c8yAgent, new ObjectMapper());
        // CommonProcessor's own @Autowired fields (it keeps a private copy of the C8YAgent)
        ReflectionTestUtils.setField(processor, CommonProcessor.class, "inventoryFilterEvaluator", filterEvaluator,
                InventoryFilterEvaluator.class);
        ReflectionTestUtils.setField(processor, CommonProcessor.class, "c8yAgent", c8yAgent, C8YAgent.class);

        mapping = Mapping.builder()
                .id("m1").identifier("map-1").name("Mapping 1")
                .mappingType(MappingType.JSON)
                .transformationType(TransformationType.SMART_FUNCTION)
                .targetAPI(API.MEASUREMENT).direction(Direction.INBOUND)
                .debug(true).active(true).qos(Qos.AT_MOST_ONCE)
                .useExternalId(true).externalIdType(EXT_TYPE)
                .createNonExistingDevice(false).updateExistingDevice(true)
                .substitutions(new dynamic.mapper.model.Substitution[0])
                .build();
        mappingStatus = new MappingStatus("m1", "Mapping 1", "map-1", Direction.INBOUND, "t/#", "out",
                0L, 0L, 0L, null);
        when(mappingService.getMappingStatus(TENANT, mapping)).thenReturn(mappingStatus);

        context = ProcessingContext.<Object>builder()
                .tenant(TENANT).mapping(mapping)
                .serviceConfiguration(mock(ServiceConfiguration.class))
                .payload(new HashMap<String, Object>())
                .topic("t/a").clientId("client").build();
    }

    private void resolvesDevice(String externalId, String c8yId) throws Exception {
        ManagedObjectRepresentation mo = new ManagedObjectRepresentation();
        mo.setId(new GId(c8yId));
        ExternalIDRepresentation rep = new ExternalIDRepresentation();
        rep.setManagedObject(mo);
        when(c8yAgent.resolveExternalId2GlobalId(eq(TENANT), eq(new ID(EXT_TYPE, externalId)), any()))
                .thenReturn(rep);
    }

    private static CumulocityObject measurement(String externalId) {
        CumulocityObject o = new CumulocityObject();
        o.setCumulocityType(CumulocityType.MEASUREMENT);
        o.setAction(MappingAction.CREATE);
        Map<String, Object> payload = new HashMap<>();
        payload.put("type", "temp");
        o.setPayload(payload);
        if (externalId != null) {
            o.setExternalSource(new ArrayList<>(List.of(new ExternalId(externalId, EXT_TYPE))));
        }
        return o;
    }

    private void run(Object extensionResult) throws Exception {
        context.setExtensionResult(extensionResult);
        processor.process(context);
    }

    @Test
    void noExtensionResultSkipsFurtherProcessing() throws Exception {
        run(null);

        assertTrue(context.isIgnoreFurtherProcessing());
        assertTrue(context.getRequests().isEmpty());
        assertFalse(context.hasError());
    }

    @Test
    void resultOfWrongTypeIsSkipped() throws Exception {
        run("not an array");

        assertTrue(context.isIgnoreFurtherProcessing());
        assertTrue(context.getRequests().isEmpty());
    }

    @Test
    void emptyResultIsSkipped() throws Exception {
        run(new CumulocityObject[0]);

        assertTrue(context.isIgnoreFurtherProcessing());
        assertTrue(context.getRequests().isEmpty());
    }

    @Test
    void externalSourceIsResolvedAndWrittenIntoPayloadAsSourceId() throws Exception {
        resolvesDevice("dev-1", "4711");

        run(new CumulocityObject[] { measurement("dev-1") });

        assertFalse(context.isIgnoreFurtherProcessing());
        assertEquals(1, context.getRequests().size());
        DynamicMapperRequest r = context.getRequests().get(0);
        assertEquals(API.MEASUREMENT, r.getApi());
        assertEquals(RequestMethod.POST, r.getMethod());
        assertEquals("4711", r.getSourceId());
        assertEquals("dev-1", r.getExternalId());
        assertEquals(EXT_TYPE, r.getExternalIdType());
        assertEquals(-1, r.getPredecessor());
        Map<?, ?> body = new ObjectMapper().readValue(r.getRequest(), Map.class);
        assertEquals("temp", body.get("type"));
        assertEquals("4711", ((Map<?, ?>) body.get("source")).get("id"));
        assertEquals("4711", context.getSourceId());
        assertEquals("dev-1", context.getExternalId());
        assertEquals(API.MEASUREMENT, context.getApi());
    }

    @Test
    void explicitSourceIdWinsOverExternalSourceLookup() throws Exception {
        CumulocityObject o = measurement("dev-1");
        o.setSourceId("999");

        run(new CumulocityObject[] { o });

        assertEquals("999", context.getRequests().get(0).getSourceId());
        verify(c8yAgent, never()).resolveExternalId2GlobalId(anyString(), any(), any());
    }

    @Test
    void actionDeterminesHttpMethod() throws Exception {
        resolvesDevice("dev-1", "4711");
        CumulocityObject update = measurement("dev-1");
        update.setAction(MappingAction.UPDATE);
        CumulocityObject patch = measurement("dev-1");
        patch.setAction(MappingAction.PATCH);
        CumulocityObject delete = measurement("dev-1");
        delete.setAction(MappingAction.DELETE);

        run(new CumulocityObject[] { update, patch, delete });

        assertEquals(List.of(RequestMethod.PUT, RequestMethod.PATCH, RequestMethod.DELETE),
                context.getRequests().stream().map(DynamicMapperRequest::getMethod).toList());
    }

    @Test
    void unresolvableDeviceWithoutCreationAddsWarningAndNoRequest() throws Exception {
        when(c8yAgent.resolveExternalId2GlobalId(eq(TENANT), any(ID.class), any())).thenReturn(null);

        run(new CumulocityObject[] { measurement("unknown") });

        assertTrue(context.getRequests().isEmpty());
        assertTrue(context.isIgnoreFurtherProcessing());
        assertEquals(1, context.getWarnings().size());
        assertTrue(context.getWarnings().get(0).contains("'unknown'"), context.getWarnings().get(0));
        assertTrue(context.getWarnings().get(0).contains("createNonExistingDevice"));
    }

    @Test
    void unresolvableDeviceWithCreationEnabledCreatesImplicitDeviceThenSendsMeasurement() throws Exception {
        mapping.setCreateNonExistingDevice(true);
        when(c8yAgent.resolveExternalId2GlobalId(eq(TENANT), any(ID.class), any())).thenReturn(null);
        ManagedObjectRepresentation created = new ManagedObjectRepresentation();
        created.setId(new GId("5555"));
        when(c8yAgent.upsertDevice(eq(TENANT), eq(new ID(EXT_TYPE, "new-dev")), eq(context), anyInt()))
                .thenReturn(created);
        CumulocityObject o = measurement("new-dev");
        Map<String, Object> contextData = new HashMap<>();
        contextData.put("deviceName", "My Device");
        contextData.put("deviceType", "my_type");
        contextData.put("deviceGroups", List.of("groupA"));
        o.setContextData(contextData);

        run(new CumulocityObject[] { o });

        assertEquals(2, context.getRequests().size());
        DynamicMapperRequest deviceRequest = context.getRequests().get(0);
        assertEquals(API.INVENTORY, deviceRequest.getApi());
        Map<?, ?> deviceBody = new ObjectMapper().readValue(deviceRequest.getRequest(), Map.class);
        assertEquals("My Device", deviceBody.get("name"));
        assertEquals("my_type", deviceBody.get("type"));
        DynamicMapperRequest measurementRequest = context.getRequests().get(1);
        assertEquals(API.MEASUREMENT, measurementRequest.getApi());
        assertEquals("5555", measurementRequest.getSourceId());
        assertEquals("new-dev", measurementRequest.getExternalId());
        verify(c8yAgent).assignDeviceToGroups(TENANT, "5555", List.of("groupA"), false);
        assertEquals("My Device", context.getDeviceName());
    }

    @Test
    void objectWithoutExternalSourceOrSourceIdIsSkippedWithAWarning() throws Exception {
        run(new CumulocityObject[] { measurement(null) });

        // No device can be resolved. The mapping's generic device identifier is the substitution path token
        // "_IDENTITY_.externalId" (JSONata pipeline only); it must never be used as a device id.
        assertTrue(context.getRequests().isEmpty(), "got: " + context.getRequests());
        assertEquals(1, context.getWarnings().size());
        assertTrue(context.getWarnings().get(0).contains("no externalSource provided"), context.getWarnings().get(0));
        assertTrue(context.getWarnings().get(0).contains(mapping.getIdentifier()), context.getWarnings().get(0));
    }

    @Test
    void objectWithoutCumulocityTypeAddsWarning() throws Exception {
        CumulocityObject o = measurement("dev-1");
        o.setCumulocityType(null);

        run(new CumulocityObject[] { o });

        assertTrue(context.getRequests().isEmpty());
        assertTrue(context.getWarnings().get(0).contains("missing cumulocityType"), context.getWarnings().get(0));
    }

    private static CumulocityObject customRoute(String targetPath, MappingAction action) {
        CumulocityObject o = measurement(null);
        o.setCumulocityType(CumulocityType.CUSTOM);
        o.setTargetPath(targetPath);
        o.setAction(action);
        return o;
    }

    @Test
    void customCumulocityTypeCallsTheServicePathWithoutDeviceResolution() throws Exception {
        run(new CumulocityObject[] { customRoute("/service/my-ms/ingest", MappingAction.UPDATE) });

        assertEquals(1, context.getRequests().size());
        var r = context.getRequests().get(0);
        assertEquals(API.CUSTOM, r.getApi());
        assertEquals("/service/my-ms/ingest", r.getPathCumulocity());
        assertEquals(org.springframework.web.bind.annotation.RequestMethod.PUT, r.getMethod());
        assertEquals("{\"type\":\"temp\"}", r.getRequest());
        verify(c8yAgent, never()).resolveExternalId2GlobalId(anyString(), any(), any());
    }

    @Test
    void customCumulocityTypeIgnoresExternalSource() throws Exception {
        CumulocityObject o = customRoute("/service/my-ms/ingest", MappingAction.CREATE);
        o.setExternalSource(new ArrayList<>(List.of(new ExternalId("unknown-device", EXT_TYPE))));

        run(new CumulocityObject[] { o });

        assertEquals(1, context.getRequests().size());
        assertFalse(context.hasError());
        verify(c8yAgent, never()).resolveExternalId2GlobalId(anyString(), any(), any());
    }

    @Test
    void customCumulocityTypeOutsideTheServicePrefixIsRejected() throws Exception {
        run(new CumulocityObject[] { customRoute("/inventory/managedObjects", MappingAction.CREATE) });

        assertTrue(context.getRequests().isEmpty());
        assertTrue(context.hasError());
        assertTrue(context.getErrors().get(0).getMessage().contains("must start with /service/"),
                context.getErrors().get(0).getMessage());
    }

    @Test
    void customCumulocityTypeWithoutTargetPathIsRejected() throws Exception {
        run(new CumulocityObject[] { customRoute(null, MappingAction.CREATE) });

        assertTrue(context.getRequests().isEmpty());
        assertTrue(context.hasError());
    }

    @Test
    void aMeasurementAndACustomRouteCanBeReturnedTogether() throws Exception {
        resolvesDevice("dev-1", "4711");

        run(new CumulocityObject[] { measurement("dev-1"), customRoute("/service/my-ms/ingest", MappingAction.CREATE) });

        assertEquals(List.of(API.MEASUREMENT, API.CUSTOM),
                context.getRequests().stream().map(dynamic.mapper.model.DynamicMapperRequest::getApi).toList());
    }

    @Test
    void objectsCarryingDeviceCreationContextDataAreProcessedFirst() throws Exception {
        resolvesDevice("dev-1", "4711");
        CumulocityObject plainEvent = measurement("dev-1");
        plainEvent.setCumulocityType(CumulocityType.EVENT);
        CumulocityObject withName = measurement("dev-1");
        withName.setContextData(new HashMap<>(Map.of("deviceName", "N")));

        run(new CumulocityObject[] { plainEvent, withName });

        assertEquals(List.of(API.MEASUREMENT, API.EVENT),
                context.getRequests().stream().map(DynamicMapperRequest::getApi).toList());
    }

    @Test
    void contextDataIsAppliedToProcessingContext() throws Exception {
        resolvesDevice("dev-1", "4711");
        CumulocityObject o = measurement("dev-1");
        Map<String, Object> cd = new HashMap<>();
        cd.put("deviceType", "t1");
        cd.put("processingMode", "TRANSIENT");
        cd.put("attachmentName", "a.txt");
        cd.put("attachmentType", "text/plain");
        cd.put("attachmentData", "QUJD");
        cd.put("deviceFragments", Map.of("frag", Map.of("k", "v")));
        o.setContextData(cd);

        run(new CumulocityObject[] { o });

        assertEquals("t1", context.getDeviceType());
        assertEquals(com.cumulocity.sdk.client.ProcessingMode.TRANSIENT, context.getProcessingMode());
        assertEquals("a.txt", context.getBinaryInfo().getName());
        assertEquals("text/plain", context.getBinaryInfo().getType());
        assertEquals("QUJD", context.getBinaryInfo().getData());
        assertEquals(Map.of("frag", Map.of("k", "v")), context.getDeviceFragments());
    }

    @Test
    void nonMapPayloadIsConvertedToMap() throws Exception {
        resolvesDevice("dev-1", "4711");
        CumulocityObject o = measurement("dev-1");
        o.setPayload(new SimplePayload("temp", 7));

        run(new CumulocityObject[] { o });

        Map<?, ?> body = new ObjectMapper().readValue(context.getRequests().get(0).getRequest(), Map.class);
        assertEquals("temp", body.get("type"));
        assertEquals(7, body.get("value"));
    }

    @Test
    void liveTestRefusesExplicitCumulocityIdAndRecordsError() throws Exception {
        context.setTestExternalIdPrefix(ProcessingContext.TEST_EXTERNAL_ID_PREFIX);
        CumulocityObject o = measurement("dev-1");
        o.setSourceId("4711");
        context.setTesting(true);

        run(new CumulocityObject[] { o });

        assertTrue(context.hasError());
        assertTrue(context.getErrors().get(0).getMessage().contains(ProcessingContext.LIVE_TEST_C8Y_ID_ERROR),
                context.getErrors().get(0).getMessage());
        assertTrue(context.getRequests().isEmpty());
    }

    @Test
    void failureWhileResolvingIsRecordedAsErrorAndCountedOnMappingStatus() throws Exception {
        when(c8yAgent.resolveExternalId2GlobalId(eq(TENANT), any(ID.class), anyBoolean()))
                .thenThrow(new IllegalStateException("inventory down"));

        run(new CumulocityObject[] { measurement("dev-1") });

        assertTrue(context.hasError());
        assertTrue(context.getErrors().get(0).getMessage().contains("Failed to process CumulocityObject"),
                context.getErrors().get(0).getMessage());
        assertEquals(1, mappingStatus.getErrors());
        verify(mappingService).increaseAndHandleFailureCount(TENANT, mapping, mappingStatus);
        assertTrue(context.getRequests().isEmpty());
    }

    @Test
    void errorsInTestRunsAreNotCountedOnMappingStatus() throws Exception {
        context.setTesting(true);
        when(c8yAgent.resolveExternalId2GlobalId(eq(TENANT), any(ID.class), anyBoolean()))
                .thenThrow(new IllegalStateException("x"));

        run(new CumulocityObject[] { measurement("dev-1") });

        assertTrue(context.hasError());
        assertEquals(0, mappingStatus.getErrors());
        verify(mappingService, never()).increaseAndHandleFailureCount(anyString(), any(), any());
    }

    @Test
    void inventoryFilterThatRejectsTheDeviceDropsTheMessage() throws Exception {
        resolvesDevice("dev-1", "4711");
        mapping.setFilterInventory("has(type)");
        when(filterEvaluator.evaluate(TENANT, "has(type)", "4711", false)).thenReturn(false);

        run(new CumulocityObject[] { measurement("dev-1") });

        assertTrue(context.isIgnoreFurtherProcessing());
    }

    @Test
    void inventoryFilterThatAcceptsTheDeviceKeepsTheMessage() throws Exception {
        resolvesDevice("dev-1", "4711");
        mapping.setFilterInventory("has(type)");
        when(filterEvaluator.evaluate(TENANT, "has(type)", "4711", false)).thenReturn(true);

        run(new CumulocityObject[] { measurement("dev-1") });

        assertFalse(context.isIgnoreFurtherProcessing());
        assertEquals(1, context.getRequests().size());
        assertNull(context.getErrors().stream().findFirst().orElse(null));
    }

    public record SimplePayload(String type, int value) {
    }
}
