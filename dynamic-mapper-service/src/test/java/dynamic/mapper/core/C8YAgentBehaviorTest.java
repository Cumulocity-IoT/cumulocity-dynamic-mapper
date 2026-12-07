/*
 * Copyright (c) 2022-2026 Cumulocity GmbH.
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package dynamic.mapper.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.joda.time.DateTime;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.web.bind.annotation.RequestMethod;

import com.cumulocity.microservice.api.CumulocityClientProperties;
import com.cumulocity.microservice.context.ContextService;
import com.cumulocity.microservice.context.credentials.MicroserviceCredentials;
import com.cumulocity.microservice.subscription.service.MicroserviceSubscriptionsService;
import com.cumulocity.model.ID;
import com.cumulocity.model.idtype.GId;
import com.cumulocity.model.measurement.MeasurementValue;
import com.cumulocity.model.operation.OperationStatus;
import com.cumulocity.rest.representation.alarm.AlarmRepresentation;
import com.cumulocity.rest.representation.event.EventRepresentation;
import com.cumulocity.rest.representation.identity.ExternalIDRepresentation;
import com.cumulocity.rest.representation.inventory.ManagedObjectRepresentation;
import com.cumulocity.rest.representation.measurement.MeasurementRepresentation;
import com.cumulocity.rest.representation.operation.OperationRepresentation;
import com.cumulocity.rest.representation.user.UserRepresentation;
import com.cumulocity.sdk.client.SDKException;
import com.cumulocity.sdk.client.alarm.AlarmApi;
import com.cumulocity.sdk.client.buffering.Future;
import com.cumulocity.sdk.client.devicecontrol.DeviceControlApi;
import com.cumulocity.sdk.client.event.EventApi;
import com.cumulocity.sdk.client.measurement.MeasurementApi;
import com.cumulocity.sdk.client.user.UserApi;
import com.fasterxml.jackson.databind.ObjectMapper;

import dynamic.mapper.configuration.ServiceConfiguration;
import dynamic.mapper.core.cache.InboundExternalIdCache;
import dynamic.mapper.core.cache.InventoryCache;
import dynamic.mapper.core.cache.OutboundExternalIdCache;
import dynamic.mapper.core.cache.OutboundIdKey;
import dynamic.mapper.core.facade.IdentityFacade;
import dynamic.mapper.core.facade.InventoryFacade;
import dynamic.mapper.model.API;
import dynamic.mapper.model.DynamicMapperRequest;
import dynamic.mapper.model.MapperServiceRepresentation;
import dynamic.mapper.model.Mapping;
import dynamic.mapper.model.status.LoggingEventType;
import dynamic.mapper.processor.ProcessingException;
import dynamic.mapper.processor.runtime.ProcessingContext;
import dynamic.mapper.processor.runtime.ProcessingResultWrapper;

/**
 * Behaviour of {@link C8YAgent} against mocked platform APIs: identity resolution and its caches, device
 * upsert (legacy, atomic and raced external-ID binding, Live Test guards), MEAO delivery errors, logging events
 * and the small helpers around them.
 */
@ExtendWith(MockitoExtension.class)
class C8YAgentBehaviorTest {

    private static final String TENANT = "t1";

    @Mock private EventApi eventApi;
    @Mock private InventoryFacade inventoryApi;
    @Mock private IdentityFacade identityApi;
    @Mock private MeasurementApi measurementApi;
    @Mock private AlarmApi alarmApi;
    @Mock private UserApi userApi;
    @Mock private DeviceControlApi deviceControlApi;
    @Mock private ProcessingModeService processingModeService;
    @Mock private MicroserviceSubscriptionsService subscriptionsService;
    @Mock private ContextService<MicroserviceCredentials> contextService;
    @Mock private IMapperConfiguration mapperConfiguration;
    @Mock private ExtensionInboundRegistry extensionInboundRegistry;
    @Mock private CumulocityClientProperties clientProperties;
    @Mock private TenantRegistry tenantRegistry;
    @Mock private DeviceToClientRegistry deviceToClientRegistry;
    @Mock private ExtensionManager extensionManager;
    @Mock private CacheManager cacheManager;
    @Mock private CertificateService certificateService;
    @Mock private BinaryAttachmentService binaryAttachmentService;
    @Mock private DeviceBootstrapService deviceBootstrapService;
    @Mock private InventoryCacheEnrichmentService inventoryCacheEnrichmentService;

    private final ObjectMapper om = new ObjectMapper();
    private final ServiceConfiguration config = new ServiceConfiguration();
    private InboundExternalIdCache inboundCache;
    private OutboundExternalIdCache outboundCache;
    private C8YAgent agent;

    @BeforeEach
    void setUp() throws Exception {
        agent = new C8YAgent(eventApi, inventoryApi, identityApi, measurementApi, alarmApi, userApi,
                deviceControlApi, processingModeService, subscriptionsService, contextService, mapperConfiguration,
                extensionInboundRegistry, clientProperties, om, tenantRegistry, deviceToClientRegistry,
                extensionManager, cacheManager, certificateService, binaryAttachmentService, deviceBootstrapService,
                inventoryCacheEnrichmentService, "9.9.9", 3);
        inboundCache = new InboundExternalIdCache(10, TENANT);
        outboundCache = new OutboundExternalIdCache(10, TENANT);
        lenient().when(cacheManager.getInboundExternalIdCache(TENANT)).thenReturn(inboundCache);
        lenient().when(cacheManager.getOutboundExternalIdCache(TENANT)).thenReturn(outboundCache);
        lenient().when(tenantRegistry.getServiceConfiguration(TENANT)).thenReturn(config);
        lenient().when(subscriptionsService.callForTenant(eq(TENANT), any(Callable.class))).thenAnswer(inv -> {
            Callable<?> c = inv.getArgument(1);
            return c.call();
        });
        lenient().doAnswer(inv -> {
            Runnable r = inv.getArgument(1);
            r.run();
            return null;
        }).when(subscriptionsService).runForTenant(eq(TENANT), any(Runnable.class));
        lenient().when(contextService.getContext())
                .thenReturn(new MicroserviceCredentials(TENANT, "u", "p", null, null, null, "appkey"));
        lenient().when(contextService.callWithinContext(any(), any(Callable.class))).thenAnswer(inv -> {
            Callable<?> c = inv.getArgument(1);
            return c.call();
        });
        lenient().doAnswer(inv -> {
            Runnable r = inv.getArgument(1);
            r.run();
            return null;
        }).when(contextService).runWithinContext(any(), any(Runnable.class));
    }

    @AfterEach
    void tearDown() throws Exception {
        inboundCache.close();
        outboundCache.close();
        Thread.interrupted(); // never leak an interrupt flag set by a test into the next one
    }

    private ManagedObjectRepresentation mo(String id) {
        ManagedObjectRepresentation m = new ManagedObjectRepresentation();
        m.setId(new GId(id));
        return m;
    }

    private ExternalIDRepresentation extId(String moId) {
        ExternalIDRepresentation e = new ExternalIDRepresentation();
        e.setManagedObject(mo(moId));
        return e;
    }

    // ---- identity resolution ----

    @Test
    void resolveExternalId_defaultsTypeAndCachesTheLookup() {
        ID id = new ID();
        id.setType(null);
        id.setValue("dev-1");
        when(identityApi.resolveExternalId2GlobalId(eq(id), eq(false), any())).thenReturn(extId("1"));

        ExternalIDRepresentation first = agent.resolveExternalId2GlobalId(TENANT, id, false);
        ExternalIDRepresentation second = agent.resolveExternalId2GlobalId(TENANT, id, false);

        assertEquals("c8y_Serial", id.getType());
        assertSame(first, second);
        verify(identityApi, org.mockito.Mockito.times(1)).resolveExternalId2GlobalId(any(), any(), any());
    }

    @Test
    void resolveExternalId_inTestMode_bypassesTheProductionCacheAndDoesNotPopulateIt() {
        ID id = new ID("c8y_Serial", "dev-2");
        inboundCache.putIdForExternalId(id, extId("REAL"));
        when(identityApi.resolveExternalId2GlobalId(eq(id), eq(true), any())).thenReturn(extId("MOCK"));

        ExternalIDRepresentation result = agent.resolveExternalId2GlobalId(TENANT, id, true);

        assertEquals("MOCK", result.getManagedObject().getId().getValue());
        assertEquals("REAL", inboundCache.getIdByExternalId(id).getManagedObject().getId().getValue());
    }

    @Test
    void resolveExternalId_notFoundOrFailing_yieldsNullAndCachesNothing() {
        ID missing = new ID("c8y_Serial", "missing");
        ID broken = new ID("c8y_Serial", "broken");
        when(identityApi.resolveExternalId2GlobalId(eq(missing), any(), any())).thenThrow(new SDKException(404, "nf"));
        when(identityApi.resolveExternalId2GlobalId(eq(broken), any(), any())).thenThrow(new SDKException(500, "err"));

        assertNull(agent.resolveExternalId2GlobalId(TENANT, missing, false));
        assertNull(agent.resolveExternalId2GlobalId(TENANT, broken, false));
        assertNull(inboundCache.getIdByExternalId(missing));
        assertNull(inboundCache.getIdByExternalId(broken));
    }

    @Test
    void resolveGlobalId_cachesPerSourceAndTypeAndSkipsTheCacheInTestMode() {
        GId gid = new GId("55");
        when(identityApi.resolveGlobalId2ExternalId(eq(gid), eq("c8y_Serial"), eq(false), any()))
                .thenReturn(extId("55"));

        ExternalIDRepresentation first = agent.resolveGlobalId2ExternalId(TENANT, gid, null, false);
        ExternalIDRepresentation second = agent.resolveGlobalId2ExternalId(TENANT, gid, "c8y_Serial", false);

        assertSame(first, second);
        verify(identityApi, org.mockito.Mockito.times(1)).resolveGlobalId2ExternalId(any(), any(), any(), any());
        assertSame(first, outboundCache.getExternalIdForSource(new OutboundIdKey("55", "c8y_Serial")));

        when(identityApi.resolveGlobalId2ExternalId(eq(gid), eq("other"), eq(true), any())).thenReturn(extId("m"));
        agent.resolveGlobalId2ExternalId(TENANT, gid, "other", true);
        assertNull(outboundCache.getExternalIdForSource(new OutboundIdKey("55", "other")));
    }

    @Test
    void resolveGlobalId_sdkFailure_yieldsNull() {
        GId gid = new GId("56");
        when(identityApi.resolveGlobalId2ExternalId(eq(gid), anyString(), any(), any()))
                .thenThrow(new SDKException(404, "nf"));

        assertNull(agent.resolveGlobalId2ExternalId(TENANT, gid, "t", false));
    }

    // ---- measurement / alarm / logging event ----

    @Test
    void createMeasurement_setsFieldsAndTakesTheCreatedId() throws Exception {
        MeasurementRepresentation created = new MeasurementRepresentation();
        created.setId(new GId("m-1"));
        when(measurementApi.create(any())).thenReturn(created);
        MeasurementValue mv = new MeasurementValue();
        java.util.HashMap<String, MeasurementValue> values = new java.util.HashMap<>();
        values.put("T", mv);
        DateTime time = DateTime.now();

        MeasurementRepresentation result = agent.createMeasurement("c8y_Temp", "type1", mo("7"), time, values, TENANT);

        assertEquals("type1", result.getType());
        assertEquals(new GId("m-1"), result.getId());
        assertEquals(time, result.getDateTime());
        assertEquals(new GId("7"), ((ManagedObjectRepresentation) result.getSource()).getId());
        assertEquals(3, agent.getC8ySemaphore().availablePermits());
    }

    @Test
    void createMeasurement_sdkFailure_isSwallowedAndPermitReleased() throws Exception {
        when(measurementApi.create(any())).thenThrow(new SDKException(500, "x"));

        MeasurementRepresentation result = agent.createMeasurement("n", "t", mo("7"), DateTime.now(),
                new java.util.HashMap<>(), TENANT);

        assertNull(result.getId());
        assertEquals(3, agent.getC8ySemaphore().availablePermits());
    }

    @Test
    void createMeasurement_interrupted_doesNotSendAndKeepsTheInterruptFlag() throws Exception {
        Thread.currentThread().interrupt();

        agent.createMeasurement("n", "t", mo("7"), DateTime.now(), new java.util.HashMap<>(), TENANT);

        assertTrue(Thread.currentThread().isInterrupted());
        verify(measurementApi, never()).create(any());
        assertEquals(3, agent.getC8ySemaphore().availablePermits());
    }

    @Test
    void createAlarm_buildsAnActiveAlarmWithTheGivenSeverityAndText() throws Exception {
        when(alarmApi.create(any())).thenAnswer(inv -> inv.getArgument(0));
        DateTime time = DateTime.now();

        AlarmRepresentation alarm = agent.createAlarm("MAJOR", "boom", "my_type", time, mo("9"), TENANT);

        assertEquals("MAJOR", alarm.getSeverity());
        assertEquals("boom", alarm.getText());
        assertEquals("my_type", alarm.getType());
        assertEquals("ACTIVE", alarm.getStatus());
        assertEquals(time, alarm.getDateTime());
        assertEquals(3, agent.getC8ySemaphore().availablePermits());
    }

    @Test
    void createAlarm_interrupted_returnsTheUnsentAlarm() throws Exception {
        Thread.currentThread().interrupt();

        AlarmRepresentation alarm = agent.createAlarm("MINOR", "t", "ty", DateTime.now(), mo("9"), TENANT);

        assertNull(alarm.getId());
        verify(alarmApi, never()).create(any());
    }

    @Test
    void createLoggingEvent_carriesSourceComponentPropertiesAndSeverityOverride() throws Exception {
        MapperServiceRepresentation svc = new MapperServiceRepresentation();
        svc.setId("svc-1");
        when(mapperConfiguration.getMapperServiceRepresentation(TENANT)).thenReturn(svc);
        CountDownLatch resultRead = new CountDownLatch(1);
        Future future = org.mockito.Mockito.mock(Future.class);
        when(future.get()).thenAnswer(inv -> {
            resultRead.countDown();
            return null;
        });
        when(eventApi.createAsync(any())).thenReturn(future);
        DateTime time = DateTime.now();

        agent.createLoggingEvent("hello", LoggingEventType.MAPPING_CREATED_EVENT_TYPE, "ERROR", time, TENANT,
                Map.of("k", "v"));

        assertTrue(resultRead.await(5, TimeUnit.SECONDS), "the async result must be checked so failures are logged");
        ArgumentCaptor<EventRepresentation> cap = ArgumentCaptor.forClass(EventRepresentation.class);
        verify(eventApi).createAsync(cap.capture());
        EventRepresentation ev = cap.getValue();
        assertEquals("hello", ev.getText());
        assertEquals(LoggingEventType.MAPPING_CREATED_EVENT_TYPE.type, ev.getType());
        assertEquals(time, ev.getDateTime());
        assertEquals(new GId("svc-1"), ev.getSource().getId());
        assertEquals(Map.of("k", "v"), ev.getProperty(LoggingEventType.MAPPING_CREATED_EVENT_TYPE.getComponent()));
        @SuppressWarnings("unchecked")
        Map<String, String> meta = (Map<String, String>) ev.getProperty("d11r_metadata");
        assertEquals("ERROR", meta.get("severity"));
        assertEquals(LoggingEventType.MAPPING_CREATED_EVENT_TYPE.getComponent(), meta.get("component"));
        assertEquals(3, agent.getC8ySemaphore().availablePermits());
    }

    @Test
    void createLoggingEvent_withoutOverrideOrProperties_usesTheTypeDefaultSeverity() throws Exception {
        MapperServiceRepresentation svc = new MapperServiceRepresentation();
        svc.setId("svc-1");
        when(mapperConfiguration.getMapperServiceRepresentation(TENANT)).thenReturn(svc);
        CountDownLatch resultRead = new CountDownLatch(1);
        Future future = org.mockito.Mockito.mock(Future.class);
        when(future.get()).thenAnswer(inv -> {
            resultRead.countDown();
            throw new SDKException(500, "async failure is only logged");
        });
        when(eventApi.createAsync(any())).thenReturn(future);

        agent.onLoggingEventRequest(new LoggingEventRequest("m", LoggingEventType.MAPPING_DELETED_EVENT_TYPE,
                DateTime.now(), TENANT, null));

        assertTrue(resultRead.await(5, TimeUnit.SECONDS));
        ArgumentCaptor<EventRepresentation> cap = ArgumentCaptor.forClass(EventRepresentation.class);
        verify(eventApi).createAsync(cap.capture());
        @SuppressWarnings("unchecked")
        Map<String, String> meta = (Map<String, String>) cap.getValue().getProperty("d11r_metadata");
        assertEquals(LoggingEventType.MAPPING_DELETED_EVENT_TYPE.getSeverity(), meta.get("severity"));
        assertNull(cap.getValue().getProperty(LoggingEventType.MAPPING_DELETED_EVENT_TYPE.getComponent()));
    }

    // ---- createMEAO ----

    private ProcessingContext<Object> meaoContext(API api, String payload, String externalId) {
        Mapping mapping = Mapping.builder().id("m").identifier("i").name("n").eventWithAttachment(false).build();
        ProcessingContext<Object> ctx = ProcessingContext.<Object>builder().tenant(TENANT).mapping(mapping)
                .serviceConfiguration(config).build();
        DynamicMapperRequest r = DynamicMapperRequest.builder().predecessor(-1).method(RequestMethod.POST).api(api)
                .request(payload).externalId(externalId).externalIdType(externalId == null ? null : "c8y_Serial")
                .build();
        ctx.setRequests(new ArrayList<>(List.of(r)));
        return ctx;
    }

    @Test
    void createMEAO_event_postsAndReturnsTheCreatedEvent() throws Exception {
        EventRepresentation created = new EventRepresentation();
        created.setId(new GId("ev-1"));
        when(eventApi.create(any())).thenReturn(created);

        var result = agent.createMEAO(meaoContext(API.EVENT, "{\"type\":\"t\",\"text\":\"x\"}", null), 0);

        assertSame(created, result);
        ArgumentCaptor<EventRepresentation> cap = ArgumentCaptor.forClass(EventRepresentation.class);
        verify(eventApi).create(cap.capture());
        assertEquals("x", cap.getValue().getText());
        verify(binaryAttachmentService, never()).uploadEventAttachment(any(), anyString(), anyBoolean(), any());
    }

    @Test
    void createMEAO_eventWithAttachment_uploadsTheBinaryToTheCreatedEvent() throws Exception {
        EventRepresentation created = new EventRepresentation();
        created.setId(new GId("ev-2"));
        when(eventApi.create(any())).thenReturn(created);
        ProcessingContext<Object> ctx = meaoContext(API.EVENT, "{\"type\":\"t\"}", null);
        ctx.getMapping().setEventWithAttachment(true);

        agent.createMEAO(ctx, 0);

        verify(binaryAttachmentService).uploadEventAttachment(eq(ctx.getBinaryInfo()), eq("ev-2"), eq(false), any());
    }

    @Test
    void createMEAO_alarmAndMeasurement_goToTheirApis() throws Exception {
        AlarmRepresentation alarm = new AlarmRepresentation();
        alarm.setId(new GId("a-1"));
        when(alarmApi.create(any())).thenReturn(alarm);
        var measurements = new com.cumulocity.rest.representation.measurement.MeasurementCollectionRepresentation();
        when(measurementApi.createBulk(any())).thenReturn(measurements);
        assertSame(alarm, agent.createMEAO(meaoContext(API.ALARM,
                "{\"type\":\"t\",\"text\":\"x\",\"severity\":\"MAJOR\",\"status\":\"ACTIVE\"}", null), 0));
        assertSame(measurements, agent.createMEAO(meaoContext(API.MEASUREMENT, "{\"type\":\"t\"}", null), 0));
    }

    @Test
    void createMEAO_cancelledBeforeTheCall_throwsWithoutTouchingThePlatform() throws Exception {
        ProcessingContext<Object> ctx = meaoContext(API.EVENT, "{}", null);
        ProcessingResultWrapper<Object> w = ProcessingResultWrapper.<Object>builder().build();
        w.getCancellationRequested().set(true);
        ctx.setProcessingResultWrapper(w);

        ProcessingException e = assertThrows(ProcessingException.class, () -> agent.createMEAO(ctx, 0));

        assertTrue(e.getMessage().contains("cancelled"));
        verify(eventApi, never()).create(any());
    }

    @Test
    void createMEAO_unmappablePayload_failsWithTheApiAndPayloadInTheMessage() throws Exception {
        ProcessingException e = assertThrows(ProcessingException.class,
                () -> agent.createMEAO(meaoContext(API.EVENT, "{not json", null), 0));

        assertTrue(e.getMessage().startsWith("Could not map payload: EVENT/{not json"));
    }

    @Test
    void createMEAO_422ForAnExternalIdRequest_evictsTheStaleDeviceFromTheCache() throws Exception {
        when(eventApi.create(any())).thenThrow(new SDKException(422, "device gone"));

        ProcessingException e = assertThrows(ProcessingException.class,
                () -> agent.createMEAO(meaoContext(API.EVENT, "{\"type\":\"t\"}", "ext-7"), 0));

        assertTrue(e.getMessage().startsWith("Could not send payload to c8y (HTTP 422 - device gone)"));
        verify(cacheManager).removeDeviceFromInboundExternalIdCache(TENANT, new ID("c8y_Serial", "ext-7"));
    }

    @Test
    void createMEAO_otherFailureOr422WithoutExternalId_keepsTheCache() throws Exception {
        when(eventApi.create(any())).thenThrow(new SDKException(422, "x")).thenThrow(new SDKException(500, "y"));

        assertThrows(ProcessingException.class, () -> agent.createMEAO(meaoContext(API.EVENT, "{}", null), 0));
        assertThrows(ProcessingException.class, () -> agent.createMEAO(meaoContext(API.EVENT, "{}", "ext"), 0));

        verify(cacheManager, never()).removeDeviceFromInboundExternalIdCache(any(), any());
    }

    // ---- upsertDevice ----

    private ProcessingContext<Object> upsertContext(String sourceId) {
        ProcessingContext<Object> ctx = meaoContext(API.INVENTORY, "{\"name\":\"Pump\",\"type\":\"pump\"}", "ext-1");
        ctx.getRequests().get(0).setSourceId(sourceId);
        return ctx;
    }

    private ArgumentCaptor<ManagedObjectRepresentation> expectCreate() {
        ArgumentCaptor<ManagedObjectRepresentation> cap = ArgumentCaptor.forClass(ManagedObjectRepresentation.class);
        verify(inventoryApi).create(cap.capture(), eq(false));
        return cap;
    }

    @Test
    void upsertDevice_newDevice_atomicBinding_sendsExternalIdsAndAgentFragments() throws Exception {
        config.setExternalIdBinding(true);
        ProcessingContext<Object> ctx = upsertContext(null);
        ctx.setClientId("cl1");
        when(userApi.getUser(TENANT, "device_cl1")).thenReturn(new UserRepresentation());
        when(inventoryApi.create(any(), eq(false))).thenReturn(mo("100"));

        ManagedObjectRepresentation device = agent.upsertDevice(TENANT, new ID("c8y_Serial", "ext-1"), ctx, 0);

        assertEquals("100", device.getId().getValue());
        ManagedObjectRepresentation sent = expectCreate().getValue();
        assertNull(sent.getId());
        assertEquals("Pump", sent.getName());
        assertEquals("device_cl1", sent.getOwner());
        assertEquals(List.of(Map.of("type", "c8y_Serial", "externalId", "ext-1")), sent.getProperty("externalIds"));
        assertEquals("9.9.9", ((Map<?, ?>) sent.getProperty("c8y_Agent")).get("version"));
        assertTrue(sent.hasProperty("c8y_IsDevice"));
        verify(identityApi, never()).create(any(), any(), any());
    }

    @Test
    void upsertDevice_newDevice_clientUserMissing_leavesOwnerUnset() throws Exception {
        ProcessingContext<Object> ctx = upsertContext(null);
        ctx.setClientId("ghost");
        when(userApi.getUser(TENANT, "device_ghost")).thenThrow(new SDKException(404, "nf"));
        when(inventoryApi.create(any(), eq(false))).thenReturn(mo("100"));

        agent.upsertDevice(TENANT, new ID("c8y_Serial", "ext-1"), ctx, 0);

        assertNull(expectCreate().getValue().getOwner());
    }

    @Test
    void upsertDevice_newDevice_legacyPlatform_createsThenBindsExternalIdSeparately() throws Exception {
        config.setExternalIdBinding(false);
        ProcessingContext<Object> ctx = upsertContext(null);
        when(inventoryApi.create(any(), eq(false))).thenReturn(mo("101"));
        ID identity = new ID("c8y_Serial", "ext-1");

        agent.upsertDevice(TENANT, identity, ctx, 0);

        assertFalse(expectCreate().getValue().hasProperty("externalIds"));
        verify(identityApi).create(any(), eq(identity), eq(false));
    }

    @Test
    void upsertDevice_legacyBindingLosesRace_removesOrphanAndUsesTheWinner() throws Exception {
        config.setExternalIdBinding(false);
        ProcessingContext<Object> ctx = upsertContext(null);
        ID identity = new ID("c8y_Serial", "ext-1");
        when(inventoryApi.create(any(), eq(false))).thenReturn(mo("orphan"));
        when(identityApi.create(any(), eq(identity), eq(false))).thenThrow(new SDKException(409, "dup"));
        when(identityApi.resolveExternalId2GlobalId(eq(identity), eq(false), any())).thenReturn(extId("winner"));

        ManagedObjectRepresentation device = agent.upsertDevice(TENANT, identity, ctx, 0);

        assertEquals("winner", device.getId().getValue());
        verify(inventoryApi).delete(new GId("orphan"), false);
        verify(cacheManager).removeDeviceFromInboundExternalIdCache(TENANT, identity);
        verify(tenantRegistry).removeFromExternalIdCache(TENANT, identity);
    }

    @Test
    void upsertDevice_atomicBindingConflict_withoutAWinner_failsWithTheOriginal409() throws Exception {
        ProcessingContext<Object> ctx = upsertContext(null);
        ID identity = new ID("c8y_Serial", "ext-1");
        when(inventoryApi.create(any(), eq(false))).thenThrow(new SDKException(409, "dup"));
        when(identityApi.resolveExternalId2GlobalId(eq(identity), eq(false), any()))
                .thenThrow(new SDKException(404, "nf"));

        ProcessingException e = assertThrows(ProcessingException.class, () -> agent.upsertDevice(TENANT, identity, ctx, 0));

        assertTrue(e.getMessage().contains("HTTP 409 - dup"));
    }

    @Test
    void upsertDevice_platformRejectsExternalIdBinding_explainsHowToDisableTheOption() throws Exception {
        ProcessingContext<Object> ctx = upsertContext(null);
        when(inventoryApi.create(any(), eq(false)))
                .thenThrow(new SDKException(422, "Cannot add externalIds through Inventory API"));

        ProcessingException e = assertThrows(ProcessingException.class,
                () -> agent.upsertDevice(TENANT, new ID("c8y_Serial", "ext-1"), ctx, 0));

        assertTrue(e.getMessage().contains("External ID binding during MO creation"));
        assertTrue(e.getMessage().contains("Payload: INVENTORY/"));
    }

    @Test
    void upsertDevice_existingDevice_updatesTheManagedObjectWithTheSourceId() throws Exception {
        ProcessingContext<Object> ctx = upsertContext("555");
        when(inventoryApi.update(any(), eq(false))).thenAnswer(inv -> inv.getArgument(0));

        ManagedObjectRepresentation device = agent.upsertDevice(TENANT, new ID("c8y_Serial", "ext-1"), ctx, 0);

        assertEquals("555", device.getId().getValue());
        assertEquals("Pump", device.getName());
        verify(inventoryApi, never()).create(any(), anyBoolean());
        assertEquals(3, agent.getC8ySemaphore().availablePermits());
    }

    @Test
    void upsertDevice_updateFailure_reportsTheSendFailureText() throws Exception {
        ProcessingContext<Object> ctx = upsertContext("555");
        when(inventoryApi.update(any(), eq(false))).thenThrow(new SDKException(403, "forbidden"));

        ProcessingException e = assertThrows(ProcessingException.class,
                () -> agent.upsertDevice(TENANT, new ID("c8y_Serial", "ext-1"), ctx, 0));

        assertTrue(e.getMessage().startsWith("Could not send payload to c8y (HTTP 403 - forbidden)"));
        assertEquals(3, agent.getC8ySemaphore().availablePermits());
    }

    @Test
    void upsertDevice_liveTest_forcesTheTestDeviceTypeAndFragment() throws Exception {
        ProcessingContext<Object> ctx = upsertContext("555");
        ctx.setTestExternalIdPrefix("T_");
        when(inventoryApi.update(any(), eq(false))).thenAnswer(inv -> inv.getArgument(0));

        ManagedObjectRepresentation device = agent.upsertDevice(TENANT, new ID("c8y_Serial", "T_ext"), ctx, 0);

        assertEquals(C8YAgent.MAPPING_TEST_DEVICE_TYPE, device.getType());
        assertTrue(device.hasProperty(C8YAgent.MAPPING_TEST_DEVICE_TYPE));
    }

    @Test
    void upsertDevice_liveTestRaceWonByARealDevice_isRefused() throws Exception {
        ProcessingContext<Object> ctx = upsertContext(null);
        ctx.setTestExternalIdPrefix("T_");
        ID identity = new ID("c8y_Serial", "T_ext-1");
        when(inventoryApi.create(any(), eq(false))).thenThrow(new SDKException(409, "dup"));
        when(identityApi.resolveExternalId2GlobalId(eq(identity), eq(false), any())).thenReturn(extId("real"));
        ManagedObjectRepresentation real = mo("real");
        real.setType("c8y_Device");
        when(inventoryApi.get(new GId("real"), false)).thenReturn(real);

        ProcessingException e = assertThrows(ProcessingException.class, () -> agent.upsertDevice(TENANT, identity, ctx, 0));

        assertTrue(e.getMessage().contains("Live Test refused: object real"));
    }

    @Test
    void upsertDevice_dryRun_createsInTheMockInventoryWithThePredefinedSourceId() throws Exception {
        ProcessingContext<Object> ctx = upsertContext(null);
        ctx.setTesting(true);
        ctx.setSourceId("mock-77");
        ID identity = new ID("c8y_Serial", "ext-1");
        when(inventoryApi.create(any(), eq(true))).thenAnswer(inv -> inv.getArgument(0));

        ManagedObjectRepresentation device = agent.upsertDevice(TENANT, identity, ctx, 0);

        assertEquals("mock-77", device.getId().getValue());
        verify(identityApi).create(any(), eq(identity), eq(true));
    }

    // ---- fragments / groups / operations ----

    @Test
    void storeManagedObjectFragment_updatesOnlyThatFragment_andSkipsInTestMode() throws Exception {
        agent.storeManagedObjectFragment(TENANT, "42", "frag", Map.of("a", 1), true);
        verify(inventoryApi, never()).update(any(), anyBoolean());

        agent.storeManagedObjectFragment(TENANT, "42", "frag", Map.of("a", 1), false);

        ArgumentCaptor<ManagedObjectRepresentation> cap = ArgumentCaptor.forClass(ManagedObjectRepresentation.class);
        verify(inventoryApi).update(cap.capture(), eq(false));
        assertEquals("42", cap.getValue().getId().getValue());
        assertEquals(Map.of("a", 1), cap.getValue().getProperty("frag"));
    }

    @Test
    void storeManagedObjectFragment_failureOrInterrupt_isSwallowedAndPermitReleased() throws Exception {
        when(inventoryApi.update(any(), eq(false))).thenThrow(new SDKException(500, "x"));
        agent.storeManagedObjectFragment(TENANT, "42", "frag", "v", false);
        assertEquals(3, agent.getC8ySemaphore().availablePermits());

        Thread.currentThread().interrupt();
        agent.storeManagedObjectFragment(TENANT, "42", "frag", "v", false);
        assertTrue(Thread.currentThread().isInterrupted());
        verify(inventoryApi, org.mockito.Mockito.times(1)).update(any(), anyBoolean());
    }

    @Test
    void assignDeviceToGroups_createsMissingGroupsAndKeepsGoingAfterAFailure() throws Exception {
        when(inventoryApi.findGroupByName("existing", false)).thenReturn(mo("g1"));
        when(inventoryApi.findGroupByName("new", false)).thenReturn(null);
        when(inventoryApi.createGroup("new", false)).thenReturn(mo("g2"));
        when(inventoryApi.findGroupByName("broken", false)).thenThrow(new SDKException(500, "x"));
        when(inventoryApi.findGroupByName("last", false)).thenReturn(mo("g3"));

        agent.assignDeviceToGroups(TENANT, "dev", List.of("existing", "new", "broken", "last"), false);

        verify(inventoryApi).addChildAsset(new GId("g1"), new GId("dev"), false);
        verify(inventoryApi).addChildAsset(new GId("g2"), new GId("dev"), false);
        verify(inventoryApi).addChildAsset(new GId("g3"), new GId("dev"), false);
    }

    @Test
    void assignDeviceToGroups_withoutGroups_doesNothing() {
        agent.assignDeviceToGroups(TENANT, "dev", null, false);
        agent.assignDeviceToGroups(TENANT, "dev", List.of(), false);

        verify(subscriptionsService, never()).callForTenant(anyString(), any(Callable.class));
    }

    @Test
    void updateOperationStatus_setsStatusAndOnlyAGivenFailureReason() throws Exception {
        OperationRepresentation op = new OperationRepresentation();
        op.setDeviceId(new GId("d1"));

        agent.updateOperationStatus(TENANT, op, OperationStatus.EXECUTING, null);
        assertEquals("EXECUTING", op.getStatus());
        assertNull(op.getFailureReason());

        agent.updateOperationStatus(TENANT, op, OperationStatus.FAILED, "no route");
        assertEquals("FAILED", op.getStatus());
        assertEquals("no route", op.getFailureReason());
        verify(deviceControlApi, org.mockito.Mockito.times(2)).update(op);
    }

    @Test
    void updateOperationStatus_platformFailure_isSwallowed() throws Exception {
        OperationRepresentation op = new OperationRepresentation();
        op.setDeviceId(new GId("d1"));
        doAnswer(inv -> {
            throw new SDKException(500, "x");
        }).when(deviceControlApi).update(op);

        agent.updateOperationStatus(TENANT, op, OperationStatus.SUCCESSFUL, null);

        assertEquals("SUCCESSFUL", op.getStatus());
    }

    // ---- live test guards and caches ----

    @Test
    void isMapperTestDevice_recognisesTypeOrFragment_andTreatsReadFailuresAsNo() {
        ManagedObjectRepresentation byType = mo("1");
        byType.setType(C8YAgent.MAPPING_TEST_DEVICE_TYPE);
        ManagedObjectRepresentation byFragment = mo("2");
        byFragment.setProperty(C8YAgent.MAPPING_TEST_DEVICE_TYPE, Map.of());
        ManagedObjectRepresentation real = mo("3");
        real.setType("c8y_Device");
        when(inventoryApi.get(new GId("1"), false)).thenReturn(byType);
        when(inventoryApi.get(new GId("2"), false)).thenReturn(byFragment);
        when(inventoryApi.get(new GId("3"), false)).thenReturn(real);
        when(inventoryApi.get(new GId("4"), false)).thenReturn(null);
        when(inventoryApi.get(new GId("5"), false)).thenThrow(new SDKException(500, "x"));

        assertTrue(agent.isMapperTestDevice(TENANT, "1"));
        assertTrue(agent.isMapperTestDevice(TENANT, "2"));
        assertFalse(agent.isMapperTestDevice(TENANT, "3"));
        assertFalse(agent.isMapperTestDevice(TENANT, "4"));
        assertFalse(agent.isMapperTestDevice(TENANT, "5"));
    }

    @Test
    void lookupTestDevice_distinguishesNoneForeignAndOwnTestDevice() {
        ID none = new ID("c8y_Serial", "none");
        ID foreign = new ID("my_type", "foreign");
        ID own = new ID("c8y_Serial", "own");
        when(identityApi.resolveExternalId2GlobalId(eq(none), eq(false), any())).thenThrow(new SDKException(404, "nf"));
        when(identityApi.resolveExternalId2GlobalId(eq(foreign), eq(false), any())).thenReturn(extId("10"));
        when(identityApi.resolveExternalId2GlobalId(eq(own), eq(false), any())).thenReturn(extId("11"));
        ManagedObjectRepresentation realMo = mo("10");
        realMo.setType("c8y_Device");
        ManagedObjectRepresentation testMo = mo("11");
        testMo.setType(C8YAgent.MAPPING_TEST_DEVICE_TYPE);
        when(inventoryApi.get(new GId("10"), false)).thenReturn(realMo);
        when(inventoryApi.get(new GId("11"), false)).thenReturn(testMo);

        assertEquals(new C8YAgent.TestDeviceLookup(null, false), agent.lookupTestDevice(TENANT, "c8y_Serial", "none"));
        assertEquals(new C8YAgent.TestDeviceLookup("10", true), agent.lookupTestDevice(TENANT, "my_type", "foreign"));
        assertEquals(new C8YAgent.TestDeviceLookup("11", false), agent.lookupTestDevice(TENANT, "", "own"));
        verify(cacheManager).removeDeviceFromInboundExternalIdCache(TENANT, foreign);
    }

    @Test
    void assertLiveTestMayUse_onlyGuardsLiveTestsOnNonTestDevices() throws Exception {
        ProcessingContext<Object> normal = meaoContext(API.EVENT, "{}", null);
        agent.assertLiveTestMayUse(TENANT, normal, "real");
        verify(inventoryApi, never()).get(any(GId.class), anyBoolean());

        ProcessingContext<Object> live = meaoContext(API.EVENT, "{}", null);
        live.setTestExternalIdPrefix("T_");
        agent.assertLiveTestMayUse(TENANT, live, null);
        ManagedObjectRepresentation real = mo("real");
        real.setType("c8y_Device");
        when(inventoryApi.get(new GId("real"), false)).thenReturn(real);
        ProcessingException e = assertThrows(ProcessingException.class,
                () -> agent.assertLiveTestMayUse(TENANT, live, "real"));
        assertTrue(e.getMessage().contains("not a mapper test device"));
    }

    @Test
    void evictDeletedManagedObject_clearsEveryCacheThatCouldHoldTheId() {
        InventoryCache inv = org.mockito.Mockito.mock(InventoryCache.class);
        when(cacheManager.getInventoryCache(TENANT)).thenReturn(inv);

        agent.evictDeletedManagedObjectFromCaches(TENANT, "gone");

        verify(inv).removeMO("gone");
        verify(tenantRegistry).removeFromExternalIdCacheByInternalId(TENANT, "gone");
        verify(deviceToClientRegistry).removeClientRelation(TENANT, "gone");
        verify(cacheManager).removeSourceIdFromExternalIdCaches(TENANT, "gone");
    }

    @Test
    void evictDeletedManagedObject_withoutInventoryCache_stillClearsTheOthers() {
        when(cacheManager.getInventoryCache(TENANT)).thenReturn(null);

        agent.evictDeletedManagedObjectFromCaches(TENANT, "gone");

        verify(deviceToClientRegistry).removeClientRelation(TENANT, "gone");
    }

    @Test
    void userExists_isTrueOnlyWhenTheUserIsReturned() {
        when(userApi.getUser(TENANT, "a")).thenReturn(new UserRepresentation());
        when(userApi.getUser(TENANT, "b")).thenReturn(null);
        when(userApi.getUser(TENANT, "c")).thenThrow(new SDKException(404, "nf"));
        when(userApi.getUser(TENANT, "d")).thenThrow(new SDKException(500, "err"));

        assertTrue(agent.userExists(TENANT, "a"));
        assertFalse(agent.userExists(TENANT, "b"));
        assertFalse(agent.userExists(TENANT, "c"));
        assertFalse(agent.userExists(TENANT, "d"));
    }

    @Test
    void removeAppKeyHeader_keepsCredentialsButDropsTheAppKey() {
        MicroserviceCredentials in = new MicroserviceCredentials("t", "u", "p", "oauth", "xsrf", "tfa", "appkey");

        MicroserviceCredentials out = C8YAgent.removeAppKeyHeaderFromContext(in);

        assertNull(out.getAppKey());
        assertEquals("u", out.getUsername());
        assertEquals("oauth", out.getOAuthAccessToken());
        assertEquals("tfa", out.getTfaToken());
        assertEquals("t", out.getTenant());
    }

    @Test
    void clearMockCaches_delegateToTheFacades() {
        agent.clearMockIdentityCache(TENANT);
        agent.clearMockInventoryCache(TENANT);

        verify(identityApi).clearMockIdentityCache(TENANT);
        verify(inventoryApi).clearInventoryCache(TENANT);
    }
}
