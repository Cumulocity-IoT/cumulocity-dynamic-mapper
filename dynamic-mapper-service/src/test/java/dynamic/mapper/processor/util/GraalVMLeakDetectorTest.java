/*
 * Copyright (c) 2022-2026 Cumulocity GmbH.
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package dynamic.mapper.processor.util;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.graalvm.polyglot.Value;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import dynamic.mapper.processor.inbound.processor.GraalValueFixtures;

/**
 * The detector is a stateless static scanner for polyglot {@code Value} references (it does not
 * track context open/close; that is {@code ProcessingContext}'s job). Tests use real Values.
 */
class GraalVMLeakDetectorTest {

    private GraalValueFixtures js;

    @BeforeEach
    void setUp() {
        js = new GraalValueFixtures();
    }

    @AfterEach
    void tearDown() {
        js.close();
    }

    // ---- containsGraalVMValues ----

    @Test
    void plainJavaValuesAreClean() {
        assertFalse(GraalVMLeakDetector.containsGraalVMValues(null));
        assertFalse(GraalVMLeakDetector.containsGraalVMValues("text"));
        assertFalse(GraalVMLeakDetector.containsGraalVMValues(42));
        assertFalse(GraalVMLeakDetector.containsGraalVMValues(List.of()));
        assertFalse(GraalVMLeakDetector.containsGraalVMValues(Map.of("a", List.of(1, Map.of("b", "c")))));
    }

    @Test
    void directValueIsDetected() {
        assertTrue(GraalVMLeakDetector.containsGraalVMValues(js.eval("({a: 1})")));
    }

    @Test
    void primitiveWrappedInValueIsStillAValue() {
        // A JS number is still a polyglot Value object even though it converts to a Java number.
        assertTrue(GraalVMLeakDetector.containsGraalVMValues(js.eval("1")));
    }

    @Test
    void valueNestedInListAtAnyDepthIsDetected() {
        Value v = js.eval("'x'");
        assertTrue(GraalVMLeakDetector.containsGraalVMValues(List.of(1, List.of(2, List.of(v)))));
    }

    @Test
    void valueAsMapValueOrMapKeyIsDetected() {
        Value v = js.eval("'x'");
        assertTrue(GraalVMLeakDetector.containsGraalVMValues(Map.of("k", Map.of("deep", v))));
        Map<Object, Object> keyed = new HashMap<>();
        keyed.put(v, "val");
        assertTrue(GraalVMLeakDetector.containsGraalVMValues(keyed));
    }

    // ---- validateNoGraalVMValues ----

    @Test
    void validateAcceptsCleanGraphsAndNull() {
        assertDoesNotThrow(() -> GraalVMLeakDetector.validateNoGraalVMValues(null, "ctx"));
        assertDoesNotThrow(() -> GraalVMLeakDetector.validateNoGraalVMValues(
                Map.of("a", List.of("x", 1)), "ctx"));
    }

    @Test
    void validateThrowsForDirectValueWithContextInMessage() {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> GraalVMLeakDetector.validateNoGraalVMValues(js.eval("1"), "my-site"));
        assertTrue(e.getMessage().contains("MEMORY LEAK DETECTED"));
        assertTrue(e.getMessage().contains("in my-site."), e.getMessage());
        assertTrue(e.getMessage().contains("org.graalvm.polyglot.Value"));
    }

    @Test
    void validateReportsWhereInTheGraphTheLeakWas() {
        Value v = js.eval("1");
        IllegalStateException inList = assertThrows(IllegalStateException.class,
                () -> GraalVMLeakDetector.validateNoGraalVMValues(List.of("ok", v), "site"));
        assertTrue(inList.getMessage().contains("site (collection element)"), inList.getMessage());

        IllegalStateException inMapValue = assertThrows(IllegalStateException.class,
                () -> GraalVMLeakDetector.validateNoGraalVMValues(Map.of("k", v), "site"));
        assertTrue(inMapValue.getMessage().contains("site (map value)"), inMapValue.getMessage());

        Map<Object, Object> keyed = new HashMap<>();
        keyed.put(v, "x");
        IllegalStateException inMapKey = assertThrows(IllegalStateException.class,
                () -> GraalVMLeakDetector.validateNoGraalVMValues(keyed, "site"));
        assertTrue(inMapKey.getMessage().contains("site (map key)"), inMapKey.getMessage());

        IllegalStateException nested = assertThrows(IllegalStateException.class,
                () -> GraalVMLeakDetector.validateNoGraalVMValues(Map.of("k", List.of(v)), "site"));
        assertTrue(nested.getMessage().contains("site (map value) (collection element)"), nested.getMessage());
    }

    @Test
    void validateAndContainsAgree() {
        Value v = js.eval("1");
        List<Object> graphs = List.of(List.of(), Map.of("a", "b"), List.of(v), Map.of("a", Map.of("b", v)), Set.of("s"));
        for (Object g : graphs) {
            boolean contains = GraalVMLeakDetector.containsGraalVMValues(g);
            boolean throwsOnValidate = false;
            try {
                GraalVMLeakDetector.validateNoGraalVMValues(g, "c");
            } catch (IllegalStateException e) {
                throwsOnValidate = true;
            }
            assertEquals(contains, throwsOnValidate, g.toString());
        }
    }

    @Test
    void detectorDoesNotMutateTheInspectedGraph() {
        List<Object> inner = new ArrayList<>(List.of("a", "b"));
        Map<String, Object> graph = new HashMap<>(Map.of("l", inner));
        GraalVMLeakDetector.containsGraalVMValues(graph);
        GraalVMLeakDetector.validateNoGraalVMValues(graph, "c");
        assertEquals(List.of("a", "b"), inner);
        assertEquals(1, graph.size());
    }

    @Test
    void selfReferencingStructuresTerminateInsteadOfOverflowingTheStack() {
        List<Object> cyclic = new ArrayList<>();
        cyclic.add(cyclic);
        assertFalse(GraalVMLeakDetector.containsGraalVMValues(cyclic));
        GraalVMLeakDetector.validateNoGraalVMValues(cyclic, "c"); // must not throw or overflow

        Map<String, Object> cyclicMap = new HashMap<>();
        cyclicMap.put("self", cyclicMap);
        assertFalse(GraalVMLeakDetector.containsGraalVMValues(cyclicMap));
        GraalVMLeakDetector.validateNoGraalVMValues(cyclicMap, "c");
    }

    @Test
    void aLeakInsideACyclicStructureIsStillFound() throws Exception {
        try (org.graalvm.polyglot.Context ctx = org.graalvm.polyglot.Context.newBuilder("js").build()) {
            org.graalvm.polyglot.Value leaked = ctx.eval("js", "({a:1})");
            List<Object> cyclic = new ArrayList<>();
            cyclic.add(cyclic);
            cyclic.add(leaked);
            assertTrue(GraalVMLeakDetector.containsGraalVMValues(cyclic));
            assertThrows(IllegalStateException.class, () -> GraalVMLeakDetector.validateNoGraalVMValues(cyclic, "c"));
        }
    }

    // ---- concurrency: the detector holds no state, so parallel use must be consistent ----

    @Test
    void parallelCallsOnSharedCleanGraphAreConsistent() throws Exception {
        Map<String, Object> shared = new HashMap<>();
        for (int i = 0; i < 200; i++) {
            shared.put("k" + i, List.of(i, "v" + i));
        }
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            CountDownLatch ready = new CountDownLatch(threads);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<Set<Boolean>>> futures = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                futures.add(pool.submit(() -> {
                    Set<Boolean> seen = new HashSet<>();
                    ready.countDown();
                    go.await();
                    for (int i = 0; i < 200; i++) {
                        seen.add(GraalVMLeakDetector.containsGraalVMValues(shared));
                        GraalVMLeakDetector.validateNoGraalVMValues(shared, "p");
                    }
                    return seen;
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            go.countDown();
            for (Future<Set<Boolean>> f : futures) {
                assertEquals(Set.of(false), f.get(30, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdownNow();
        }
    }
}
