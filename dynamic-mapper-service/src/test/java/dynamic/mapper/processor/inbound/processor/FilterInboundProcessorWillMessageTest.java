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

    private static final String WILL = "property.tx.lastWillMessage";

    private final FilterInboundProcessor processor =
            new FilterInboundProcessor(mock(ServiceRegistry.class), new MessageDeduplicationService());

    private boolean dropped(String filter, Map<String, String> metadata, Object payload) throws Exception {
        Mapping mapping = Mapping.builder().identifier("m1").name("m1").debug(false).filterMapping(filter).build();
        var ctx = ProcessingContext.<Object>builder().tenant("t").mapping(mapping).topic("a/b").payload(payload)
                .transportMetadata(metadata).build();
        processor.process(ctx);
        return ctx.isIgnoreFurtherProcessing();
    }

    @Test
    void selectsOnlyWillMessages() throws Exception {
        assertFalse(dropped("$isWillMessage()", Map.of(WILL, "true"), Map.of("v", 1)));
        assertTrue(dropped("$isWillMessage()", Map.of("property.other", "x"), Map.of("v", 1)));
    }

    @Test
    void excludesWillMessages() throws Exception {
        assertTrue(dropped("$not($isWillMessage())", Map.of(WILL, "true"), Map.of("v", 1)));
        assertFalse(dropped("$not($isWillMessage())", Map.of("property.other", "x"), Map.of("v", 1)));
    }

    @Test
    void messageWithoutMetadataIsNotAWillMessage() throws Exception {
        assertTrue(dropped("$isWillMessage()", null, Map.of("v", 1)));
        assertFalse(dropped("$not($isWillMessage())", null, Map.of("v", 1)));
    }

    @Test
    void explicitFalseMarkerIsNotAWillMessage() throws Exception {
        assertTrue(dropped("$isWillMessage()", Map.of(WILL, "false"), Map.of("v", 1)));
    }

    @Test
    void combinesWithPayloadConditions() throws Exception {
        String filter = "$isWillMessage() and deviceId = 'sensor01'";
        assertFalse(dropped(filter, Map.of(WILL, "true"), Map.of("deviceId", "sensor01")));
        assertTrue(dropped(filter, Map.of(WILL, "true"), Map.of("deviceId", "other")));
        assertTrue(dropped(filter, null, Map.of("deviceId", "sensor01")));
    }
}
