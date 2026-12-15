/*
 * Copyright (c) 2022-2026 Cumulocity GmbH.
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package dynamic.mapper.processor.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

class DeviceContextTest {

    private static DeviceContext full() {
        return DeviceContext.builder()
                .sourceId("123").externalId("ext-1").deviceName("Pump").deviceType("c8y_Pump")
                .deviceFragments(Map.of("frag", Map.of("a", 1)))
                .deviceGroups(List.of("line 1"))
                .alarm("A1").alarm("A2")
                .build();
    }

    @Test
    void emptyBuilderHasNullIdentityAndEmptyAlarms() {
        DeviceContext d = DeviceContext.builder().build();
        assertNull(d.getSourceId());
        assertNull(d.getExternalId());
        assertNull(d.getDeviceName());
        assertNull(d.getDeviceType());
        assertNull(d.getDeviceFragments());
        assertNull(d.getDeviceGroups());
        assertEquals(Set.of(), d.getAlarms());
        assertFalse(d.hasAlarms());
        assertFalse(d.hasCompleteIdentification());
    }

    @Test
    void completeIdentificationNeedsBothNonEmptyIds() {
        assertTrue(DeviceContext.builder().sourceId("1").externalId("e").build().hasCompleteIdentification());
        assertFalse(DeviceContext.builder().sourceId("1").build().hasCompleteIdentification());
        assertFalse(DeviceContext.builder().externalId("e").build().hasCompleteIdentification());
        assertFalse(DeviceContext.builder().sourceId("").externalId("e").build().hasCompleteIdentification());
        assertFalse(DeviceContext.builder().sourceId("1").externalId("").build().hasCompleteIdentification());
    }

    @Test
    void whitespaceOnlyIdCountsAsPresent() {
        // pinned: only null/empty are rejected, blank is accepted
        assertTrue(DeviceContext.builder().sourceId(" ").externalId(" ").build().hasCompleteIdentification());
    }

    @Test
    void withMethodsReturnNewInstanceAndLeaveOriginalUntouched() {
        DeviceContext original = full();
        DeviceContext changed = original.withSourceId("999").withExternalId("e2").withDeviceName("N")
                .withDeviceType("T").withDeviceGroups(List.of("g")).withDeviceFragments(Map.of("x", 1));
        assertNotSame(original, changed);
        assertEquals("123", original.getSourceId());
        assertEquals("ext-1", original.getExternalId());
        assertEquals("Pump", original.getDeviceName());
        assertEquals("c8y_Pump", original.getDeviceType());
        assertEquals(List.of("line 1"), original.getDeviceGroups());
        assertEquals("999", changed.getSourceId());
        assertEquals("e2", changed.getExternalId());
        assertEquals("N", changed.getDeviceName());
        assertEquals("T", changed.getDeviceType());
        assertEquals(List.of("g"), changed.getDeviceGroups());
        assertEquals(Map.of("x", 1), changed.getDeviceFragments());
        assertEquals(Set.of("A1", "A2"), changed.getAlarms(), "with* must preserve alarms");
    }

    @Test
    void eachWithMethodChangesOnlyItsOwnField() {
        DeviceContext o = full();
        assertEquals(o.toBuilder().sourceId("s").build(), o.withSourceId("s"));
        assertEquals(o.toBuilder().externalId("e").build(), o.withExternalId("e"));
        assertEquals(o.toBuilder().deviceName("n").build(), o.withDeviceName("n"));
        assertEquals(o.toBuilder().deviceType("t").build(), o.withDeviceType("t"));
        assertEquals("ext-1", o.withSourceId("s").getExternalId());
        assertEquals("123", o.withExternalId("e").getSourceId());
    }

    @Test
    void withAlarmAddsWithoutMutatingOriginal() {
        DeviceContext o = DeviceContext.builder().alarm("A1").build();
        DeviceContext n = o.withAlarm("A2");
        assertEquals(Set.of("A1"), o.getAlarms());
        assertEquals(Set.of("A1", "A2"), n.getAlarms());
        assertTrue(n.hasAlarms());
    }

    @Test
    void withAlarmOnEmptyContextAndDuplicate() {
        DeviceContext n = DeviceContext.builder().build().withAlarm("A");
        assertEquals(Set.of("A"), n.getAlarms());
        assertEquals(Set.of("A"), n.withAlarm("A").getAlarms());
    }

    @Test
    void alarmsViewIsReadOnly() {
        DeviceContext d = full();
        assertThrows(UnsupportedOperationException.class, () -> d.getAlarms().add("x"));
        assertThrows(UnsupportedOperationException.class, () -> d.withAlarm("B").getAlarms().remove("B"));
        assertThrows(UnsupportedOperationException.class, () -> DeviceContext.builder().build().getAlarms().add("x"));
    }

    @Test
    void builderCopiesAlarmsSoLaterSourceChangesAreNotVisible() {
        Set<String> source = new HashSet<>(Set.of("A"));
        DeviceContext d = DeviceContext.builder().alarms(source).build();
        source.add("B");
        assertEquals(Set.of("A"), d.getAlarms());
    }

    @Test
    void equalityIsValueBased() {
        assertEquals(full(), full());
        assertEquals(full().hashCode(), full().hashCode());
        assertFalse(full().equals(full().withAlarm("A3")));
    }

    @Test
    void fragmentsAndGroupsAreDefensivelyCopiedAndUnmodifiable() {
        Map<String, Object> fragments = new HashMap<>();
        fragments.put("early", 1);
        List<String> groups = new ArrayList<>(List.of("g1"));
        DeviceContext d = DeviceContext.builder().deviceFragments(fragments).deviceGroups(groups).build();

        fragments.put("late", 2);
        groups.add("g2");

        assertEquals(Map.of("early", 1), d.getDeviceFragments(), "later changes to the source map are not visible");
        assertEquals(List.of("g1"), d.getDeviceGroups(), "later changes to the source list are not visible");
        assertThrows(UnsupportedOperationException.class, () -> d.getDeviceFragments().put("x", 1));
        assertThrows(UnsupportedOperationException.class, () -> d.getDeviceGroups().add("x"));
    }

    @Test
    void nullFragmentsAndGroupsStayNullAndSurviveToBuilder() {
        DeviceContext empty = DeviceContext.builder().build();
        assertNull(empty.getDeviceFragments());
        assertNull(empty.getDeviceGroups());

        DeviceContext d = DeviceContext.builder().deviceFragments(Map.of("a", 1)).deviceGroups(List.of("g")).build();
        DeviceContext copy = d.toBuilder().sourceId("s").build();
        assertEquals(Map.of("a", 1), copy.getDeviceFragments());
        assertEquals(List.of("g"), copy.getDeviceGroups());
    }

    // ---- snapshot semantics when built by ProcessingContext ----

    @Test
    void processingContextProjectionIsASnapshot() throws Exception {
        try (ProcessingContext<Object> ctx = ProcessingContext.<Object>builder().tenant("t").build()) {
            ctx.setSourceId("42");
            ctx.setExternalId("ext");
            ctx.setDeviceName("n");
            ctx.setDeviceType("ty");
            ctx.setDeviceGroups(List.of("g"));
            ctx.getAlarms().add("A1");

            DeviceContext snap = ctx.getDeviceContext();
            assertEquals("42", snap.getSourceId());
            assertEquals("ext", snap.getExternalId());
            assertEquals("n", snap.getDeviceName());
            assertEquals("ty", snap.getDeviceType());
            assertEquals(List.of("g"), snap.getDeviceGroups());
            assertEquals(Set.of("A1"), snap.getAlarms());

            // later changes to the mutable owner are not reflected ...
            ctx.setSourceId("43");
            ctx.getAlarms().add("A2");
            assertEquals("42", snap.getSourceId());
            assertEquals(Set.of("A1"), snap.getAlarms());
            // ... and changes on the projection do not flow back
            snap.withSourceId("99");
            snap.withAlarm("A3");
            assertEquals("43", ctx.getSourceId());
            assertEquals(Set.of("A1", "A2"), ctx.getAlarms());
            // a fresh projection sees the new state
            assertEquals("43", ctx.getDeviceContext().getSourceId());
            assertEquals(Set.of("A1", "A2"), ctx.getDeviceContext().getAlarms());
        }
    }

    @Test
    void processingContextWithoutDeviceDataProjectsEmptyContext() throws Exception {
        try (ProcessingContext<Object> ctx = ProcessingContext.<Object>builder().tenant("t").build()) {
            DeviceContext d = ctx.getDeviceContext();
            assertNull(d.getSourceId());
            assertNull(d.getExternalId());
            assertFalse(d.hasAlarms());
            assertFalse(d.hasCompleteIdentification());
        }
    }
}
