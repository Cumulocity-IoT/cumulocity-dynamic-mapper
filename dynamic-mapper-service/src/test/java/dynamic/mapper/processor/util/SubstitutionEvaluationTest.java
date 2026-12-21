/*
 * Copyright (c) 2022-2026 Cumulocity GmbH.
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package dynamic.mapper.processor.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import com.jayway.jsonpath.Configuration;
import com.jayway.jsonpath.DocumentContext;
import com.jayway.jsonpath.JsonPath;

import dynamic.mapper.model.Mapping;
import dynamic.mapper.model.RepairStrategy;
import dynamic.mapper.model.Substitution;
import dynamic.mapper.processor.model.SubstituteValue;
import dynamic.mapper.processor.model.SubstituteValue.TYPE;

class SubstitutionEvaluationTest {

    private static final String TENANT = "t1";

    private static Substitution substitution(RepairStrategy strategy, boolean expand) {
        return Substitution.builder().pathSource("src").pathTarget("tgt")
                .repairStrategy(strategy).expandArray(expand).build();
    }

    private static Mapping mapping() {
        return Mapping.builder().mappingTopic("device/+/data").build();
    }

    private static SubstituteValue process(List<SubstituteValue> cache, Object extracted, Substitution s) {
        SubstitutionEvaluation.processSubstitute(TENANT, cache, extracted, s, mapping());
        return cache.get(cache.size() - 1);
    }

    // ---- type classification ----

    @Test
    void stringIsTextual() {
        SubstituteValue v = process(new ArrayList<>(), "abc", substitution(RepairStrategy.DEFAULT, false));
        assertEquals(TYPE.TEXTUAL, v.getType());
        assertEquals("abc", v.getValue());
    }

    @Test
    void emptyStringIsStillTextualNotMissing() {
        SubstituteValue v = process(new ArrayList<>(), "", substitution(RepairStrategy.DEFAULT, false));
        assertEquals(TYPE.TEXTUAL, v.getType());
        assertEquals("", v.getValue());
    }

    @Test
    void allNumberKindsAreNumber() {
        for (Object n : new Object[] { 1, 2L, 3.5d, 4.5f, new BigDecimal("5.5") }) {
            SubstituteValue v = process(new ArrayList<>(), n, substitution(RepairStrategy.DEFAULT, false));
            assertEquals(TYPE.NUMBER, v.getType(), "type of " + n.getClass());
            assertEquals(n, v.getValue());
        }
    }

    @Test
    void booleanIsBoolean() {
        SubstituteValue v = process(new ArrayList<>(), Boolean.FALSE, substitution(RepairStrategy.DEFAULT, false));
        assertEquals(TYPE.BOOLEAN, v.getType());
        assertEquals(Boolean.FALSE, v.getValue());
    }

    @Test
    void listAndSetAreArray_emptyIncluded() {
        assertEquals(TYPE.ARRAY, process(new ArrayList<>(), List.of(1, 2), substitution(RepairStrategy.DEFAULT, false)).getType());
        assertEquals(TYPE.ARRAY, process(new ArrayList<>(), Set.of("a"), substitution(RepairStrategy.DEFAULT, false)).getType());
        assertEquals(TYPE.ARRAY, process(new ArrayList<>(), List.of(), substitution(RepairStrategy.DEFAULT, false)).getType());
    }

    @Test
    void mapAndArbitraryObjectAreObject() {
        assertEquals(TYPE.OBJECT, process(new ArrayList<>(), Map.of("a", 1), substitution(RepairStrategy.DEFAULT, false)).getType());
        assertEquals(TYPE.OBJECT, process(new ArrayList<>(), new Object(), substitution(RepairStrategy.DEFAULT, false)).getType());
    }

    @Test
    void javaArraysAreTreatedAsJsonArrays() {
        SubstituteValue strings = process(new ArrayList<>(), new String[] { "a", "b" }, substitution(RepairStrategy.DEFAULT, false));
        assertEquals(TYPE.ARRAY, strings.getType());
        assertEquals(List.of("a", "b"), strings.getValue());
        SubstituteValue ints = process(new ArrayList<>(), new int[] { 1, 2 }, substitution(RepairStrategy.DEFAULT, false));
        assertEquals(TYPE.ARRAY, ints.getType(), "primitive arrays too");
        assertEquals(List.of(1, 2), ints.getValue());
    }

    @Test
    void normalizeArrayLeavesEverythingElseUnchanged() {
        List<String> list = List.of("x");
        assertSame(list, SubstitutionEvaluation.normalizeArray(list));
        assertEquals(null, SubstitutionEvaluation.normalizeArray(null));
        assertEquals("s", SubstitutionEvaluation.normalizeArray("s"));
    }

    // ---- null / missing value, per repair strategy ----

    @ParameterizedTest
    @EnumSource(RepairStrategy.class)
    void nullValueBecomesIgnoreTypeAndKeepsStrategyAndExpandFlag(RepairStrategy strategy) {
        SubstituteValue v = process(new ArrayList<>(), null, substitution(strategy, true));
        assertEquals(TYPE.IGNORE, v.getType());
        assertEquals(null, v.getValue());
        assertEquals(strategy, v.getRepairStrategy());
        assertEquals(Boolean.TRUE, v.getExpandArray());
    }

    @ParameterizedTest
    @EnumSource(RepairStrategy.class)
    void presentValueCarriesStrategyAndExpandFlagUnchanged(RepairStrategy strategy) {
        SubstituteValue v = process(new ArrayList<>(), "x", substitution(strategy, false));
        assertEquals(strategy, v.getRepairStrategy());
        assertEquals(Boolean.FALSE, v.getExpandArray());
        assertEquals("x", v.getValue());
    }

    @Test
    void arrayIsStoredAsIsEvenForFirstAndLastStrategies() {
        // The reduction to first/last is done by the extraction processor, not here.
        List<Integer> arr = List.of(1, 2, 3);
        SubstituteValue first = process(new ArrayList<>(), arr, substitution(RepairStrategy.USE_FIRST_VALUE_OF_ARRAY, false));
        SubstituteValue last = process(new ArrayList<>(), arr, substitution(RepairStrategy.USE_LAST_VALUE_OF_ARRAY, false));
        assertSame(arr, first.getValue());
        assertSame(arr, last.getValue());
        assertEquals(TYPE.ARRAY, first.getType());
    }

    // ---- cache list mutation ----

    @Test
    void appendsToExistingEntryWithoutTouchingEarlierOnes() {
        List<SubstituteValue> cache = new ArrayList<>();
        SubstituteValue first = process(cache, "a", substitution(RepairStrategy.DEFAULT, true));
        process(cache, 2, substitution(RepairStrategy.DEFAULT, true));
        process(cache, null, substitution(RepairStrategy.DEFAULT, true));
        assertEquals(3, cache.size());
        assertSame(first, cache.get(0));
        assertEquals(List.of(TYPE.TEXTUAL, TYPE.NUMBER, TYPE.IGNORE),
                cache.stream().map(SubstituteValue::getType).toList());
    }

    @Test
    void nullRepairStrategyOnSubstitutionIsPropagatedAsNull() {
        // a Substitution whose strategy was explicitly nulled still propagates (null) - no validation here
        Substitution s = substitution(RepairStrategy.DEFAULT, false);
        s.setRepairStrategy(null);
        SubstituteValue v = process(new ArrayList<>(), "x", s);
        assertEquals(null, v.getRepairStrategy());
    }

    @Test
    void nullExpandArrayOnSubstitutionMeansDoNotExpand() {
        // expandArray is a Boolean that can be set to null explicitly; that is "do not expand", not a crash.
        Substitution s = substitution(RepairStrategy.DEFAULT, false);
        s.setExpandArray(null);
        assertEquals(Boolean.FALSE, s.getExpandArray());
        SubstituteValue v = process(new ArrayList<>(), "x", s);
        assertEquals(TYPE.TEXTUAL, v.getType());
        assertEquals(Boolean.FALSE, v.getExpandArray());
    }

    // ---- predicates ----

    @Test
    void predicatesAreFalseForNullAndExclusive() {
        assertFalse(SubstitutionEvaluation.isTextual(null));
        assertFalse(SubstitutionEvaluation.isNumber(null));
        assertFalse(SubstitutionEvaluation.isArray(null));
        assertFalse(SubstitutionEvaluation.isBoolean(null));
        assertTrue(SubstitutionEvaluation.isArray(List.of()));
        assertFalse(SubstitutionEvaluation.isArray(Map.of()));
        assertFalse(SubstitutionEvaluation.isNumber("1"));
        assertFalse(SubstitutionEvaluation.isBoolean("true"));
        assertFalse(SubstitutionEvaluation.isTextual('c'));
    }

    // ---- addNestedValue ----

    private static DocumentContext doc(String json) {
        return JsonPath.using(Configuration.defaultConfiguration()).parse(json);
    }

    @Test
    void addNestedValueCreatesMissingParents() {
        DocumentContext d = doc("{}");
        SubstitutionEvaluation.addNestedValue(d, "a.b.c", 7);
        assertEquals(7, (int) d.read("$.a.b.c"));
    }

    @Test
    void addNestedValueKeepsSiblingsAndOverwritesLeaf() {
        DocumentContext d = doc("{\"a\":{\"keep\":1,\"b\":{\"c\":\"old\"}}}");
        SubstitutionEvaluation.addNestedValue(d, "a.b.c", "new");
        assertEquals("new", d.read("$.a.b.c"));
        assertEquals(1, (int) d.read("$.a.keep"));
    }

    @Test
    void addNestedValueSingleSegmentSetsTopLevel() {
        DocumentContext d = doc("{}");
        SubstitutionEvaluation.addNestedValue(d, "x", "v");
        assertEquals("v", d.read("$.x"));
    }

    @Test
    void addNestedValueFinalArrayIndexPadsWithNulls() {
        DocumentContext d = doc("{}");
        SubstitutionEvaluation.addNestedValue(d, "items[2]", "z");
        List<Object> items = d.read("$.items");
        assertEquals(3, items.size());
        assertEquals(null, items.get(0));
        assertEquals(null, items.get(1));
        assertEquals("z", items.get(2));
    }

    @Test
    void addNestedValueIntermediateArrayIndexCreatesObjectElement() {
        DocumentContext d = doc("{}");
        SubstitutionEvaluation.addNestedValue(d, "list[1].name", "n");
        List<Object> list = d.read("$.list");
        assertEquals(2, list.size());
        assertEquals(null, list.get(0));
        assertEquals("n", d.read("$.list[1].name"));
    }

    @Test
    void addNestedValueIntermediateArrayIndexKeepsTheExistingElement() {
        // Descending through an existing array element keeps its other fields (as it does for a
        // regular property); only the target field is set.
        DocumentContext d = doc("{\"list\":[{\"a\":1},{\"a\":2,\"b\":3}]}");
        SubstitutionEvaluation.addNestedValue(d, "list[1].name", "n");
        Map<String, Object> el = d.read("$.list[1]");
        assertEquals(Set.of("a", "b", "name"), el.keySet());
        assertEquals(2, el.get("a"));
        assertEquals(3, el.get("b"));
        assertEquals("n", el.get("name"));
        assertEquals(1, ((Map<String, Object>) d.read("$.list[0]")).get("a"), "other elements are untouched");
    }

    @Test
    void addNestedValueIntermediateArrayIndexCreatesAnObjectWhereNoneExists() {
        DocumentContext d = doc("{}");
        SubstitutionEvaluation.addNestedValue(d, "list[1].name", "n");
        assertEquals(null, ((List<?>) d.read("$.list")).get(0), "padding element stays null");
        Map<String, Object> el = d.read("$.list[1]");
        assertEquals(Set.of("name"), el.keySet());
    }

    @Test
    void addNestedValueNonNumericIndexFails() {
        DocumentContext d = doc("{}");
        assertThrows(NumberFormatException.class,
                () -> SubstitutionEvaluation.addNestedValue(d, "items[x]", 1));
    }
}
