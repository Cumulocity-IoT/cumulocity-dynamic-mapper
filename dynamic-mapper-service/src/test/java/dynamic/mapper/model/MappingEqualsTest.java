/*
 * Copyright (c) 2022-2026 Cumulocity GmbH.
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package dynamic.mapper.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

class MappingEqualsTest {

    private static Mapping mapping(String id) {
        return Mapping.builder().id(id).build();
    }

    @Test
    void mappingsWithTheSameIdAreEqual() {
        assertEquals(mapping("a"), mapping("a"));
    }

    @Test
    void mappingsWithDifferentIdsAreNotEqual() {
        assertNotEquals(mapping("a"), mapping("b"));
    }

    @Test
    void aMappingWithoutIdEqualsOnlyItselfAndDoesNotThrow() {
        Mapping unsaved = mapping(null);

        assertTrue(unsaved.equals(unsaved));
        assertFalse(unsaved.equals(mapping(null)));
        assertFalse(unsaved.equals(mapping("a")));
        assertFalse(mapping("a").equals(unsaved));
    }

    @Test
    void aMappingIsNeverEqualToNullOrToAnotherType() {
        assertFalse(mapping("a").equals(null));
        assertFalse(mapping("a").equals("a"));
    }

    @Test
    void listLookupsByEqualityWorkWithUnsavedMappingsInTheList() {
        // List.contains/remove call equals: an unsaved mapping in the list must not break the lookup
        List<Mapping> list = new ArrayList<>(List.of(mapping(null), mapping("a")));

        assertTrue(list.contains(mapping("a")));
        assertEquals(1, list.indexOf(mapping("a")));
        assertFalse(list.contains(mapping("zzz")));
    }
}
