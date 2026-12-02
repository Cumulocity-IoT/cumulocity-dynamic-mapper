package dynamic.mapper.processor.outbound.processor;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import dynamic.mapper.model.Mapping;
import dynamic.mapper.model.TransformationType;

/** Which outbound mappings may share the nested containers of the source payload. */
class BaseProcessorCopyTest {

    private static Mapping mapping(TransformationType type) {
        return Mapping.builder().transformationType(type).build();
    }

    @Test
    void onlySmartFunctionSharesNestedContainers() {
        assertFalse(BaseProcessor.needsDeepCopy(mapping(TransformationType.SMART_FUNCTION), false));
    }

    @Test
    void jsonataDefaultAndExtensionGetADeepCopy() {
        // A substitution copies a nested source object into the target, a later one writes below it
        assertTrue(BaseProcessor.needsDeepCopy(mapping(TransformationType.JSONATA), false));
        assertTrue(BaseProcessor.needsDeepCopy(mapping(TransformationType.DEFAULT), false));
        assertTrue(BaseProcessor.needsDeepCopy(mapping(TransformationType.EXTENSION_JAVA), false));
    }

    @Test
    void testModeAlwaysGetsADeepCopy() {
        assertTrue(BaseProcessor.needsDeepCopy(mapping(TransformationType.SMART_FUNCTION), true));
    }
}
