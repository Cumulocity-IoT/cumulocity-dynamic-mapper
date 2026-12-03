/*
 * Copyright (c) 2022-2026 Cumulocity GmbH.
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package dynamic.mapper.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import dynamic.mapper.configuration.ServiceConfiguration;
import dynamic.mapper.mapping.MappingService;
import dynamic.mapper.model.Mapping;
import dynamic.mapper.model.RepairStrategy;
import dynamic.mapper.model.Substitution;
import dynamic.mapper.model.status.MappingStatus;
import dynamic.mapper.processor.model.SubstituteValue;
import dynamic.mapper.processor.model.SubstituteValue.TYPE;
import dynamic.mapper.processor.runtime.ProcessingContext;

/**
 * Behaviour of {@link AbstractJSONataExtractionProcessor} through a minimal concrete subclass.
 */
class AbstractJSONataExtractionProcessorTest {

    private static final String TENANT = "t1";

    private MappingService mappingService;
    private ServiceConfiguration config;
    private MappingStatus status;
    private Mapping mapping;
    private boolean postProcessed;
    private ProcessingException postProcessFailure;

    private final class TestProcessor extends AbstractJSONataExtractionProcessor {
        TestProcessor(MappingService service) {
            super(service);
        }

        @Override
        protected void postProcessSubstitutions(ProcessingContext<?> context) throws ProcessingException {
            postProcessed = true;
            if (postProcessFailure != null) {
                throw postProcessFailure;
            }
        }
    }

    private TestProcessor processor;
    private ProcessingContext<Object> ctx;

    @BeforeEach
    void setUp() {
        mappingService = mock(MappingService.class);
        config = new ServiceConfiguration();
        mapping = Mapping.builder().id("m1").identifier("m1").name("My mapping").debug(false)
                .mappingTopic("t/#").build();
        status = new MappingStatus("m1", "My mapping", "m1", null, "t/#", null, 0L, 0L, 0L, null);
        when(mappingService.getMappingStatus(TENANT, mapping)).thenReturn(status);
        processor = new TestProcessor(mappingService);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (ctx != null) {
            ctx.close();
        }
    }

    private static Substitution sub(String source, String target, RepairStrategy strategy, boolean expand) {
        return Substitution.builder().pathSource(source).pathTarget(target)
                .repairStrategy(strategy).expandArray(expand).build();
    }

    private ProcessingContext<Object> context(Object payload, Substitution... subs) {
        mapping.setSubstitutions(subs);
        ctx = ProcessingContext.<Object>builder().tenant(TENANT).mapping(mapping)
                .serviceConfiguration(config).payload(payload).build();
        return ctx;
    }

    private static List<Object> values(List<SubstituteValue> l) {
        return l.stream().map(SubstituteValue::getValue).toList();
    }

    // ---- expandArray ----

    @Test
    void expandArrayFansOutOneEntryPerElementInOrder() throws Exception {
        context(Map.of("v", List.of(1, "two", true)), sub("v", "out", RepairStrategy.DEFAULT, true));
        processor.extractFromSource(ctx);
        List<SubstituteValue> entry = ctx.getFromProcessingCache("out");
        assertEquals(List.of(1, "two", true), values(entry));
        assertEquals(List.of(TYPE.NUMBER, TYPE.TEXTUAL, TYPE.BOOLEAN), entry.stream().map(SubstituteValue::getType).toList());
        assertTrue(entry.stream().allMatch(e -> e.getExpandArray()));
        assertTrue(ctx.getWarnings().isEmpty());
    }

    @Test
    void expandArrayOnEmptyArrayWarnsAndBehavesLikeMissingValue() throws Exception {
        context(Map.of("v", List.of()), sub("v", "out", RepairStrategy.REMOVE_IF_MISSING_OR_NULL, true));
        processor.extractFromSource(ctx);
        List<SubstituteValue> entry = ctx.getFromProcessingCache("out");
        assertEquals(1, entry.size());
        assertNull(entry.get(0).getValue());
        assertEquals(TYPE.IGNORE, entry.get(0).getType());
        assertEquals(RepairStrategy.REMOVE_IF_MISSING_OR_NULL, entry.get(0).getRepairStrategy());
        assertEquals(1, ctx.getWarnings().size());
        String w = ctx.getWarnings().get(0);
        assertTrue(w.contains("'v'") && w.contains("'out'") && w.contains("empty array"), w);
    }

    @Test
    void expandArrayOnScalarProducesSingleEntryWithoutWarning() throws Exception {
        context(Map.of("v", "x"), sub("v", "out", RepairStrategy.DEFAULT, true));
        processor.extractFromSource(ctx);
        assertEquals(List.of("x"), values(ctx.getFromProcessingCache("out")));
        assertTrue(ctx.getWarnings().isEmpty());
    }

    @Test
    void expandArrayOnMissingSourceYieldsOneIgnoredValueNotAFanOut() throws Exception {
        context(Map.of("other", 1), sub("v", "out", RepairStrategy.DEFAULT, true));
        processor.extractFromSource(ctx);
        List<SubstituteValue> entry = ctx.getFromProcessingCache("out");
        assertEquals(1, entry.size());
        assertEquals(TYPE.IGNORE, entry.get(0).getType());
        assertTrue(ctx.getWarnings().isEmpty(), "a missing path is not a warning on the context");
        assertTrue(ctx.getErrors().isEmpty());
    }

    @Test
    void notExpandedArrayIsKeptWholeWithDefaultStrategy() throws Exception {
        context(Map.of("v", List.of(1, 2, 3)), sub("v", "out", RepairStrategy.DEFAULT, false));
        processor.extractFromSource(ctx);
        List<SubstituteValue> entry = ctx.getFromProcessingCache("out");
        assertEquals(1, entry.size());
        assertEquals(TYPE.ARRAY, entry.get(0).getType());
        assertEquals(List.of(1, 2, 3), entry.get(0).getValue());
    }

    @Test
    void notExpandedEmptyArrayIsKeptAsEmptyArrayWithoutWarning() throws Exception {
        context(Map.of("v", List.of()), sub("v", "out", RepairStrategy.DEFAULT, false));
        processor.extractFromSource(ctx);
        List<SubstituteValue> entry = ctx.getFromProcessingCache("out");
        assertEquals(TYPE.ARRAY, entry.get(0).getType());
        assertEquals(List.of(), entry.get(0).getValue());
        assertTrue(ctx.getWarnings().isEmpty());
    }

    // ---- USE_FIRST / USE_LAST ----

    @Test
    void useFirstAndLastValueReduceArrayToScalar() throws Exception {
        context(Map.of("v", List.of("a", "b", "c")),
                sub("v", "first", RepairStrategy.USE_FIRST_VALUE_OF_ARRAY, false),
                sub("v", "last", RepairStrategy.USE_LAST_VALUE_OF_ARRAY, false));
        processor.extractFromSource(ctx);
        SubstituteValue first = ctx.getFromProcessingCache("first").get(0);
        SubstituteValue last = ctx.getFromProcessingCache("last").get(0);
        assertEquals("a", first.getValue());
        assertEquals(TYPE.TEXTUAL, first.getType());
        assertEquals(RepairStrategy.USE_FIRST_VALUE_OF_ARRAY, first.getRepairStrategy());
        assertEquals("c", last.getValue());
        assertEquals(TYPE.TEXTUAL, last.getType());
    }

    @Test
    void useFirstAndLastOnSingleElementArrayAgree() throws Exception {
        context(Map.of("v", List.of(5)),
                sub("v", "first", RepairStrategy.USE_FIRST_VALUE_OF_ARRAY, false),
                sub("v", "last", RepairStrategy.USE_LAST_VALUE_OF_ARRAY, false));
        processor.extractFromSource(ctx);
        assertEquals(5, ctx.getFromProcessingCache("first").get(0).getValue());
        assertEquals(5, ctx.getFromProcessingCache("last").get(0).getValue());
    }

    @Test
    void useFirstOrLastOnEmptyArrayIsIgnoredValueWithoutWarning() throws Exception {
        context(Map.of("v", List.of()),
                sub("v", "first", RepairStrategy.USE_FIRST_VALUE_OF_ARRAY, false),
                sub("v", "last", RepairStrategy.USE_LAST_VALUE_OF_ARRAY, false));
        processor.extractFromSource(ctx);
        for (String t : List.of("first", "last")) {
            SubstituteValue v = ctx.getFromProcessingCache(t).get(0);
            assertNull(v.getValue());
            assertEquals(TYPE.IGNORE, v.getType());
        }
        assertTrue(ctx.getWarnings().isEmpty());
    }

    @Test
    void useFirstOnScalarLeavesScalarUntouched() throws Exception {
        context(Map.of("v", 9), sub("v", "out", RepairStrategy.USE_FIRST_VALUE_OF_ARRAY, false));
        processor.extractFromSource(ctx);
        assertEquals(9, ctx.getFromProcessingCache("out").get(0).getValue());
    }

    @Test
    void useFirstWithExpandArrayStillFansOut() throws Exception {
        // pinned: expandArray wins; the first/last reduction only applies to a non-expanded array
        context(Map.of("v", List.of(1, 2)), sub("v", "out", RepairStrategy.USE_FIRST_VALUE_OF_ARRAY, true));
        processor.extractFromSource(ctx);
        assertEquals(List.of(1, 2), values(ctx.getFromProcessingCache("out")));
    }

    @Test
    void otherStrategiesDoNotReduceArrays() throws Exception {
        context(Map.of("v", List.of(1, 2)), sub("v", "out", RepairStrategy.CREATE_IF_MISSING, false));
        processor.extractFromSource(ctx);
        assertEquals(List.of(1, 2), ctx.getFromProcessingCache("out").get(0).getValue());
    }

    // ---- accumulation into an existing cache entry ----

    @Test
    void substitutionsForSameTargetAccumulateInOrder() throws Exception {
        context(Map.of("a", 1, "b", 2),
                sub("a", "out", RepairStrategy.DEFAULT, false),
                sub("b", "out", RepairStrategy.DEFAULT, false));
        processor.extractFromSource(ctx);
        assertEquals(List.of(1, 2), values(ctx.getFromProcessingCache("out")));
    }

    @Test
    void preExistingCacheEntryIsExtendedNotReplaced() throws Exception {
        context(Map.of("a", "new"), sub("a", "out", RepairStrategy.DEFAULT, false));
        SubstituteValue old = new SubstituteValue("old", TYPE.TEXTUAL, RepairStrategy.DEFAULT, false);
        List<SubstituteValue> original = new ArrayList<>(List.of(old));
        ctx.getProcessingCache().put("out", original);
        processor.extractFromSource(ctx);
        List<SubstituteValue> now = ctx.getFromProcessingCache("out");
        assertEquals(List.of("old", "new"), values(now));
        assertSame(old, now.get(0));
        // the processor works on a copy: the list instance that was in the cache is not mutated
        assertNotSame(original, now);
        assertEquals(1, original.size());
    }

    @Test
    void emptyExistingEntryIsReplacedByFreshList() throws Exception {
        context(Map.of("a", 1), sub("a", "out", RepairStrategy.DEFAULT, false));
        ctx.getProcessingCache().put("out", new ArrayList<>());
        processor.extractFromSource(ctx);
        assertEquals(List.of(1), values(ctx.getFromProcessingCache("out")));
    }

    @Test
    void noSubstitutionsLeavesCacheEmptyAndStillRunsPostProcessing() throws Exception {
        context(Map.of("a", 1));
        processor.extractFromSource(ctx);
        assertTrue(ctx.getProcessingCache().isEmpty());
        assertTrue(postProcessed);
    }

    // ---- expression errors ----

    @Test
    void syntaxErrorFailsTheWholeExtractionAndNamesTheExpression() {
        context(Map.of("a", 1),
                sub("a", "before", RepairStrategy.DEFAULT, false),
                sub("(((", "broken", RepairStrategy.DEFAULT, false),
                sub("a", "after", RepairStrategy.DEFAULT, false));
        ProcessingException ex = assertThrows(ProcessingException.class, () -> processor.extractFromSource(ctx));
        assertTrue(ex.getMessage().contains("(((") && ex.getMessage().contains("'broken'")
                && ex.getMessage().contains("syntax error"), ex.getMessage());
        assertEquals(List.of(1), values(ctx.getFromProcessingCache("before")), "substitutions before the failure are kept");
        assertNull(ctx.getFromProcessingCache("broken"));
        assertNull(ctx.getFromProcessingCache("after"), "the loop is aborted at the syntax error");
        assertTrue(!postProcessed, "post-processing is skipped after a failure");
    }

    @Test
    void runtimeEvaluationErrorIsAWarningAndTheValueIsTreatedAsMissing() throws Exception {
        context(Map.of("t", "abc", "n", 3),
                sub("$number(t)", "bad", RepairStrategy.DEFAULT, false),
                sub("n", "good", RepairStrategy.DEFAULT, false));
        processor.extractFromSource(ctx);
        SubstituteValue bad = ctx.getFromProcessingCache("bad").get(0);
        assertNull(bad.getValue());
        assertEquals(TYPE.IGNORE, bad.getType());
        assertEquals(1, ctx.getWarnings().size());
        assertTrue(ctx.getWarnings().get(0).contains("$number(t)") && ctx.getWarnings().get(0).contains("'bad'"),
                ctx.getWarnings().get(0));
        assertTrue(ctx.getErrors().isEmpty());
        assertEquals(List.of(3), values(ctx.getFromProcessingCache("good")), "later substitutions still run");
    }

    @Test
    void nonJsonataExceptionDuringEvaluationIsAWarningToo() throws Exception {
        Map<String, Object> hostile = new java.util.HashMap<>() {
            @Override
            public Object get(Object key) {
                throw new IllegalStateException("boom");
            }
        };
        hostile.put("a", 1);
        context(hostile, sub("a", "out", RepairStrategy.DEFAULT, false));
        processor.extractFromSource(ctx);
        assertEquals(List.of("JSONata expression 'a' (for target 'out') failed: boom"), ctx.getWarnings());
        assertTrue(ctx.getErrors().isEmpty());
        assertEquals(TYPE.IGNORE, ctx.getFromProcessingCache("out").get(0).getType());
    }

    // ---- process(): error reporting ----

    @Test
    void processReportsSyntaxErrorOnContextAndCountsMappingFailure() throws Exception {
        context(Map.of("a", 1), sub("(((", "out", RepairStrategy.DEFAULT, false));
        processor.process(ctx);
        assertEquals(1, ctx.getErrors().size());
        assertTrue(ctx.getErrors().get(0).getMessage().contains("syntax error"));
        assertEquals(1, status.errors);
        verify(mappingService).increaseAndHandleFailureCount(eq(TENANT), eq(mapping), eq(status));
    }

    @Test
    void processDoesNotCountFailureForTestRuns() throws Exception {
        context(Map.of("a", 1), sub("(((", "out", RepairStrategy.DEFAULT, false));
        ctx.setTestRun(true);
        processor.process(ctx);
        assertEquals(1, ctx.getErrors().size());
        assertEquals(0, status.errors);
        verify(mappingService, never()).increaseAndHandleFailureCount(any(), any(), any());
    }

    @Test
    void processDoesNotCountFailureForTestingContexts() throws Exception {
        context(Map.of("a", 1), sub("(((", "out", RepairStrategy.DEFAULT, false));
        ctx.setTesting(true);
        processor.process(ctx);
        assertEquals(1, ctx.getErrors().size());
        verify(mappingService, never()).increaseAndHandleFailureCount(any(), any(), any());
    }

    @Test
    void processOnSuccessRecordsNothing() throws Exception {
        context(Map.of("a", 1), sub("a", "out", RepairStrategy.DEFAULT, false));
        processor.process(ctx);
        assertTrue(ctx.getErrors().isEmpty());
        assertEquals(0, status.errors);
        verify(mappingService, never()).increaseAndHandleFailureCount(any(), any(), any());
    }

    @Test
    void postProcessingFailureIsReportedWithOriginalMessageAndCause() throws Exception {
        context(Map.of("a", 1), sub("a", "out", RepairStrategy.DEFAULT, false));
        postProcessFailure = new ProcessingException("post failed");
        processor.process(ctx);
        assertEquals(1, ctx.getErrors().size());
        Exception reported = ctx.getErrors().get(0);
        assertEquals("post failed", reported.getMessage());
        assertSame(postProcessFailure, reported.getCause());
        assertEquals(1, status.errors);
        assertEquals(List.of(1), values(ctx.getFromProcessingCache("out")), "values extracted before the hook failed remain");
    }

    @Test
    void nullMappingDebugFlagIsReportedAsProcessingErrorNotRawNpe() throws Exception {
        // BUG: Mapping.debug is a nullable Boolean; extraction unboxes it. The NPE is wrapped, so the
        // mapping fails with a ProcessingException carrying the NPE class name or message.
        mapping.setDebug(null);
        context(Map.of("a", 1), sub("a", "out", RepairStrategy.DEFAULT, false));
        processor.process(ctx);
        assertEquals(1, ctx.getErrors().size());
        assertInstanceOf(NullPointerException.class, ctx.getErrors().get(0).getCause());
    }

    // ---- logging branches ----

    private ListAppender<ILoggingEvent> capture(Logger logger) {
        ListAppender<ILoggingEvent> app = new ListAppender<>();
        app.start();
        logger.addAppender(app);
        return app;
    }

    @Test
    void substitutionLogOnlyWhenConfiguredOrDebug() throws Exception {
        Logger logger = (Logger) LoggerFactory.getLogger(AbstractJSONataExtractionProcessor.class);
        Level before = logger.getLevel();
        logger.setLevel(Level.DEBUG);
        ListAppender<ILoggingEvent> app = capture(logger);
        try {
            context(Map.of("a", 1), sub("a", "out", RepairStrategy.DEFAULT, false));
            processor.extractFromSource(ctx);
            assertTrue(app.list.stream().noneMatch(e -> e.getFormattedMessage().contains("Evaluated substitution")));

            config.setLogSubstitution(true);
            processor.extractFromSource(ctx);
            List<String> msgs = app.list.stream().map(ILoggingEvent::getFormattedMessage)
                    .filter(m -> m.contains("Evaluated substitution")).toList();
            assertEquals(1, msgs.size());
            assertTrue(msgs.get(0).contains("(a: 1)") && msgs.get(0).contains("(out)"), msgs.get(0));

            config.setLogSubstitution(false);
            mapping.setDebug(true);
            app.list.clear();
            processor.extractFromSource(ctx);
            assertEquals(1, app.list.stream().filter(e -> e.getFormattedMessage().contains("Evaluated substitution")).count());
        } finally {
            logger.detachAppender(app);
            logger.setLevel(before);
        }
    }

    @Test
    void substitutionLogShowsNullForMissingValue() throws Exception {
        Logger logger = (Logger) LoggerFactory.getLogger(AbstractJSONataExtractionProcessor.class);
        Level before = logger.getLevel();
        logger.setLevel(Level.DEBUG);
        ListAppender<ILoggingEvent> app = capture(logger);
        try {
            config.setLogSubstitution(true);
            context(Map.of("a", 1), sub("missing", "out", RepairStrategy.DEFAULT, false));
            processor.extractFromSource(ctx);
            assertTrue(app.list.stream().anyMatch(e -> e.getFormattedMessage().contains("(missing: null)")));
        } finally {
            logger.detachAppender(app);
            logger.setLevel(before);
        }
    }

    @Test
    void payloadLogOnlyWhenConfigured() throws Exception {
        Logger logger = (Logger) LoggerFactory.getLogger(AbstractJSONataExtractionProcessor.class);
        ListAppender<ILoggingEvent> app = capture(logger);
        try {
            context(Map.of("a", 1), sub("a", "out", RepairStrategy.DEFAULT, false));
            processor.extractFromSource(ctx);
            assertTrue(app.list.stream().noneMatch(e -> e.getFormattedMessage().contains("Incoming payload")));
            config.setLogPayload(true);
            processor.extractFromSource(ctx);
            assertEquals(1, app.list.stream().filter(e -> e.getFormattedMessage().contains("Incoming payload")).count());
        } finally {
            logger.detachAppender(app);
        }
    }
}
