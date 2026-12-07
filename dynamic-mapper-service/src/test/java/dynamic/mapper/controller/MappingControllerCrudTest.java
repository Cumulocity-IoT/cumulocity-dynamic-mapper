/*
 * Copyright (c) 2022-2026 Cumulocity GmbH.
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package dynamic.mapper.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.server.ResponseStatusException;

import com.cumulocity.microservice.context.ContextService;
import com.cumulocity.microservice.context.credentials.UserCredentials;

import dynamic.mapper.mapping.MappingOrchestrationService;
import dynamic.mapper.mapping.MappingService;
import dynamic.mapper.mapping.MappingValidationException;
import dynamic.mapper.model.Direction;
import dynamic.mapper.model.Mapping;
import dynamic.mapper.model.validation.ValidationError;
import dynamic.mapper.model.version.MappingVersion;
import dynamic.mapper.model.version.MappingVersionCount;

/**
 * CRUD, draft and version endpoints of {@link MappingController}: status codes, error mapping,
 * tenant scoping and the fields the update endpoint refuses to take from the client. The 422
 * validation path is in {@code MappingControllerTest}.
 */
class MappingControllerCrudTest {

    private static final String TENANT = "tenantA";

    private MappingOrchestrationService orchestration;
    private MappingService mappingService;
    private MappingController controller;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        ContextService<UserCredentials> contextService = mock(ContextService.class);
        UserCredentials credentials = mock(UserCredentials.class);
        when(credentials.getTenant()).thenReturn(TENANT);
        when(contextService.getContext()).thenReturn(credentials);
        orchestration = mock(MappingOrchestrationService.class);
        mappingService = mock(MappingService.class);
        controller = new MappingController(orchestration, mappingService, contextService);
    }

    private static Mapping mapping(String id) {
        Mapping m = new Mapping();
        m.setId(id);
        m.setName("name-" + id);
        m.setDirection(Direction.INBOUND);
        return m;
    }

    private static int status(ResponseStatusException e) {
        return e.getStatusCode().value();
    }

    // ---- list / get ------------------------------------------------------------------------

    @Test
    void getMappingsFiltersByDirectionForCallersTenant() {
        List<Mapping> outbound = List.of(mapping("o1"));
        when(mappingService.getMappings(TENANT, Direction.OUTBOUND)).thenReturn(outbound);
        when(mappingService.getMappings(TENANT, null)).thenReturn(List.of(mapping("a"), mapping("b")));

        assertSame(outbound, controller.getMappings(Direction.OUTBOUND).getBody());
        assertEquals(2, controller.getMappings(null).getBody().size());
    }

    @Test
    void getMappingsFailureIs500() {
        when(mappingService.getMappings(TENANT, null)).thenThrow(new IllegalStateException("cache"));

        ResponseStatusException e = assertThrows(ResponseStatusException.class, () -> controller.getMappings(null));

        assertEquals(500, status(e));
        assertEquals("Failed to retrieve mappings: cache", e.getReason());
    }

    @Test
    void getVersionCountsFailureIs500() {
        when(mappingService.getVersionCounts(TENANT, null)).thenThrow(new IllegalStateException("x"));

        assertEquals(500, status(assertThrows(ResponseStatusException.class,
                () -> controller.getVersionCounts(null))));
    }

    @Test
    void getVersionCountsReturnsServiceResult() {
        List<MappingVersionCount> counts = List.of();
        when(mappingService.getVersionCounts(TENANT, Direction.INBOUND)).thenReturn(counts);

        assertSame(counts, controller.getVersionCounts(Direction.INBOUND).getBody());
    }

    @Test
    void getMappingReturnsItOr404OrWraps500() {
        Mapping m = mapping("m1");
        when(mappingService.getMapping(TENANT, "m1")).thenReturn(m);
        when(mappingService.getMapping(TENANT, "gone")).thenReturn(null);
        when(mappingService.getMapping(TENANT, "bad")).thenThrow(new IllegalStateException("boom"));

        assertSame(m, controller.getMapping("m1").getBody());
        ResponseStatusException notFound = assertThrows(ResponseStatusException.class,
                () -> controller.getMapping("gone"));
        assertEquals(404, status(notFound));
        assertEquals("Mapping with id gone not found", notFound.getReason());
        assertEquals(500, status(assertThrows(ResponseStatusException.class, () -> controller.getMapping("bad"))));
    }

    // ---- validate --------------------------------------------------------------------------

    @Test
    void validateMappingFailureIs500AndKeepsCause() {
        Mapping m = mapping("m1");
        IllegalStateException cause = new IllegalStateException("graal");
        when(mappingService.validateMapping(TENANT, m)).thenThrow(cause);

        ResponseStatusException e = assertThrows(ResponseStatusException.class,
                () -> controller.validateMapping(m));

        assertEquals(500, status(e));
        assertSame(cause, e.getCause());
    }

    // ---- create ----------------------------------------------------------------------------

    @Test
    void createMappingForcesInactiveReturns201AndNotifiesOrchestration() throws Exception {
        Mapping incoming = mapping("m1");
        incoming.setActive(true);
        Mapping created = mapping("m1");
        when(mappingService.createMapping(TENANT, incoming)).thenReturn(created);

        ResponseEntity<Mapping> res = controller.createMapping(incoming);

        assertEquals(HttpStatus.CREATED, res.getStatusCode());
        assertSame(created, res.getBody());
        assertFalse(incoming.getActive(), "a new mapping must never start active");
        verify(orchestration).onMappingCreated(TENANT, created);
    }

    @Test
    void createMappingMapsIllegalArgumentTo400AndOtherFailuresTo500() throws Exception {
        Mapping bad = mapping("bad");
        Mapping broken = mapping("broken");
        when(mappingService.createMapping(TENANT, bad)).thenThrow(new IllegalArgumentException("dup"));
        when(mappingService.createMapping(TENANT, broken)).thenThrow(new IllegalStateException("io"));

        ResponseStatusException e400 = assertThrows(ResponseStatusException.class,
                () -> controller.createMapping(bad));
        ResponseStatusException e500 = assertThrows(ResponseStatusException.class,
                () -> controller.createMapping(broken));

        assertEquals(400, status(e400));
        assertEquals("Invalid mapping data: dup", e400.getReason());
        assertEquals(500, status(e500));
        verify(orchestration, never()).onMappingCreated(anyString(), any());
    }

    // ---- update ----------------------------------------------------------------------------

    @Test
    void updateMappingTakesIdFromPathAndVersionBookkeepingFromStoredMapping() throws Exception {
        Mapping stored = mapping("m1");
        stored.setVersion("2.1.0");
        stored.setVersionNote("released");
        stored.setDraftDirty(true);
        when(mappingService.getMapping(TENANT, "m1")).thenReturn(stored);
        Mapping incoming = mapping("other-id");
        incoming.setVersion("9.9.9");
        incoming.setVersionNote("forged");
        incoming.setDraftDirty(false);
        Mapping updated = mapping("m1");
        when(mappingService.updateMapping(TENANT, incoming, false, false)).thenReturn(updated);

        ResponseEntity<Mapping> res = controller.updateMapping("m1", incoming);

        assertEquals(HttpStatus.OK, res.getStatusCode());
        assertSame(updated, res.getBody());
        assertEquals("m1", incoming.getId());
        assertEquals("2.1.0", incoming.getVersion());
        assertEquals("released", incoming.getVersionNote());
        assertTrue(incoming.isDraftDirty());
        verify(orchestration).onMappingUpdated(TENANT, updated);
    }

    @Test
    void updateMappingWithoutStoredMappingKeepsClientVersionFields() {
        when(mappingService.getMapping(TENANT, "m1")).thenReturn(null);
        Mapping incoming = mapping("m1");
        incoming.setVersion("3.0.0");
        when(mappingService.updateMapping(TENANT, incoming, false, false)).thenReturn(incoming);

        controller.updateMapping("m1", incoming);

        assertEquals("3.0.0", incoming.getVersion());
    }

    @Test
    void updateMappingErrorMapping() {
        Mapping active = mapping("a");
        Mapping bad = mapping("b");
        Mapping broken = mapping("c");
        when(mappingService.updateMapping(TENANT, active, false, false))
                .thenThrow(new IllegalStateException("mapping is active"));
        when(mappingService.updateMapping(TENANT, bad, false, false))
                .thenThrow(new IllegalArgumentException("topic"));
        when(mappingService.updateMapping(TENANT, broken, false, false))
                .thenThrow(new UnsupportedOperationException("io"));

        ResponseStatusException e406 = assertThrows(ResponseStatusException.class,
                () -> controller.updateMapping("a", active));
        assertEquals(406, status(e406));
        assertEquals("Cannot update mapping: mapping is active", e406.getReason());
        assertEquals(400, status(assertThrows(ResponseStatusException.class,
                () -> controller.updateMapping("b", bad))));
        assertEquals(500, status(assertThrows(ResponseStatusException.class,
                () -> controller.updateMapping("c", broken))));
    }

    @Test
    void updateMappingLetsValidationExceptionThrough() {
        Mapping m = mapping("m1");
        MappingValidationException ex = new MappingValidationException(
                List.of(ValidationError.Only_One_Multi_Level_Wildcard));
        when(mappingService.updateMapping(TENANT, m, false, false)).thenThrow(ex);

        assertSame(ex, assertThrows(MappingValidationException.class, () -> controller.updateMapping("m1", m)));
    }

    // ---- drafts ----------------------------------------------------------------------------

    @Test
    void getDraftErrorMapping() {
        when(mappingService.getDraftMapping(TENANT, "nf")).thenThrow(new IllegalArgumentException("unknown id"));
        when(mappingService.getDraftMapping(TENANT, "bad")).thenThrow(new IllegalStateException("x"));

        ResponseStatusException e404 = assertThrows(ResponseStatusException.class, () -> controller.getDraft("nf"));
        assertEquals(404, status(e404));
        assertEquals("unknown id", e404.getReason());
        assertEquals(500, status(assertThrows(ResponseStatusException.class, () -> controller.getDraft("bad"))));
    }

    @Test
    void saveDraftReturnsSavedDraftAndMapsErrors() {
        Mapping in = mapping("m1");
        Mapping saved = mapping("m1");
        when(mappingService.saveDraftMapping(TENANT, "m1", in)).thenReturn(saved);
        when(mappingService.saveDraftMapping(TENANT, "conflict", in)).thenThrow(new IllegalStateException("edited"));
        when(mappingService.saveDraftMapping(TENANT, "nf", in)).thenThrow(new IllegalArgumentException("nf"));
        when(mappingService.saveDraftMapping(TENANT, "err", in)).thenThrow(new RuntimeException("io"));

        assertSame(saved, controller.saveDraft("m1", in).getBody());
        assertEquals(409, status(assertThrows(ResponseStatusException.class, () -> controller.saveDraft("conflict", in))));
        assertEquals(404, status(assertThrows(ResponseStatusException.class, () -> controller.saveDraft("nf", in))));
        assertEquals(500, status(assertThrows(ResponseStatusException.class, () -> controller.saveDraft("err", in))));
    }

    @Test
    void deleteDraftReturns204AndMapsErrors() {
        ResponseEntity<Void> res = controller.deleteDraft("m1");

        assertEquals(HttpStatus.NO_CONTENT, res.getStatusCode());
        verify(mappingService).deleteDraftMapping(TENANT, "m1");

        org.mockito.Mockito.doThrow(new IllegalArgumentException("nf")).when(mappingService)
                .deleteDraftMapping(TENANT, "nf");
        org.mockito.Mockito.doThrow(new IllegalStateException("io")).when(mappingService)
                .deleteDraftMapping(TENANT, "err");
        assertEquals(404, status(assertThrows(ResponseStatusException.class, () -> controller.deleteDraft("nf"))));
        assertEquals(500, status(assertThrows(ResponseStatusException.class, () -> controller.deleteDraft("err"))));
    }

    // ---- publish ---------------------------------------------------------------------------

    @Test
    void publishDraftReturns201WithVersion() {
        MappingVersion mv = mock(MappingVersion.class);
        when(mappingService.publishDraft(TENANT, "m1", "1.1.0", "note")).thenReturn(mv);

        ResponseEntity<MappingVersion> res = controller.publishDraft("m1", "1.1.0", "note");

        assertEquals(HttpStatus.CREATED, res.getStatusCode());
        assertSame(mv, res.getBody());
    }

    @Test
    void publishDraftErrorMapping() {
        when(mappingService.publishDraft(TENANT, "m1", "1", null)).thenThrow(new IllegalStateException("no draft"));
        when(mappingService.publishDraft(TENANT, "m2", "1", null))
                .thenThrow(new IllegalArgumentException("Version 1 already exists"));
        when(mappingService.publishDraft(TENANT, "m3", "1", null)).thenThrow(new IllegalArgumentException("unknown"));
        when(mappingService.publishDraft(TENANT, "m4", "1", null)).thenThrow(new IllegalArgumentException((String) null));
        when(mappingService.publishDraft(TENANT, "m5", "1", null)).thenThrow(new RuntimeException("io"));

        assertEquals(409, status(assertThrows(ResponseStatusException.class, () -> controller.publishDraft("m1", "1", null))));
        assertEquals(409, status(assertThrows(ResponseStatusException.class, () -> controller.publishDraft("m2", "1", null))));
        assertEquals(404, status(assertThrows(ResponseStatusException.class, () -> controller.publishDraft("m3", "1", null))));
        assertEquals(404, status(assertThrows(ResponseStatusException.class, () -> controller.publishDraft("m4", "1", null))));
        assertEquals(500, status(assertThrows(ResponseStatusException.class, () -> controller.publishDraft("m5", "1", null))));
    }

    // ---- versions --------------------------------------------------------------------------

    @Test
    void getVersionsAndNotFoundMapping() {
        MappingVersion mv = mock(MappingVersion.class);
        when(mappingService.listVersions(TENANT, "m1")).thenReturn(List.of(mv));
        when(mappingService.listVersions(TENANT, "nf")).thenThrow(new IllegalArgumentException("nf"));

        assertEquals(List.of(mv), controller.getVersions("m1").getBody());
        assertEquals(404, status(assertThrows(ResponseStatusException.class, () -> controller.getVersions("nf"))));
    }

    @Test
    void suggestNextVersionsLabelsPatchMinorMajor() {
        when(mappingService.suggestNextVersions(TENANT, "m1")).thenReturn(new String[] { "1.0.1", "1.1.0", "2.0.0" });
        when(mappingService.suggestNextVersions(TENANT, "nf")).thenThrow(new IllegalArgumentException("nf"));

        Map<String, String> body = controller.suggestNextVersions("m1").getBody();

        assertEquals(Map.of("patch", "1.0.1", "minor", "1.1.0", "major", "2.0.0"), body);
        assertEquals(404, status(assertThrows(ResponseStatusException.class, () -> controller.suggestNextVersions("nf"))));
    }

    @Test
    void getVersionReturnsItOr404() {
        MappingVersion mv = mock(MappingVersion.class);
        when(mappingService.getVersion(TENANT, "m1", "1.0.0")).thenReturn(mv);
        when(mappingService.getVersion(TENANT, "m1", "9.9.9")).thenReturn(null);
        when(mappingService.getVersion(TENANT, "nf", "1.0.0")).thenThrow(new IllegalArgumentException("no mapping"));

        assertSame(mv, controller.getVersion("m1", "1.0.0").getBody());
        ResponseStatusException missing = assertThrows(ResponseStatusException.class,
                () -> controller.getVersion("m1", "9.9.9"));
        assertEquals(404, status(missing));
        assertEquals("Version 9.9.9 not found", missing.getReason());
        assertEquals(404, status(assertThrows(ResponseStatusException.class, () -> controller.getVersion("nf", "1.0.0"))));
    }

    @Test
    void updateVersionNoteNotFoundIs404() {
        when(mappingService.updateVersionNote(TENANT, "m1", "9", "n")).thenThrow(new IllegalArgumentException("nf"));

        assertEquals(404, status(assertThrows(ResponseStatusException.class,
                () -> controller.updateVersionNote("m1", "9", "n"))));
    }

    @Test
    void deleteVersionErrorMapping() {
        org.mockito.Mockito.doThrow(new IllegalStateException("active version")).when(mappingService)
                .deleteVersion(TENANT, "m1", "1.0.0");
        org.mockito.Mockito.doThrow(new IllegalArgumentException("nf")).when(mappingService)
                .deleteVersion(TENANT, "m1", "9.0.0");

        assertEquals(406, status(assertThrows(ResponseStatusException.class,
                () -> controller.deleteVersion("m1", "1.0.0"))));
        assertEquals(404, status(assertThrows(ResponseStatusException.class,
                () -> controller.deleteVersion("m1", "9.0.0"))));
    }

    // ---- delete ----------------------------------------------------------------------------

    @Test
    void deleteMappingReturnsIdAndNotifiesOrchestration() throws Exception {
        Mapping deleted = mapping("m1");
        when(mappingService.deleteMapping(TENANT, "m1")).thenReturn(deleted);

        ResponseEntity<String> res = controller.deleteMapping("m1");

        assertEquals(HttpStatus.OK, res.getStatusCode());
        assertEquals("m1", res.getBody());
        verify(orchestration).onMappingDeleted(TENANT, deleted);
    }

    @Test
    void deleteMappingNotFoundIs404AndNothingIsCleanedUp() throws Exception {
        when(mappingService.deleteMapping(TENANT, "gone")).thenReturn(null);

        ResponseStatusException e = assertThrows(ResponseStatusException.class, () -> controller.deleteMapping("gone"));

        assertEquals(404, status(e));
        verify(orchestration, never()).onMappingDeleted(anyString(), any());
    }

    @Test
    void deleteMappingErrorMapping() {
        when(mappingService.deleteMapping(TENANT, "active")).thenThrow(new IllegalStateException("is active"));
        when(mappingService.deleteMapping(TENANT, "err")).thenThrow(new RuntimeException("io"));

        ResponseStatusException e406 = assertThrows(ResponseStatusException.class,
                () -> controller.deleteMapping("active"));
        assertEquals(406, status(e406));
        assertEquals("Cannot delete mapping: is active", e406.getReason());
        assertEquals(500, status(assertThrows(ResponseStatusException.class, () -> controller.deleteMapping("err"))));
    }
}
