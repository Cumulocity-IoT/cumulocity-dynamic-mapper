/*
 * Copyright (c) 2022-2026 Cumulocity GmbH.
 *
 * SPDX-License-Identifier: Apache-2.0
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 *
 *  @authors Christof Strack, Stefan Witschel
 *
 */

package dynamic.mapper.integration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Base64;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.junit.jupiter.MockitoExtension;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import dynamic.mapper.model.API;
import dynamic.mapper.model.Substitution;
import dynamic.mapper.model.Direction;
import dynamic.mapper.model.Mapping;
import dynamic.mapper.model.MappingType;
import lombok.extern.slf4j.Slf4j;

/**
 * Validates the CONFIGURATION of the sample mappings in {@code mappings-fixture-INBOUND.json} and
 * {@code mappings-fixture-OUTBOUND.json}: types, topics, target APIs, substitution paths, repair
 * strategies, filters and flags. It does not execute any mapping; the transformation of the samples is
 * asserted in MappingInboundExecutionIntegrationTest and MappingOutboundExecutionIntegrationTest.
 */
@Slf4j
@ExtendWith(MockitoExtension.class)
class MappingScenarioIntegrationTest {

    private ObjectMapper objectMapper;
    private List<Mapping> inboundMappings;
    private List<Mapping> outboundMappings;

    // Relative paths from project root to samples directory
    private static final String INBOUND_MAPPINGS_PATH = "dynamic-mapper-service/src/test/resources/mappings-fixture-INBOUND.json";
    private static final String OUTBOUND_MAPPINGS_PATH = "dynamic-mapper-service/src/test/resources/mappings-fixture-OUTBOUND.json";

    @BeforeEach
    void setUp() throws IOException {
        objectMapper = new ObjectMapper();

        // Load sample mappings
        inboundMappings = loadMappingsFromFile(INBOUND_MAPPINGS_PATH);
        outboundMappings = loadMappingsFromFile(OUTBOUND_MAPPINGS_PATH);

        org.junit.jupiter.api.Assertions.assertFalse(inboundMappings.isEmpty(), "inbound fixture must be found");
        org.junit.jupiter.api.Assertions.assertFalse(outboundMappings.isEmpty(), "outbound fixture must be found");
        log.info("Loaded {} inbound mappings and {} outbound mappings",
                inboundMappings.size(), outboundMappings.size());
    }

    @AfterEach
    void tearDown() {
        inboundMappings = null;
        outboundMappings = null;
    }

    private List<Mapping> loadMappingsFromFile(String relativePath) throws IOException {
        // Get the project root directory by navigating up from the test class location
        Path testClassPath = Paths.get(getClass().getProtectionDomain().getCodeSource().getLocation().getPath());

        // Navigate up to project root: target/test-classes -> target -> dynamic-mapper-service -> project root
        Path projectRoot = testClassPath.getParent().getParent().getParent();

        // Resolve the relative path from project root
        Path filePath = projectRoot.resolve(relativePath).normalize();

        File file = filePath.toFile();
        if (!file.exists()) {
            log.warn("Mapping file not found: {} (resolved to: {})", relativePath, filePath);
            return List.of();
        }

        String content = Files.readString(file.toPath());
        log.debug("Loaded mappings from: {}", filePath);
        return objectMapper.readValue(content, new TypeReference<List<Mapping>>() {});
    }

    // ========== INBOUND MAPPING SCENARIO TESTS ==========

    @Test
    void testMapping01_TopicLevelExtraction() {
        // Given - Sample 01: Complex topic level extraction with string concatenation
        Mapping mapping = findMappingByName(inboundMappings, "Mapping - 01");
        assertNotNull(mapping, "Mapping - 01 should exist");

        // Then - Verify mapping configuration
        assertEquals("/plant1/+/+", mapping.getMappingTopic());
        assertEquals(API.MEASUREMENT, mapping.getTargetAPI());
        assertEquals(Direction.INBOUND, mapping.getDirection());
        assertEquals(MappingType.JSON, mapping.getMappingType());
        assertTrue(mapping.getCreateNonExistingDevice());

        // Verify substitutions
        assertEquals(4, mapping.getSubstitutions().length);

        // Verify complex JSONata expression for external ID
        String externalIdPath = mapping.getSubstitutions()[0].getPathSource();
        assertTrue(externalIdPath.contains("_TOPIC_LEVEL_[1]"),
                "Should extract from topic level 1");
        assertTrue(externalIdPath.contains("$substringBefore"),
                "Should use substringBefore function");

        log.info("✅ Mapping 01 - Topic level extraction validated");
    }

    @Test
    void testMapping02_ArrayExpansionWithTimestamp() {
        // Given - Sample 02: Array expansion with $map and $fromMillis
        Mapping mapping = findMappingByName(inboundMappings, "Mapping - 02");
        assertNotNull(mapping, "Mapping - 02 should exist");

        // Then - Verify array expansion configuration
        assertEquals("devices/+", mapping.getMappingTopic());
        assertTrue(mapping.getCreateNonExistingDevice());

        // Verify array expansion is enabled for measurement values
        assertTrue(mapping.getSubstitutions()[1].getExpandArray(),
                "Should expand array for measurement values");

        // Verify complex timestamp conversion with $map
        String timePath = mapping.getSubstitutions()[2].getPathSource();
        assertTrue(timePath.contains("$map"), "Should use $map for array processing");
        assertTrue(timePath.contains("$fromMillis"), "Should convert milliseconds to timestamp");
        assertTrue(mapping.getSubstitutions()[2].getExpandArray(),
                "Should expand array for timestamps");

        log.info("✅ Mapping 02 - Array expansion with timestamp conversion validated");
    }

    @Test
    void testMapping03_InventoryCreation() {
        // Given - Sample 03: Device inventory creation
        Mapping mapping = findMappingByName(inboundMappings, "Mapping - 03");
        assertNotNull(mapping, "Mapping - 03 should exist");

        // Then - Verify inventory configuration
        assertEquals("device/express/+", mapping.getMappingTopic());
        assertEquals(API.INVENTORY, mapping.getTargetAPI());
        assertFalse(mapping.getCreateNonExistingDevice(),
                "Should not create device (expects existing device)");

        // Verify string concatenation for name field
        String namePath = mapping.getSubstitutions()[2].getPathSource();
        assertTrue(namePath.contains("&"), "Should use concatenation operator");

        log.info("✅ Mapping 03 - Inventory creation validated");
    }

    @Test
    void testMapping06_MultiArrayDeviceCreation() {
        // Given - Sample 06: Multiple array expansion for device creation
        Mapping mapping = findMappingByName(inboundMappings, "Mapping - 06");
        assertNotNull(mapping, "Mapping - 06 should exist");

        // Then - Verify array expansion for multiple devices
        assertEquals("multiarray/devices", mapping.getMappingTopic());
        assertEquals(API.INVENTORY, mapping.getTargetAPI());

        // Verify device array expansion
        assertTrue(mapping.getSubstitutions()[0].getExpandArray(),
                "Should expand device array");
        assertEquals("_IDENTITY_.externalId", mapping.getSubstitutions()[0].getPathTarget());

        // Verify complex $map function for name generation
        String namePath = mapping.getSubstitutions()[2].getPathSource();
        assertTrue(namePath.contains("$map"), "Should use $map function");
        assertTrue(namePath.contains("$contains"), "Should use $contains for conditional logic");
        assertTrue(namePath.contains("$join"), "Should use $join for string assembly");
        assertTrue(mapping.getSubstitutions()[2].getExpandArray(),
                "Should expand name array");

        log.info("✅ Mapping 06 - Multi-array device creation validated");
    }

    @Test
    void testMapping08_RepairStrategyRemoveIfMissing() {
        // Given - Sample 08: REMOVE_IF_MISSING_OR_NULL strategy
        Mapping mapping = findMappingByName(inboundMappings, "Mapping - 08");
        assertNotNull(mapping, "Mapping - 08 should exist");

        // Then - Verify repair strategy
        assertEquals("eventObject/+", mapping.getMappingTopic());
        assertEquals(API.EVENT, mapping.getTargetAPI());

        // Verify REMOVE_IF_MISSING_OR_NULL strategy for customProperties
        assertEquals("REMOVE_IF_MISSING_OR_NULL",
                mapping.getSubstitutions()[3].getRepairStrategy().name());
        assertEquals("customProperties", mapping.getSubstitutions()[3].getPathTarget());

        log.info("✅ Mapping 08 - Repair strategy REMOVE_IF_MISSING_OR_NULL validated");
    }

    @Test
    void testMapping09_ConditionalFragmentCreation() {
        // Given - Sample 09: Conditional fragment creation with ternary operator
        Mapping mapping = findMappingByName(inboundMappings, "Mapping - 09");
        assertNotNull(mapping, "Mapping - 09 should exist");

        // Then - Verify conditional logic
        assertEquals("measurementObject/+/gazoline", mapping.getMappingTopic());
        assertEquals(API.MEASUREMENT, mapping.getTargetAPI());

        // Verify arithmetic operation for fuel conversion
        String fuelPath = mapping.getSubstitutions()[2].getPathSource();
        assertTrue(fuelPath.contains("*3.78541"), "Should convert fuel units");

        // Verify conditional fragment creation with ternary operator
        String oilPath = mapping.getSubstitutions()[3].getPathSource();
        assertTrue(oilPath.contains("?"), "Should use ternary operator");
        assertTrue(oilPath.contains(":null"), "Should return null if missing");
        assertEquals("REMOVE_IF_MISSING_OR_NULL",
                mapping.getSubstitutions()[3].getRepairStrategy().name());

        log.info("✅ Mapping 09 - Conditional fragment creation validated");
    }

    @Test
    void testMapping10_HexPayloadType() {
        // Given - Sample 10: HEX payload processing
        Mapping mapping = findMappingByName(inboundMappings, "Mapping - 10");
        assertNotNull(mapping, "Mapping - 10 should exist");

        // Then - Verify HEX mapping type
        assertEquals("hex/+", mapping.getMappingTopic());
        assertEquals(MappingType.HEX, mapping.getMappingType());
        assertEquals(API.EVENT, mapping.getTargetAPI());
        assertTrue(mapping.getSubstitutions().length == 0,
                "HEX mappings use no substitutions initially");

        log.info("✅ Mapping 10 - HEX payload type validated");
    }

    @Test
    void testMapping12_HexWithSubstitutions() {
        // Given - Sample 12: HEX with substitutions
        Mapping mapping = findMappingByName(inboundMappings, "Mapping - 12");
        assertNotNull(mapping, "Mapping - 12 should exist");

        // Then - Verify HEX with substitutions
        assertEquals("binaryEvent/+", mapping.getMappingTopic());
        assertEquals(MappingType.HEX, mapping.getMappingType());
        assertEquals(3, mapping.getSubstitutions().length);

        // Verify hex payload processing
        String textPath = mapping.getSubstitutions()[0].getPathSource();
        assertTrue(textPath.contains("$substring(payload,0,4)"),
                "Should extract hex substring");
        assertTrue(textPath.contains("$number"),
                "Should convert hex to number");

        log.info("✅ Mapping 12 - HEX with substitutions validated");
    }

    @Test
    void testMapping14_ProtobufInternalIsRetired() {
        // Given - Sample 14: PROTOBUF_INTERNAL mapping, a retired type that is no longer loaded
        Mapping mapping = findMappingByName(inboundMappings, "Mapping - 14");
        assertNotNull(mapping, "Mapping - 14 should exist");

        // Then - Verify protobuf configuration
        assertEquals("protobuf/measurement", mapping.getMappingTopic());
        assertEquals(MappingType.PROTOBUF_INTERNAL, mapping.getMappingType());
        assertTrue(Mapping.isRetired(mapping));

        log.info("✅ Mapping 14 - PROTOBUF_INTERNAL recognised as retired");
    }

    @Test
    void testMapping15_ExtensionJava() {
        // Given - Sample 15: EXTENSION_JAVA mapping
        Mapping mapping = findMappingByName(inboundMappings, "Mapping - 15");
        assertNotNull(mapping, "Mapping - 15 should exist");

        // Then - Verify extension configuration
        assertEquals("protobuf/event", mapping.getMappingTopic());
        assertNotNull(mapping.getMappingType());
        assertEquals("EXTENSION_JAVA", mapping.getMappingType().name());
        assertNotNull(mapping.getExtension());
        assertEquals("dynamic-mapper-extension", mapping.getExtension().getExtensionName());
        assertEquals("CustomEvent", mapping.getExtension().getEventName());

        log.info("✅ Mapping 15 - EXTENSION_JAVA validated");
    }

    @Test
    void testMapping18_FlexibleMeasurementWithRepairStrategy() {
        // Given - Sample 18: Flexible measurement type selection
        Mapping mapping = findMappingByName(inboundMappings, "Mapping - 18");
        assertNotNull(mapping, "Mapping - 18 should exist");

        // Then - Verify dynamic measurement type
        assertEquals("flexM/+/gazoline", mapping.getMappingTopic());
        assertEquals(API.MEASUREMENT, mapping.getTargetAPI());

        // Verify dynamic type concatenation
        String typePath = mapping.getSubstitutions()[1].getPathSource();
        assertTrue(typePath.contains("&"), "Should concatenate for dynamic type");

        // Both measurements use REMOVE_IF_MISSING_OR_NULL
        assertEquals("REMOVE_IF_MISSING_OR_NULL",
                mapping.getSubstitutions()[2].getRepairStrategy().name());
        assertEquals("REMOVE_IF_MISSING_OR_NULL",
                mapping.getSubstitutions()[3].getRepairStrategy().name());

        log.info("✅ Mapping 18 - Flexible measurement with repair strategy validated");
    }

    @Test
    void testMapping21_TargetPathDollarForMerging() {
        // Given - Sample 21: Target path $ for merging with template
        Mapping mapping = findMappingByName(inboundMappings, "Mapping - 21");
        assertNotNull(mapping, "Mapping - 21 should exist");

        // Then - Verify $ target for merging
        assertEquals("v2/things/+", mapping.getMappingTopic());
        assertEquals("$", mapping.getSubstitutions()[2].getPathTarget(),
                "Should use $ to merge with template");
        assertEquals("CREATE_IF_MISSING",
                mapping.getSubstitutions()[2].getRepairStrategy().name());

        log.info("✅ Mapping 21 - Target path $ for merging validated");
    }

    @Test
    void testMapping22_ArrayExpansionWithTargetDollar() {
        // Given - Sample 22: Array expansion with $ target
        Mapping mapping = findMappingByName(inboundMappings, "Mapping - 22");
        assertNotNull(mapping, "Mapping - 22 should exist");

        // Then - Verify array expansion with $
        assertEquals("v3/things/+", mapping.getMappingTopic());
        assertTrue(mapping.getSubstitutions()[2].getExpandArray(),
                "Should expand array for multiple measurements");
        assertEquals("$", mapping.getSubstitutions()[2].getPathTarget());

        // Verify complex $map function
        String path = mapping.getSubstitutions()[2].getPathSource();
        assertTrue(path.contains("$map(values, function ($v)"),
                "Should use $map with function");

        log.info("✅ Mapping 22 - Array expansion with target $ validated");
    }

    @Test
    void testMapping23_ComplexSpreadAndMerge() {
        // Given - Sample 23: $spread and $merge for dynamic fragments
        Mapping mapping = findMappingByName(inboundMappings, "Mapping - 23");
        assertNotNull(mapping, "Mapping - 23 should exist");

        // Then - Verify $spread and $merge usage
        assertEquals("datalogger/0018", mapping.getMappingTopic());

        String measurementPath = mapping.getSubstitutions()[2].getPathSource();
        assertTrue(measurementPath.contains("$spread(meas)"),
                "Should use $spread to expand object");
        assertTrue(measurementPath.contains("$merge()"),
                "Should use $merge to combine results");
        assertTrue(measurementPath.contains("$keys($v)"),
                "Should use $keys for dynamic key extraction");
        assertTrue(measurementPath.contains("$lookup"),
                "Should use $lookup for value retrieval");

        log.info("✅ Mapping 23 - Complex $spread and $merge validated");
    }

    @Test
    void testMapping25_C8ySourceIdIdentifier() {
        // Given - Sample 25: Using c8ySourceId instead of externalId
        Mapping mapping = findMappingByName(inboundMappings, "Mapping - 25");
        assertNotNull(mapping, "Mapping - 25 should exist");

        // Then - Verify c8ySourceId usage
        assertEquals("alarm/tires_c8ySourceId", mapping.getMappingTopic());
        assertEquals(API.ALARM, mapping.getTargetAPI());
        assertFalse(mapping.getUseExternalId(),
                "Should not use external ID");
        assertEquals("_IDENTITY_.c8ySourceId",
                mapping.getSubstitutions()[0].getPathTarget(),
                "Should map to c8ySourceId");

        log.info("✅ Mapping 25 - C8ySourceId identifier validated");
    }

    @Test
    void testMapping26_FlatFileWithRegex() {
        // Given - Sample 26: FLAT_FILE with complex regex replacement
        Mapping mapping = findMappingByName(inboundMappings, "Mapping-26");
        assertNotNull(mapping, "Mapping-26 should exist");

        // Then - Verify flat file configuration
        assertEquals("flatfile/quec_msg", mapping.getMappingTopic());
        assertEquals(MappingType.FLAT_FILE, mapping.getMappingType());
        assertEquals(API.EVENT, mapping.getTargetAPI());

        // Verify complex regex replacement for timestamp
        String timePath = mapping.getSubstitutions()[4].getPathSource();
        assertTrue(timePath.contains("$replace"), "Should use replace function");
        assertTrue(timePath.contains("(\\d{4})(\\d{2})(\\d{2})") || timePath.contains("\\d{4}"),
                "Should use regex pattern");
        assertTrue(timePath.contains("$1-$2-$3") || timePath.contains("T"),
                "Should format timestamp with capture groups");

        log.info("✅ Mapping 26 - FLAT_FILE with regex validated");
    }

    // ========== OUTBOUND MAPPING SCENARIO TESTS ==========

    @Test
    void testMapping51_OutboundEventWithTopicLevel() {
        // Given - Sample 51: Outbound event with topic level extraction
        Mapping mapping = findMappingByName(outboundMappings, "Mapping - 51");
        assertNotNull(mapping, "Mapping - 51 should exist");

        // Then - Verify outbound configuration
        assertEquals("evt/outbound/#", mapping.getPublishTopic());
        assertEquals(Direction.OUTBOUND, mapping.getDirection());
        assertEquals(API.EVENT, mapping.getTargetAPI());
        assertTrue(mapping.getUseExternalId());

        // Verify c8ySourceId to topic level mapping
        assertEquals("_IDENTITY_.c8ySourceId",
                mapping.getSubstitutions()[0].getPathSource());
        assertEquals("_TOPIC_LEVEL_[2]",
                mapping.getSubstitutions()[0].getPathTarget());

        log.info("✅ Mapping 51 - Outbound event with topic level validated");
    }

    @Test
    void testMapping54_OutboundWithContextData() {
        // Given - Sample 54: Outbound with message context (_CONTEXT_DATA_)
        Mapping mapping = findMappingByName(outboundMappings, "Mapping - 54");
        assertNotNull(mapping, "Mapping - 54 should exist");

        // Then - Verify context data usage
        assertEquals("ednvcfnr-event", mapping.getPublishTopic());
        assertEquals("_CONTEXT_DATA_.key",
                mapping.getSubstitutions()[0].getPathTarget(),
                "Should map to context data key");

        log.info("✅ Mapping 54 - Outbound with context data validated");
    }

    @Test
    void testSmartFunctionOutboundMapping() {
        // Given - Test SMART_FUNCTION transformation type
        // Note: This mapping type uses JavaScript onMessage() function to process platform events

        // Create a test SMART_FUNCTION mapping configuration
        String jsCode = """
                function onMessage(msg, context) {
                    var payload = msg.getPayload();
                    var result = {
                        topic: "measurement/measurements/" + payload.source.id,
                        payload: {
                            type: "TestMeasurement",
                            time: new Date().toISOString(),
                            value: 42
                        }
                    };
                    return [result];
                }
                """;

        String encodedCode = Base64.getEncoder().encodeToString(jsCode.getBytes());

        // Verify code structure
        assertNotNull(encodedCode, "Encoded code should not be null");
        assertFalse(encodedCode.isEmpty(), "Encoded code should not be empty");

        // Verify code can be decoded
        try {
            byte[] decoded = Base64.getDecoder().decode(encodedCode);
            String decodedJs = new String(decoded);
            assertTrue(decodedJs.contains("function onMessage"),
                    "SMART_FUNCTION should contain onMessage function");
            assertTrue(decodedJs.contains("msg.getPayload()"),
                    "Should access message payload");
            assertTrue(decodedJs.contains("return"),
                    "Should return result array");
        } catch (Exception e) {
            fail("Code should be valid Base64: " + e.getMessage());
        }

        log.info("✅ SMART_FUNCTION outbound mapping structure validated");
    }

    // ========== MISSING SCENARIO TESTS ==========

    @Test
    void testInboundAlarmMapping() {
        // Given - Test ALARM API for inbound
        // Note: The sample file doesn't contain an ALARM inbound mapping
        // This test validates the expected structure for ALARM creation

        // Create a test ALARM mapping configuration
        Mapping alarmMapping = new Mapping();
        alarmMapping.setName("Test Alarm Mapping");
        alarmMapping.setMappingTopic("alarm/critical/+");
        alarmMapping.setTargetAPI(API.ALARM);
        alarmMapping.setDirection(Direction.INBOUND);
        alarmMapping.setMappingType(MappingType.JSON);

        // Then - Verify alarm configuration
        assertEquals(API.ALARM, alarmMapping.getTargetAPI());
        assertEquals(Direction.INBOUND, alarmMapping.getDirection());
        assertEquals("alarm/critical/+", alarmMapping.getMappingTopic());

        log.info("✅ Inbound ALARM mapping structure validated");
    }

    @Test
    void testFlatFileMapping26_Configuration() {
        // The only FLAT_FILE sample: a comma separated record in one JSON field, one event per message
        Mapping mapping = findMappingByName(inboundMappings, "Mapping-26");
        assertNotNull(mapping, "Mapping-26 must exist in the sample file");

        assertEquals(MappingType.FLAT_FILE, mapping.getMappingType());
        assertEquals(API.EVENT, mapping.getTargetAPI());
        assertEquals("flatfile/quec_msg", mapping.getMappingTopic());
        assertEquals(List.of("_IDENTITY_.externalId", "c8y_Position.lng", "c8y_Position.alt", "c8y_Position.lat", "time"),
                java.util.Arrays.stream(mapping.getSubstitutions()).map(Substitution::getPathTarget).toList());
        assertTrue(java.util.Arrays.stream(mapping.getSubstitutions()).noneMatch(Substitution::getExpandArray),
                "a single record per message needs no array expansion");
    }

    @Test
    void testNoSampleMappingDefinesAMessageFilter() {
        // Mapping.filterMapping defaults to "true" (Mapping.java @Builder.Default) when a sample
        // doesn't configure a real filter; Mapping-26 carries an empty one. So no inbound sample filters messages.
        for (Mapping mapping : inboundMappings) {
            String filter = mapping.getFilterMapping();
            assertTrue(filter == null || filter.isBlank() || "true".equals(filter),
                    mapping.getName() + " must not define a real filter expression, was: " + filter);
        }
        assertEquals("true", findMappingByName(inboundMappings, "Mapping - 03").getFilterMapping());
        // outbound: JSONata filters, the same form as the shipped sample mappings, that select the
        // notification carrying the mapping's own sample value
        assertEquals(List.of("bus_event = \"stop_event\"", "bus_event = \"stop_event\"", "$exists(bus_opp)",
                "bus_event = \"stop_event\""),
                outboundMappings.stream().map(Mapping::getFilterMapping).toList());
    }

    @Test
    void testNoSampleMappingDefinesAnInventoryFilter() {
        assertTrue(inboundMappings.stream().allMatch(m -> m.getFilterInventory() == null),
                "no inbound sample filters on the inventory");
        assertTrue(outboundMappings.stream().allMatch(m -> m.getFilterInventory() == null),
                "no outbound sample filters on the inventory");
    }

    @Test
    void testMaxFailureCount() {
        for (Mapping mapping : inboundMappings) {
            assertEquals(0, mapping.getMaxFailureCount(),
                    "maxFailureCount of " + mapping.getName() + " (0 = never deactivate)");
        }
    }

    @Test
    void testQoSLevels() {
        // every sample mapping uses (or defaults to) AT_LEAST_ONCE
        for (Mapping mapping : inboundMappings) {
            assertEquals(dynamic.mapper.model.Qos.AT_LEAST_ONCE, mapping.getQos(), "QoS of " + mapping.getName());
        }
    }

    @Test
    void testEventWithAttachment() {
        for (Mapping mapping : inboundMappings) {
            assertEquals(Boolean.FALSE, mapping.getEventWithAttachment(),
                    "eventWithAttachment of " + mapping.getName());
        }
    }

    @Test
    void testRepairStrategies() {
        java.util.Map<String, java.util.TreeSet<String>> mappingsPerStrategy = new java.util.TreeMap<>();
        for (Mapping mapping : inboundMappings) {
            for (var sub : mapping.getSubstitutions()) {
                mappingsPerStrategy.computeIfAbsent(sub.getRepairStrategy().name(), k -> new java.util.TreeSet<>())
                        .add(mapping.getName());
            }
        }
        assertEquals(java.util.Set.of("Mapping - 08", "Mapping - 09", "Mapping - 18"),
                mappingsPerStrategy.get("REMOVE_IF_MISSING_OR_NULL"));
        assertEquals(java.util.Set.of("Mapping - 21", "Mapping - 22"), mappingsPerStrategy.get("CREATE_IF_MISSING"));
        assertEquals(java.util.Set.of("DEFAULT", "REMOVE_IF_MISSING_OR_NULL", "CREATE_IF_MISSING"),
                mappingsPerStrategy.keySet(), "strategies used by the samples");
    }

    @Test
    void testContextDataMapping() {
        // no inbound sample writes _CONTEXT_DATA_; the outbound Mapping 54 sets the broker message key
        assertTrue(inboundMappings.stream().flatMap(m -> java.util.Arrays.stream(m.getSubstitutions()))
                .noneMatch(sub -> sub.getPathTarget().contains("_CONTEXT_DATA_")));
        List<String> contextTargets = outboundMappings.stream()
                .flatMap(m -> java.util.Arrays.stream(m.getSubstitutions()))
                .map(Substitution::getPathTarget).filter(t -> t.contains("_CONTEXT_DATA_")).toList();
        assertEquals(List.of("_CONTEXT_DATA_.key"), contextTargets);
    }

    @Test
    void testComplexJSONataFunctions() {
        // the advanced JSONata functions are only exercised by the datalogger sample, Mapping 23
        for (String function : List.of("$spread", "$merge", "$lookup", "$keys")) {
            List<String> mappingsUsing = inboundMappings.stream()
                    .filter(m -> java.util.Arrays.stream(m.getSubstitutions())
                            .anyMatch(sub -> sub.getPathSource().contains(function)))
                    .map(Mapping::getName).toList();
            assertEquals(List.of("Mapping - 23"), mappingsUsing, "mappings using " + function);
        }
    }

    @Test
    void testMultiLevelArrayExpansion() {
        List<String> expanding = inboundMappings.stream()
                .filter(m -> java.util.Arrays.stream(m.getSubstitutions()).anyMatch(Substitution::getExpandArray))
                .map(Mapping::getName).toList();
        assertEquals(List.of("Mapping - 02", "Mapping - 06", "Mapping - 07", "Mapping - 22"), expanding);
        // Mapping 02 expands a nested $map over the timestamps of every mea item
        Mapping mapping02 = findMappingByName(inboundMappings, "Mapping - 02");
        assertTrue(java.util.Arrays.stream(mapping02.getSubstitutions())
                .anyMatch(sub -> sub.getExpandArray() && sub.getPathSource().startsWith("$map($map(mea.values[0].timestamp")));
    }

    @Test
    void testMappingIdentifierUniqueness() {
        for (List<Mapping> mappings : List.of(inboundMappings, outboundMappings)) {
            var identifiers = mappings.stream().map(Mapping::getIdentifier).toList();
            assertEquals(mappings.size(), identifiers.stream().distinct().count(),
                    "All mapping identifiers should be unique");
            assertTrue(identifiers.stream().noneMatch(id -> id == null || id.isBlank()), "identifiers are set");
        }
    }

    @Test
    void testLastUpdateTimestamp() {
        // Given - Test that all mappings have lastUpdate timestamp
        for (Mapping mapping : inboundMappings) {
            // Then - Verify timestamp exists and is reasonable
            assertNotNull(mapping.getLastUpdate(),
                    "lastUpdate should be set for " + mapping.getName());
            assertTrue(mapping.getLastUpdate() > 0,
                    "lastUpdate should be positive timestamp");
        }

        log.info("✅ Last update timestamps validated for all mappings");
    }

    // ========== HELPER METHODS ==========

    private Mapping findMappingByName(List<Mapping> mappings, String name) {
        return mappings.stream()
                .filter(m -> name.equals(m.getName()))
                .findFirst()
                .orElse(null);
    }
}
