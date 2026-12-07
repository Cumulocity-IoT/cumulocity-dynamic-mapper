/*
 * Copyright (c) 2022-2026 Cumulocity GmbH.
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package dynamic.mapper.mapping;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;

import com.cumulocity.model.idtype.GId;
import com.cumulocity.microservice.subscription.service.MicroserviceSubscriptionsService;
import com.cumulocity.rest.representation.inventory.ManagedObjectRepresentation;
import com.cumulocity.sdk.client.SDKException;
import com.fasterxml.jackson.databind.ObjectMapper;

import dynamic.mapper.configuration.ConnectorId;
import dynamic.mapper.core.C8YAgent;
import dynamic.mapper.core.GraalVMContextService;
import dynamic.mapper.core.ServiceRegistry;
import dynamic.mapper.core.facade.InventoryFacade;
import dynamic.mapper.mapping.cache.MappingCacheManager;
import dynamic.mapper.mapping.deployment.DeploymentMapService;
import dynamic.mapper.mapping.resolver.MappingResolverService;
import dynamic.mapper.mapping.status.MappingStatusService;
import dynamic.mapper.model.API;
import dynamic.mapper.model.Direction;
import dynamic.mapper.model.Mapping;
import dynamic.mapper.model.MappingType;
import dynamic.mapper.model.TransformationType;
import dynamic.mapper.model.status.LoggingEventType;
import dynamic.mapper.model.status.MappingStatus;
import dynamic.mapper.model.validation.ValidationError;
import dynamic.mapper.model.validation.ValidationIssue;
import dynamic.mapper.model.version.MappingVersion;
import dynamic.mapper.model.version.MappingVersionCount;
import dynamic.mapper.processor.flow.FlowStateStore;
import dynamic.mapper.processor.inbound.MessageDeduplicationService;

/**
 * Orchestration behaviour of {@link MappingService}: CRUD persistence and its side effects, the single-field
 * setters, draft/version delegation guards, dirty-mapping flushing, tenant teardown, Smart Function warm-up and
 * the failure-threshold deactivation hand-off. Repositories and caches are mocks; what is asserted is what the
 * service persists, caches, logs and publishes.
 */
@ExtendWith(MockitoExtension.class)
class MappingServiceBehaviorTest {

    private static final String TENANT = "t1";
    private static final String MO_ID = "mo-1";
    private static final String IDENT = "ident-1";

    @Mock private InventoryFacade inventoryApi;
    @Mock private MappingRepository mappingRepository;
    @Mock private MappingCacheManager cacheManager;
    @Mock private MappingStatusService statusService;
    @Mock private MappingResolverService resolverService;
    @Mock private DeploymentMapService deploymentMapService;
    @Mock private DeviceToClientMapService deviceToClientMapService;
    @Mock private ServiceRegistry serviceRegistry;
    @Mock private MicroserviceSubscriptionsService subscriptionsService;
    @Mock private MappingValidator mappingValidator;
    @Mock private FlowStateStore flowStateStore;
    @Mock private MappingVersionService mappingVersionService;
    @Mock private ApplicationEventPublisher eventPublisher;
    @Mock private C8YAgent c8yAgent;
    @Mock private GraalVMContextService graal;
    @Mock private MessageDeduplicationService dedup;

    private MappingService service;
    private ExecutorService pool;

    @BeforeEach
    void setUp() throws Exception {
        pool = Executors.newSingleThreadExecutor();
        service = new MappingService(inventoryApi, mappingRepository, cacheManager, statusService, resolverService,
                deploymentMapService, deviceToClientMapService, serviceRegistry, subscriptionsService,
                mappingValidator, flowStateStore, mappingVersionService, eventPublisher);
        lenient().when(subscriptionsService.callForTenant(eq(TENANT), any(Callable.class))).thenAnswer(inv -> {
            Callable<?> c = inv.getArgument(1);
            return c.call();
        });
        lenient().doAnswer(inv -> {
            Runnable r = inv.getArgument(1);
            r.run();
            return null;
        }).when(subscriptionsService).runForTenant(eq(TENANT), any(Runnable.class));
        lenient().when(serviceRegistry.getC8yAgent()).thenReturn(c8yAgent);
        lenient().when(serviceRegistry.getGraalVMContextService()).thenReturn(graal);
        lenient().when(serviceRegistry.getMessageDeduplicationService()).thenReturn(dedup);
        lenient().when(serviceRegistry.getVirtualThreadPool()).thenReturn(pool);
        lenient().when(serviceRegistry.getObjectMapper()).thenReturn(new ObjectMapper());
        lenient().when(mappingRepository.toManagedObject(any())).thenAnswer(inv -> new ManagedObjectRepresentation());
        lenient().when(mappingValidator.validate(any(), any(), any())).thenReturn(List.of());
    }

    @AfterEach
    void tearDown() throws Exception {
        pool.shutdownNow();
        pool.awaitTermination(5, TimeUnit.SECONDS);
    }

    private void drainPool() throws Exception {
        pool.shutdown();
        assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
    }

    private Mapping mapping(String id) {
        return Mapping.builder().id(id).identifier(IDENT).name("Name-" + id).direction(Direction.INBOUND)
                .targetAPI(API.MEASUREMENT).mappingType(MappingType.JSON)
                .transformationType(TransformationType.JSONATA).active(false).debug(false)
                .sourceTemplate("{}").targetTemplate("{}").build();
    }

    /** Makes getMapping(TENANT, id) return the given mapping through the repository. */
    private void stored(Mapping m) {
        ManagedObjectRepresentation mo = new ManagedObjectRepresentation();
        mo.setId(GId.asGId(m.getId()));
        lenient().when(inventoryApi.get(GId.asGId(m.getId()), false)).thenReturn(mo);
        lenient().when(mappingRepository.findById(TENANT, m.getId(), mo)).thenReturn(Optional.of(m));
    }

    private ArgumentCaptor<Map<String, String>> expectEvent(LoggingEventType type) {
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> props = ArgumentCaptor.forClass(Map.class);
        verify(c8yAgent).createLoggingEvent(anyString(), eq(type), any(), eq(TENANT), props.capture());
        return props;
    }

    // ---- create ----

    @Test
    void createMapping_withoutIdentifier_assignsOneAndPersistsInactive() {
        Mapping m = mapping(null);
        m.setIdentifier("  ");
        m.setActive(true);
        ManagedObjectRepresentation created = new ManagedObjectRepresentation();
        created.setId(GId.asGId("900"));
        when(inventoryApi.create(any(), eq(false))).thenReturn(created);

        Mapping result = service.createMapping(TENANT, m);

        assertSame(m, result);
        assertEquals("900", result.getId());
        assertFalse(result.getIdentifier().isBlank());
        assertFalse(result.getActive(), "new mappings are always created inactive");
        verify(mappingRepository).prepareForCreate(TENANT, m);
        ArgumentCaptor<ManagedObjectRepresentation> upd = ArgumentCaptor.forClass(ManagedObjectRepresentation.class);
        verify(inventoryApi).update(upd.capture(), eq(false));
        assertEquals("Name-null", upd.getValue().getName());
        assertEquals(GId.asGId("900"), upd.getValue().getId());
        Map<String, String> props = expectEvent(LoggingEventType.MAPPING_CREATED_EVENT_TYPE).getValue();
        assertEquals("900", props.get("mappingId"));
    }

    @Test
    void createMapping_withValidationIssues_throwsAndPersistsNothing() {
        Mapping m = mapping(null);
        when(mappingValidator.validate(TENANT, m, null))
                .thenReturn(List.of(ValidationIssue.of(ValidationError.values()[0])));

        assertThrows(MappingValidationException.class, () -> service.createMapping(TENANT, m));

        verify(inventoryApi, never()).create(any(), anyBoolean());
        verify(mappingRepository, never()).prepareForCreate(any(), any());
    }

    @Test
    void createMapping_restoresImportedVersionAndSyncsBackfilledVersionToTheLine() {
        Mapping m = mapping(null);
        m.setVersion("4.0.0");
        m.setVersionNote("imported");
        ManagedObjectRepresentation created = new ManagedObjectRepresentation();
        created.setId(GId.asGId("901"));
        when(inventoryApi.create(any(), eq(false))).thenReturn(created);
        MappingVersion v = MappingVersion.builder().identifier(IDENT).version("4.0.0").build();
        when(mappingVersionService.ensureBackfilled(TENANT, m)).thenReturn(v);
        stored(m);   // id is assigned during create, so register after the id is known below
        when(mappingRepository.findById(eq(TENANT), eq("901"), any())).thenReturn(Optional.of(m));

        Mapping result = service.createMapping(TENANT, m);

        assertEquals("4.0.0", result.getVersion());
        assertEquals("imported", result.getVersionNote());
        // create + the follow-up updateMapping that persists the version on the line
        verify(inventoryApi, org.mockito.Mockito.times(2)).update(any(), eq(false));
    }

    // ---- update ----

    @Test
    void updateMapping_withValidationIssues_throwsUnlessValidationIsIgnored() {
        Mapping m = mapping(MO_ID);
        stored(m);
        when(mappingValidator.validate(TENANT, m, MO_ID))
                .thenReturn(List.of(ValidationIssue.of(ValidationError.values()[0])));

        assertThrows(MappingValidationException.class, () -> service.updateMapping(TENANT, m, true, false));
        verify(inventoryApi, never()).update(any(), anyBoolean());

        service.updateMapping(TENANT, m, true, true);
        verify(inventoryApi).update(any(), eq(false));
    }

    @Test
    void updateMapping_changedSmartFunctionCode_invalidatesThePoolAndClearsDeduplication() {
        Mapping old = mapping(MO_ID);
        old.setTransformationType(TransformationType.SMART_FUNCTION);
        old.setCode("old");
        stored(old);
        Mapping edited = mapping(MO_ID);
        edited.setTransformationType(TransformationType.SMART_FUNCTION);
        edited.setCode("new");

        service.updateMapping(TENANT, edited, true, true);

        verify(graal).invalidateMappingPool(TENANT, IDENT);
        verify(dedup).clearMapping(TENANT, IDENT);
    }

    @Test
    void updateMapping_unchangedCodeAndFilter_keepsPoolAndDeduplicationKeys() {
        Mapping old = mapping(MO_ID);
        old.setTransformationType(TransformationType.SMART_FUNCTION);
        old.setCode("same");
        stored(old);
        Mapping edited = mapping(MO_ID);
        edited.setTransformationType(TransformationType.SMART_FUNCTION);
        edited.setCode("same");

        service.updateMapping(TENANT, edited, true, true);

        verify(graal, never()).invalidateMappingPool(any(), any());
        verify(dedup, never()).clearMapping(any(), any());
        expectEvent(LoggingEventType.MAPPING_UPDATED_EVENT_TYPE);
    }

    @Test
    void changesDeduplicationKeys_isTrueForAnyChangeThatRedefinesTheKeyAndWhenNothingIsStored() {
        Mapping a = mapping(MO_ID);
        Mapping same = mapping(MO_ID);
        assertFalse(MappingService.changesDeduplicationKeys(a, same));
        assertTrue(MappingService.changesDeduplicationKeys(null, same));
        same.setFilterMapping("$isDuplicate(x)");
        assertTrue(MappingService.changesDeduplicationKeys(a, same));
        Mapping other = mapping(MO_ID);
        other.setTransformationType(TransformationType.SMART_FUNCTION);
        assertTrue(MappingService.changesDeduplicationKeys(a, other));
    }

    @Test
    void updateMapping_missingDeduplicationService_isTolerated() {
        when(serviceRegistry.getMessageDeduplicationService()).thenReturn(null);
        Mapping edited = mapping(MO_ID);
        stored(mapping(MO_ID));
        edited.setFilterMapping("changed");

        Mapping result = service.updateMapping(TENANT, edited, true, true);

        assertSame(edited, result);
    }

    // ---- get / delete ----

    @Test
    void getMapping_inventoryFailure_yieldsNull() {
        when(inventoryApi.get(GId.asGId(MO_ID), false)).thenThrow(new SDKException("down"));

        assertNull(service.getMapping(TENANT, MO_ID));
    }

    @Test
    void deleteMapping_removesFromInventoryCachesStatusDeploymentAndFlowState() throws Exception {
        Mapping m = mapping(MO_ID);
        stored(m);

        Mapping deleted = service.deleteMapping(TENANT, MO_ID);

        assertSame(m, deleted);
        verify(mappingRepository).prepareForDelete(TENANT, MO_ID, m);
        verify(inventoryApi).delete(GId.asGId(MO_ID), false);
        verify(mappingVersionService).deleteAllVersions(TENANT, IDENT);
        verify(cacheManager).removeMapping(TENANT, m);
        verify(statusService).removeStatus(TENANT, IDENT);
        verify(deploymentMapService).removeMappingDeployment(TENANT, IDENT);
        verify(flowStateStore).clearMappingState(TENANT, IDENT);
        verify(dedup).clearMapping(TENANT, IDENT);
        assertEquals(MO_ID, expectEvent(LoggingEventType.MAPPING_DELETED_EVENT_TYPE).getValue().get("mappingId"));
    }

    @Test
    void deleteMapping_versionCleanupFailure_doesNotUndoTheDelete() throws Exception {
        Mapping m = mapping(MO_ID);
        stored(m);
        doThrow(new IllegalStateException("versions")).when(mappingVersionService).deleteAllVersions(TENANT, IDENT);

        Mapping deleted = service.deleteMapping(TENANT, MO_ID);

        assertSame(m, deleted);
        verify(cacheManager).removeMapping(TENANT, m);
    }

    @Test
    void deleteMapping_unknownOrUnreadable_returnsNullAndTouchesNothing() {
        ManagedObjectRepresentation mo = new ManagedObjectRepresentation();
        when(inventoryApi.get(GId.asGId("gone"), false)).thenReturn(mo);
        when(mappingRepository.findById(TENANT, "gone", mo)).thenReturn(Optional.empty());
        when(inventoryApi.get(GId.asGId("bad"), false)).thenThrow(new SDKException("404"));

        assertNull(service.deleteMapping(TENANT, "gone"));
        assertNull(service.deleteMapping(TENANT, "bad"));

        verify(inventoryApi, never()).delete(any(), anyBoolean());
        verify(cacheManager, never()).removeMapping(any(), any());
        verify(statusService, never()).removeStatus(any(), any());
    }

    @Test
    void saveMappings_updatesEachManagedObjectWithItsMappingId() {
        Mapping a = mapping("a");
        Mapping b = mapping("b");

        service.saveMappings(TENANT, List.of(a, b));

        verify(mappingRepository).prepareBatchForUpdate(TENANT, List.of(a, b));
        ArgumentCaptor<ManagedObjectRepresentation> cap = ArgumentCaptor.forClass(ManagedObjectRepresentation.class);
        verify(inventoryApi, org.mockito.Mockito.times(2)).update(cap.capture(), eq(false));
        assertEquals(List.of(GId.asGId("a"), GId.asGId("b")),
                cap.getAllValues().stream().map(ManagedObjectRepresentation::getId).toList());
    }

    @Test
    void removeFromMappingFromCaches_returnsRemovedOrNull() {
        Mapping m = mapping(MO_ID);
        when(cacheManager.removeMapping(TENANT, m)).thenReturn(Optional.of(m)).thenReturn(Optional.empty());

        assertSame(m, service.removeFromMappingFromCaches(TENANT, m));
        assertNull(service.removeFromMappingFromCaches(TENANT, m));
    }

    // ---- single-field setters ----

    @Test
    void setters_unknownMapping_throwIllegalArgument() {
        when(inventoryApi.get(any(GId.class), eq(false))).thenThrow(new SDKException("404"));

        assertThrows(IllegalArgumentException.class, () -> service.setDebugMapping(TENANT, MO_ID, true));
        assertThrows(IllegalArgumentException.class, () -> service.setFilterMapping(TENANT, MO_ID, "x"));
        assertThrows(IllegalArgumentException.class, () -> service.setCodeMapping(TENANT, MO_ID, "x"));
        assertThrows(IllegalArgumentException.class, () -> service.getDraftMapping(TENANT, MO_ID));
        assertThrows(IllegalArgumentException.class, () -> service.listVersions(TENANT, MO_ID));
        assertThrows(IllegalArgumentException.class, () -> service.getVersion(TENANT, MO_ID, "1.0.0"));
        assertThrows(IllegalArgumentException.class, () -> service.updateVersionNote(TENANT, MO_ID, "1.0.0", "n"));
        assertThrows(IllegalArgumentException.class, () -> service.deleteVersion(TENANT, MO_ID, "1.0.0"));
        assertThrows(IllegalArgumentException.class, () -> service.suggestNextVersions(TENANT, MO_ID));
        assertThrows(IllegalArgumentException.class, () -> service.deleteDraftMapping(TENANT, MO_ID));
        assertThrows(IllegalArgumentException.class, () -> service.saveDraftMapping(TENANT, MO_ID, mapping(MO_ID)));
        assertThrows(IllegalArgumentException.class, () -> service.publishDraft(TENANT, MO_ID, null, null));
        verify(inventoryApi, never()).update(any(), anyBoolean());
    }

    @Test
    void setDebugMapping_persistsFlagUpdatesCacheAndLogsEvent() throws Exception {
        Mapping m = mapping(MO_ID);
        stored(m);

        service.setDebugMapping(TENANT, MO_ID, true);

        assertTrue(m.getDebug());
        verify(cacheManager).replaceMapping(TENANT, m);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> props = ArgumentCaptor.forClass(Map.class);
        // the generic "updated" event of updateMapping, then the debug-specific one
        verify(c8yAgent, org.mockito.Mockito.times(2)).createLoggingEvent(anyString(),
                eq(LoggingEventType.MAPPING_UPDATED_EVENT_TYPE), any(), eq(TENANT), props.capture());
        assertEquals("true", props.getAllValues().get(1).get("debug"));
    }

    @Test
    void setFilterMapping_validatesAndStoresTheNewFilter() throws Exception {
        Mapping m = mapping(MO_ID);
        stored(m);
        // the second inventory read (inside updateMapping) still sees the old filter
        ManagedObjectRepresentation mo = new ManagedObjectRepresentation();
        mo.setId(GId.asGId(MO_ID));
        when(inventoryApi.get(GId.asGId(MO_ID), false)).thenReturn(mo);
        when(mappingRepository.findById(TENANT, MO_ID, mo)).thenReturn(Optional.of(m), Optional.of(mapping(MO_ID)));

        Mapping result = service.setFilterMapping(TENANT, MO_ID, "$exists(a)");

        assertEquals("$exists(a)", result.getFilterMapping());
        verify(mappingValidator).validate(TENANT, m, MO_ID);
        verify(cacheManager).replaceMapping(TENANT, m);
        verify(dedup).clearMapping(TENANT, IDENT);
    }

    @Test
    void setFilterMapping_invalidFilter_isRejectedBeforePersisting() {
        Mapping m = mapping(MO_ID);
        stored(m);
        when(mappingValidator.validate(TENANT, m, MO_ID))
                .thenReturn(List.of(ValidationIssue.of(ValidationError.values()[0])));

        assertThrows(MappingValidationException.class, () -> service.setFilterMapping(TENANT, MO_ID, "((("));

        verify(inventoryApi, never()).update(any(), anyBoolean());
        verify(cacheManager, never()).replaceMapping(any(), any());
    }

    @Test
    void setCodeMapping_storesCodeAndEvictsCompiledContextsOfASmartFunction() throws Exception {
        Mapping m = mapping(MO_ID);
        m.setTransformationType(TransformationType.SMART_FUNCTION);
        m.setCode("old");
        stored(m);
        // the stored object is the same instance, so the previous-code capture sees the new code only if
        // the service copies it first; use a separate stored snapshot to model the inventory read
        Mapping snapshot = mapping(MO_ID);
        snapshot.setTransformationType(TransformationType.SMART_FUNCTION);
        snapshot.setCode("old");
        ManagedObjectRepresentation mo = new ManagedObjectRepresentation();
        mo.setId(GId.asGId(MO_ID));
        when(inventoryApi.get(GId.asGId(MO_ID), false)).thenReturn(mo);
        when(mappingRepository.findById(TENANT, MO_ID, mo)).thenReturn(Optional.of(m), Optional.of(snapshot));

        Mapping result = service.setCodeMapping(TENANT, MO_ID, "new");

        assertEquals("new", result.getCode());
        verify(graal).invalidateMappingPool(TENANT, IDENT);
        verify(cacheManager).replaceMapping(TENANT, m);
    }

    // ---- listing ----

    @Test
    void getMappings_readsTheInventoryTypeAndDelegatesToTheRepository() {
        com.cumulocity.sdk.client.inventory.ManagedObjectCollection moc =
                org.mockito.Mockito.mock(com.cumulocity.sdk.client.inventory.ManagedObjectCollection.class);
        when(inventoryApi.getManagedObjectsByFilter(any(), eq(false))).thenReturn(moc);
        List<Mapping> loaded = List.of(mapping("a"));
        when(mappingRepository.findAll(eq(TENANT), eq(Direction.INBOUND), eq(moc), any())).thenReturn(loaded);

        assertSame(loaded, service.getMappings(TENANT, Direction.INBOUND));
    }

    @Test
    void getVersionCounts_defaultsToZeroForMappingsWithoutVersions() {
        MappingService spy = org.mockito.Mockito.spy(service);
        Mapping a = mapping("a");
        a.setIdentifier("ia");
        Mapping b = mapping("b");
        b.setIdentifier("ib");
        org.mockito.Mockito.doReturn(List.of(a, b)).when(spy).getMappings(TENANT, Direction.OUTBOUND);
        when(mappingVersionService.countVersionsForIdentifiers(TENANT, Set.of("ia", "ib")))
                .thenReturn(Map.of("ia", 3L));

        List<MappingVersionCount> counts = spy.getVersionCounts(TENANT, Direction.OUTBOUND);

        assertEquals(List.of(new MappingVersionCount("a", 3L), new MappingVersionCount("b", 0L)), counts);
    }

    @Test
    void addSampleMappings_createsOnlyMissingOnesAsInactive() {
        MappingService spy = org.mockito.Mockito.spy(service);
        Mapping existing = mapping("e");
        existing.setIdentifier("have");
        org.mockito.Mockito.doReturn(List.of(existing)).when(spy).getMappings(TENANT, Direction.INBOUND);
        Mapping dup = mapping("dup");
        dup.setIdentifier("have");
        Mapping fresh = mapping("fresh");
        fresh.setIdentifier("new");
        fresh.setActive(true);
        org.mockito.Mockito.doReturn(fresh).when(spy).createMapping(TENANT, fresh);

        spy.addSampleMappings(TENANT, Direction.INBOUND, List.of(dup, fresh));

        verify(spy).createMapping(TENANT, fresh);
        verify(spy, never()).createMapping(TENANT, dup);
        assertFalse(fresh.getActive());
    }

    @Test
    void rebuildMappingCaches_loadsBothDirectionsIntoTheCaches() {
        MappingService spy = org.mockito.Mockito.spy(service);
        List<Mapping> in = List.of(mapping("i"));
        List<Mapping> out = List.of(mapping("o"));
        org.mockito.Mockito.doReturn(in).when(spy).getMappings(TENANT, Direction.INBOUND);
        org.mockito.Mockito.doReturn(out).when(spy).getMappings(TENANT, Direction.OUTBOUND);

        spy.loadTenantMappings(TENANT);

        verify(cacheManager).rebuildInboundCache(TENANT, in, ConnectorId.INTERNAL);
        verify(cacheManager).rebuildOutboundCache(TENANT, out, ConnectorId.INTERNAL);
    }

    // ---- versions / drafts ----

    @Test
    void listVersions_withoutStoredVersions_showsAVirtualFirstVersionWithoutPersisting() {
        Mapping m = mapping(MO_ID);
        stored(m);
        when(mappingVersionService.listVersions(TENANT, IDENT)).thenReturn(List.of());
        MappingVersion virtual = MappingVersion.builder().identifier(IDENT).version("1.0.0").build();
        when(mappingVersionService.previewBackfill(m)).thenReturn(virtual).thenReturn(null);

        assertEquals(List.of(virtual), service.listVersions(TENANT, MO_ID));
        assertEquals(List.of(), service.listVersions(TENANT, MO_ID));
        verify(mappingVersionService, never()).ensureBackfilled(any(), any());
    }

    @Test
    void listVersions_withStoredVersions_returnsThemAsIs() {
        Mapping m = mapping(MO_ID);
        stored(m);
        List<MappingVersion> stored = List.of(MappingVersion.builder().identifier(IDENT).version("2.0.0").build());
        when(mappingVersionService.listVersions(TENANT, IDENT)).thenReturn(stored);

        assertSame(stored, service.listVersions(TENANT, MO_ID));
    }

    @Test
    void versionAccessors_resolveTheLineIdentifierBeforeDelegating() {
        Mapping m = mapping(MO_ID);
        stored(m);
        m.setVersion("2.0.0");
        MappingVersion v = MappingVersion.builder().identifier(IDENT).version("1.0.0").build();
        when(mappingVersionService.getVersion(TENANT, IDENT, "1.0.0")).thenReturn(v);
        when(mappingVersionService.updateNote(TENANT, IDENT, "1.0.0", "note")).thenReturn(v);
        when(mappingVersionService.suggestNextVersions(TENANT, IDENT)).thenReturn(new String[] { "2.0.1" });

        assertSame(v, service.getVersion(TENANT, MO_ID, "1.0.0"));
        assertSame(v, service.updateVersionNote(TENANT, MO_ID, "1.0.0", "note"));
        assertEquals("2.0.1", service.suggestNextVersions(TENANT, MO_ID)[0]);
        service.deleteVersion(TENANT, MO_ID, "1.0.0");
        verify(mappingVersionService).deleteVersion(TENANT, IDENT, "1.0.0", "2.0.0");
    }

    @Test
    void getDraftMapping_returnsDraftSnapshotOrNull() {
        Mapping m = mapping(MO_ID);
        stored(m);
        Mapping snap = mapping(MO_ID);
        when(mappingVersionService.getDraft(TENANT, IDENT)).thenReturn(null)
                .thenReturn(MappingVersion.builder().identifier(IDENT).snapshot(snap).build());

        assertNull(service.getDraftMapping(TENANT, MO_ID));
        assertSame(snap, service.getDraftMapping(TENANT, MO_ID));
    }

    @Test
    void deleteDraftMapping_clearsTheDirtyFlagOnlyWhenSet() {
        Mapping dirty = mapping(MO_ID);
        dirty.setDraftDirty(true);
        stored(dirty);

        service.deleteDraftMapping(TENANT, MO_ID);

        verify(mappingVersionService).deleteDraft(TENANT, IDENT);
        assertFalse(dirty.isDraftDirty());
        verify(inventoryApi).update(any(), eq(false));
        verify(cacheManager).replaceMapping(TENANT, dirty);

        org.mockito.Mockito.clearInvocations(inventoryApi, cacheManager);
        service.deleteDraftMapping(TENANT, MO_ID);
        verify(inventoryApi, never()).update(any(), anyBoolean());
    }

    @Test
    void publishDraft_withoutADraft_failsAndKeepsTheLine() {
        Mapping m = mapping(MO_ID);
        stored(m);
        when(mappingVersionService.getDraft(TENANT, IDENT)).thenReturn(null);

        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> service.publishDraft(TENANT, MO_ID, "2.0.0", null));

        assertTrue(e.getMessage().contains("No draft to publish"));
        verify(mappingVersionService, never()).publish(any(), any(), any(), any(), any());
    }

    // ---- activation extras ----

    @Test
    void setActivationMapping_unknownMapping_isRejected() {
        when(inventoryApi.get(any(GId.class), eq(false))).thenThrow(new SDKException("404"));

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> service.setActivationMapping(TENANT, MO_ID, true));

        assertTrue(e.getMessage().contains(MO_ID));
        verify(c8yAgent, never()).createLoggingEvent(anyString(), any(), any(), anyString(), any());
    }

    @Test
    void setActivationMapping_unknownVersion_logsActivationErrorEventAndRethrows() throws Exception {
        Mapping m = mapping(MO_ID);
        m.setVersion("1.0.0");
        stored(m);
        when(mappingVersionService.getVersion(TENANT, IDENT, "9.9.9")).thenReturn(null);

        assertThrows(IllegalArgumentException.class, () -> service.setActivationMapping(TENANT, MO_ID, true, "9.9.9"));

        verify(c8yAgent).createLoggingEvent(anyString(), eq(LoggingEventType.MAPPING_ACTIVATION_ERROR_EVENT_TYPE),
                any(), eq(TENANT), isNull());
        verify(cacheManager, never()).replaceMapping(any(), any());
    }

    @Test
    void activatingASmartFunction_precompilesItsCodeOnTheEngine() throws Exception {
        Mapping m = mapping(MO_ID);
        m.setTransformationType(TransformationType.SMART_FUNCTION);
        m.setCode(Base64.getEncoder().encodeToString("export function onMessage(){}\n".getBytes()));
        stored(m);

        service.setActivationMapping(TENANT, MO_ID, true);
        drainPool();

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> codes = ArgumentCaptor.forClass(Map.class);
        verify(graal).warmupMappingCodes(eq(TENANT), codes.capture());
        assertEquals(Set.of(Mapping.SMART_FUNCTION_NAME + "_" + IDENT + ".js"), codes.getValue().keySet());
        assertFalse(codes.getValue().values().iterator().next().contains("export"));
    }

    @Test
    void activatingASmartFunction_whosePrecompileFails_publishesAnActivationErrorEvent() throws Exception {
        Mapping m = mapping(MO_ID);
        m.setTransformationType(TransformationType.SMART_FUNCTION);
        m.setCode(Base64.getEncoder().encodeToString("x".getBytes()));
        stored(m);
        doThrow(new IllegalStateException("syntax")).when(graal).warmupMappingCodes(eq(TENANT), anyMap());

        service.setActivationMapping(TENANT, MO_ID, true);
        drainPool();

        ArgumentCaptor<String> msg = ArgumentCaptor.forClass(String.class);
        verify(c8yAgent).createLoggingEvent(msg.capture(),
                eq(LoggingEventType.MAPPING_ACTIVATION_ERROR_EVENT_TYPE), any(), eq(TENANT), isNull());
        assertTrue(msg.getValue().contains("failed to compile: syntax"));
    }

    // ---- warm-up ----

    @Test
    void warmupMappingCodes_sendsOnlyDecodableSmartFunctionCodeAndRegistersARefreshSupplier() {
        MappingService spy = org.mockito.Mockito.spy(service);
        Mapping sf = mapping("sf");
        sf.setIdentifier("sf1");
        sf.setTransformationType(TransformationType.SMART_FUNCTION);
        sf.setCode(Base64.getEncoder().encodeToString("var a = 1;".getBytes()));
        Mapping broken = mapping("br");
        broken.setIdentifier("br1");
        broken.setTransformationType(TransformationType.SMART_FUNCTION);
        broken.setCode("%%% not base64 %%%");
        Mapping jsonata = mapping("js");
        jsonata.setIdentifier("js1");
        jsonata.setCode("not decoded");
        Mapping blank = mapping("bl");
        blank.setIdentifier("bl1");
        blank.setTransformationType(TransformationType.SMART_FUNCTION);
        blank.setCode(" ");
        org.mockito.Mockito.doReturn(List.of(sf, broken, jsonata, blank)).when(spy).getMappings(eq(TENANT), any());

        spy.warmupMappingCodes(TENANT);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> codes = ArgumentCaptor.forClass(Map.class);
        verify(graal).warmupMappingCodes(eq(TENANT), codes.capture());
        assertEquals(Set.of(Mapping.SMART_FUNCTION_NAME + "_sf1.js"), codes.getValue().keySet());
        assertEquals("var a = 1;", codes.getValue().values().iterator().next().trim());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Supplier<Map<String, String>>> supplier = ArgumentCaptor.forClass(Supplier.class);
        verify(graal).setMappingCodeSupplier(eq(TENANT), supplier.capture());
        assertEquals(codes.getValue().keySet(), supplier.getValue().get().keySet());
    }

    // ---- dirty mappings ----

    @Test
    void cleanDirtyMappings_persistsEachOnceAndEmptiesTheSet() {
        service.initializeTenant(TENANT);
        Mapping a = mapping("a");
        Mapping b = mapping("b");
        stored(a);
        stored(b);
        service.addDirtyMapping(TENANT, a);
        service.addDirtyMapping(TENANT, b);

        service.cleanDirtyMappings(TENANT);

        verify(inventoryApi, org.mockito.Mockito.times(2)).update(any(), eq(false));
        assertEquals("2", expectEvent(LoggingEventType.MAPPING_CHANGED_EVENT_TYPE).getValue().get("count"));
        org.mockito.Mockito.clearInvocations(inventoryApi, c8yAgent);
        service.cleanDirtyMappings(TENANT);
        verify(inventoryApi, never()).update(any(), anyBoolean());
        verify(c8yAgent, never()).createLoggingEvent(anyString(), any(), any(), anyString(), any());
    }

    @Test
    void aMappingSavedThroughASetter_isNoLongerDirty() throws Exception {
        Mapping m = mapping(MO_ID);
        stored(m);
        service.addDirtyMapping(TENANT, m);

        service.setDebugMapping(TENANT, MO_ID, true);
        org.mockito.Mockito.clearInvocations(inventoryApi);
        service.cleanDirtyMappings(TENANT);

        verify(inventoryApi, never()).update(any(), anyBoolean());
    }

    // ---- tenant lifecycle ----

    @Test
    void initializeTenant_createsEmptyStateInEveryCollaborator() {
        service.initializeTenant(new dynamic.mapper.core.TenantInitContext(TENANT, null, null, null, null));

        verify(cacheManager).initializeTenant(TENANT);
        verify(statusService).initializeTenant(TENANT, false);
        verify(deploymentMapService).initializeTenant(TENANT, false);
    }

    @Test
    void removeTenant_dropsEveryCollaboratorEvenWhenOneFails() {
        doThrow(new IllegalStateException("cache")).when(cacheManager).removeTenant(TENANT);

        assertThrows(RuntimeException.class, () -> service.removeTenant(TENANT));

        verify(statusService).removeTenant(TENANT);
        verify(deploymentMapService).removeTenant(TENANT);
        verify(flowStateStore).removeTenant(TENANT);
        verify(mappingRepository).clearReportedWarnings(TENANT);
    }

    // ---- failure threshold edge cases ----

    @Test
    void failureStreakClearedWhileDeactivationWasQueued_doesNotDeactivate() throws Exception {
        MappingService spy = org.mockito.Mockito.spy(service);
        Mapping m = mapping(MO_ID);
        m.setMaxFailureCount(3);
        MappingStatus status = new MappingStatus();
        status.currentFailureCount = 0;
        when(statusService.incrementFailureCount(TENANT, m, status)).thenReturn(true);

        spy.increaseAndHandleFailureCount(TENANT, m, status);
        drainPool();

        verify(spy, never()).setActivationMapping(anyString(), anyString(), anyBoolean(), any());
        verify(eventPublisher, never()).publishEvent(any(Object.class));
    }

    @Test
    void deactivation_publishesAnEventCarryingTheDeactivatedMapping() throws Exception {
        MappingService spy = org.mockito.Mockito.spy(service);
        Mapping m = mapping(MO_ID);
        m.setMaxFailureCount(1);
        Mapping deactivated = mapping(MO_ID);
        deactivated.setActive(false);
        MappingStatus status = new MappingStatus();
        status.currentFailureCount = 1;
        when(statusService.incrementFailureCount(TENANT, m, status)).thenReturn(true);
        org.mockito.Mockito.doReturn(deactivated).when(spy).setActivationMapping(TENANT, MO_ID, false, null);

        spy.increaseAndHandleFailureCount(TENANT, m, status);
        drainPool();

        ArgumentCaptor<Object> ev = ArgumentCaptor.forClass(Object.class);
        verify(eventPublisher).publishEvent(ev.capture());
        MappingDeactivatedEvent e = (MappingDeactivatedEvent) ev.getValue();
        assertEquals(TENANT, e.tenant());
        assertSame(deactivated, e.mapping());
    }

    @Test
    void failedDeactivation_releasesTheInFlightGuardSoALaterFailureCanRetry() throws Exception {
        MappingService spy = org.mockito.Mockito.spy(service);
        Mapping m = mapping(MO_ID);
        m.setMaxFailureCount(1);
        MappingStatus status = new MappingStatus();
        status.currentFailureCount = 1;
        when(statusService.incrementFailureCount(TENANT, m, status)).thenReturn(true);
        org.mockito.Mockito.doThrow(new IllegalStateException("c8y down")).when(spy)
                .setActivationMapping(TENANT, MO_ID, false, null);
        ExecutorService direct = Executors.newSingleThreadExecutor();
        when(serviceRegistry.getVirtualThreadPool()).thenReturn(direct);

        spy.increaseAndHandleFailureCount(TENANT, m, status);
        direct.submit(() -> { }).get(5, TimeUnit.SECONDS);
        spy.increaseAndHandleFailureCount(TENANT, m, status);
        direct.shutdown();
        assertTrue(direct.awaitTermination(5, TimeUnit.SECONDS));

        verify(spy, org.mockito.Mockito.times(2)).setActivationMapping(TENANT, MO_ID, false, null);
        verify(eventPublisher, never()).publishEvent(any(Object.class));
    }

    // ---- thin delegations with a contract worth pinning ----

    @Test
    void statusAndDeploymentAccessors_delegateWithTheTenant() {
        Mapping m = mapping(MO_ID);
        MappingStatus st = new MappingStatus();
        when(statusService.getOrCreateStatus(TENANT, m)).thenReturn(st);
        when(statusService.getAllStatuses(TENANT)).thenReturn(List.of(st));
        when(deploymentMapService.getDeployedConnectors(TENANT, IDENT)).thenReturn(List.of("c1"));
        when(deploymentMapService.isConnectorDeployed(TENANT, IDENT, "c1")).thenReturn(true);
        when(deploymentMapService.getDeploymentMap(TENANT)).thenReturn(Map.of(IDENT, List.of("c1")));

        assertSame(st, service.getMappingStatus(TENANT, m));
        assertEquals(List.of(st), service.getMappingStatus(TENANT));
        assertEquals(List.of("c1"), service.getDeploymentMapEntry(TENANT, IDENT));
        assertTrue(service.isMappingDeployedToConnector(TENANT, IDENT, "c1"));
        assertEquals(Map.of(IDENT, List.of("c1")), service.getDeploymentMap(TENANT));
        service.updateDeploymentMapEntry(TENANT, IDENT, List.of("c2"));
        verify(deploymentMapService).updateDeployment(TENANT, IDENT, List.of("c2"));
        service.sendMappingStatus(TENANT);
        service.sendDeviceToClientMap(TENANT);
        verify(statusService).sendStatusToInventory(TENANT);
        verify(deviceToClientMapService).sendToInventory(TENANT);
        assertNotNull(service);
    }
}
