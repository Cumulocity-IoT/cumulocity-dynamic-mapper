package dynamic.mapper.processor.inbound.processor;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.util.Map;

import org.junit.jupiter.api.Test;

import dynamic.mapper.core.ServiceRegistry;
import dynamic.mapper.model.Mapping;
import dynamic.mapper.processor.inbound.MessageDeduplicationService;
import dynamic.mapper.processor.runtime.ProcessingContext;

/** The {@code $isWillMessage()} function of the inbound mapping filter (MQTT Service will messages). */
class FilterInboundProcessorWillMessageTest {

    private final FilterInboundProcessor processor =
            new FilterInboundProcessor(mock(ServiceRegistry.class), new MessageDeduplicationService());

    private boolean dropped(String filter, boolean will, Object payload) throws Exception {
        Mapping mapping = Mapping.builder().identifier("m1").name("m1").debug(false).filterMapping(filter).build();
        var ctx = ProcessingContext.<Object>builder().tenant("t").mapping(mapping).topic("a/b").payload(payload)
                .willMessage(will).build();
        processor.process(ctx);
        return ctx.isIgnoreFurtherProcessing();
    }

    @Test
    void selectsOnlyWillMessages() throws Exception {
        assertFalse(dropped("$isWillMessage()", true, Map.of("v", 1)));
        assertTrue(dropped("$isWillMessage()", false, Map.of("v", 1)));
    }

    @Test
    void excludesWillMessages() throws Exception {
        assertTrue(dropped("$not($isWillMessage())", true, Map.of("v", 1)));
        assertFalse(dropped("$not($isWillMessage())", false, Map.of("v", 1)));
    }

    @Test
    void messageWithoutTheWillFlagIsNotAWillMessage() throws Exception {
        assertTrue(dropped("$isWillMessage()", false, Map.of("v", 1)));
        assertFalse(dropped("$not($isWillMessage())", false, Map.of("v", 1)));
    }

    @Test
    void combinesWithPayloadConditions() throws Exception {
        String filter = "$isWillMessage() and deviceId = 'sensor01'";
        assertFalse(dropped(filter, true, Map.of("deviceId", "sensor01")));
        assertTrue(dropped(filter, true, Map.of("deviceId", "other")));
        assertTrue(dropped(filter, false, Map.of("deviceId", "sensor01")));
    }

    private ProcessingContext<Object> testRunContext(String filter, boolean will) throws Exception {
        Mapping mapping = Mapping.builder().identifier("m1").name("m1").debug(false).filterMapping(filter).build();
        var ctx = ProcessingContext.<Object>builder().tenant("t").mapping(mapping).topic("a/b")
                .payload(Map.of("v", 1)).willMessage(will).testRun(true).build();
        processor.process(ctx);
        return ctx;
    }

    @Test
    void testRunIsNotStoppedByTheWillFilterButWarns() throws Exception {
        for (String filter : new String[] { "$isWillMessage()", "$not($isWillMessage())" }) {
            var ctx = testRunContext(filter, false);
            assertFalse(ctx.isIgnoreFurtherProcessing(), filter);
            assertTrue(ctx.getWarnings().stream().anyMatch(w -> w.contains("$isWillMessage()")), filter);
        }
    }

    @Test
    void testRunWarningSaysWhatTheFilterDoesInProduction() throws Exception {
        assertTrue(testRunContext("$isWillMessage()", false).getWarnings().get(0).contains("would ignore"));
        assertTrue(testRunContext("$not($isWillMessage())", false).getWarnings().get(0).contains("would pass"));
    }

    @Test
    void testRunStillAppliesOtherFilters() throws Exception {
        Mapping mapping = Mapping.builder().identifier("m1").name("m1").debug(false).filterMapping("v > 5").build();
        var ctx = ProcessingContext.<Object>builder().tenant("t").mapping(mapping).topic("a/b")
                .payload(Map.of("v", 1)).testRun(true).build();
        processor.process(ctx);
        assertTrue(ctx.isIgnoreFurtherProcessing());
    }
}
