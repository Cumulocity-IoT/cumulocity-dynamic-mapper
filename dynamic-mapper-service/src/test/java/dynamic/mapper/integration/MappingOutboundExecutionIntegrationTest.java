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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.web.bind.annotation.RequestMethod;

import com.cumulocity.model.idtype.GId;
import com.cumulocity.rest.representation.identity.ExternalIDRepresentation;
import com.cumulocity.rest.representation.inventory.ManagedObjectRepresentation;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import dynamic.mapper.configuration.ServiceConfiguration;
import dynamic.mapper.core.C8YAgent;
import dynamic.mapper.mapping.MappingService;
import dynamic.mapper.mapping.cache.MappingCacheManager;
import dynamic.mapper.mapping.resolver.InventoryFilterEvaluator;
import dynamic.mapper.mapping.resolver.MappingResolverService;
import dynamic.mapper.model.API;
import dynamic.mapper.model.DynamicMapperRequest;
import dynamic.mapper.model.Mapping;
import dynamic.mapper.model.Substitution;
import dynamic.mapper.model.RepairStrategy;
import dynamic.mapper.processor.model.C8YMessage;
import dynamic.mapper.processor.model.SubstituteValue;
import dynamic.mapper.processor.outbound.processor.JSONataOutboundProcessor;
import dynamic.mapper.processor.outbound.processor.SubstitutionResultOutboundProcessor;
import dynamic.mapper.processor.runtime.ProcessingContext;
import lombok.extern.slf4j.Slf4j;

/**
 * Integration tests that run the real outbound processors (JSONata extraction followed by the
 * substitution processor) against the sample mappings in {@code mappings-fixture-OUTBOUND.json}.
 *
 * <p>Input is a Cumulocity notification payload plus the {@code _IDENTITY_} fragment that
 * EnrichmentOutboundProcessor would add (external id {@code berlin_01}, source id {@code 12345});
 * the expected values are derived from the fixture's substitutions. The notification filter
 * ({@code filterMapping}) is evaluated by the real {@link MappingResolverService}.
 *
 * <p>This complements the dispatcher-level tests in OutboundPipelineIntegrationTest.
 */
@Slf4j
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class MappingOutboundExecutionIntegrationTest {

    @Mock
    private MappingService mappingService;

    @Mock
    private C8YAgent c8yAgent;

    @Mock
    private ServiceConfiguration serviceConfiguration;

    private JSONataOutboundProcessor jsonataProcessor;
    private SubstitutionResultOutboundProcessor substitutionProcessor;

    private ObjectMapper objectMapper;
    private List<Mapping> outboundMappings;

    private static final String TEST_TENANT = "testTenant";
    private static final String SOURCE_ID = "12345";
    private static final String EXTERNAL_ID = "berlin_01";
    private static final String OUTBOUND_MAPPINGS_PATH = "dynamic-mapper-service/src/test/resources/mappings-fixture-OUTBOUND.json";
    private static final String NOW = "<NOW>";

    @BeforeEach
    void setUp() throws Exception {
        objectMapper = new ObjectMapper();

        outboundMappings = loadMappingsFromFile(OUTBOUND_MAPPINGS_PATH);
        // A missing fixture must fail loudly instead of making every findMapping() fail obscurely.
        assertFalse(outboundMappings.isEmpty(), "Fixture " + OUTBOUND_MAPPINGS_PATH + " must contain mappings");

        jsonataProcessor = new JSONataOutboundProcessor(mappingService);
        substitutionProcessor = new SubstitutionResultOutboundProcessor(c8yAgent, mappingService);

        when(serviceConfiguration.getLogPayload()).thenReturn(false);
        when(serviceConfiguration.getLogSubstitution()).thenReturn(false);

        ManagedObjectRepresentation mockDevice = new ManagedObjectRepresentation();
        mockDevice.setId(new GId(SOURCE_ID));
        ExternalIDRepresentation mockExternalIdRep = new ExternalIDRepresentation();
        mockExternalIdRep.setManagedObject(mockDevice);
        when(c8yAgent.resolveGlobalId2ExternalId(eq(TEST_TENANT), any(GId.class), anyString(), anyBoolean()))
                .thenReturn(mockExternalIdRep);
    }

    // ========== EXTRACTION: EXACT PROCESSING-CACHE CONTENT ==========

    @Test
    void mapping51_extractsPayloadFieldsIdentityAndTopicLevel() throws Exception {
        // Mapping 51: publishTopic evt/outbound/#; c8ySourceId -> _TOPIC_LEVEL_[2], type -> eventType,
        // $now() -> time, bus_event -> bus_event, externalId -> deviceId
        Mapping mapping = findMapping("Mapping - 51");
        ProcessingContext<Object> context = newContext(mapping, eventPayload("c8y_BusEvent"), API.EVENT);

        jsonataProcessor.extractFromSource(context);

        Map<String, List<SubstituteValue>> cache = context.getProcessingCache();
        assertEquals(List.of("_TOPIC_LEVEL_[2]", "bus_event", "deviceId", "eventType", "time"),
                cache.keySet().stream().sorted().toList(), "one cache entry per substitution target");
        assertCached(cache, "_TOPIC_LEVEL_[2]", SOURCE_ID);
        assertCached(cache, "bus_event", "stop_event");
        assertCached(cache, "deviceId", EXTERNAL_ID);
        assertCached(cache, "eventType", "c8y_BusEvent");
        assertEquals(1, cache.get("time").size());
        assertIsNow(cache.get("time").get(0).getValue());
        assertTrue(context.getErrors().isEmpty(), "no errors expected: " + context.getErrors());
    }

    @Test
    void mapping52_operationMappingExtractsFromTheOperationPayload() throws Exception {
        // Mapping 52 is an OPERATION mapping: c8ySourceId -> c8y_Id, bus_opp -> description
        Mapping mapping = findMapping("Mapping - 52");
        assertEquals(API.OPERATION, mapping.getTargetAPI());
        Map<String, Object> payload = new HashMap<>();
        payload.put("deviceId", SOURCE_ID);
        payload.put("bus_opp", "New engine restart operation!");
        payload.put("c8y_Restart", new HashMap<>());
        ProcessingContext<Object> context = newContext(mapping, payload, API.OPERATION);

        jsonataProcessor.extractFromSource(context);

        Map<String, List<SubstituteValue>> cache = context.getProcessingCache();
        assertEquals(List.of("_TOPIC_LEVEL_[2]", "c8y_Id", "description"),
                cache.keySet().stream().sorted().toList());
        assertCached(cache, "c8y_Id", SOURCE_ID);
        assertCached(cache, "description", "New engine restart operation!");
        assertCached(cache, "_TOPIC_LEVEL_[2]", EXTERNAL_ID);
    }

    @Test
    void missingSourceFieldIsCachedAsNullAndIgnored() throws Exception {
        // payload without bus_event: the substitution bus_event -> bus_event extracts null (type IGNORE)
        Mapping mapping = findMapping("Mapping - 51");
        Map<String, Object> payload = eventPayload("c8y_BusEvent");
        payload.remove("bus_event");
        ProcessingContext<Object> context = newContext(mapping, payload, API.EVENT);

        jsonataProcessor.extractFromSource(context);

        List<SubstituteValue> values = context.getProcessingCache().get("bus_event");
        assertNotNull(values, "bus_event must be cached even when missing, keys: "
                + context.getProcessingCache().keySet());
        assertEquals(1, values.size());
        assertEquals(null, values.get(0).getValue(), "missing source extracts to null");
        assertEquals(SubstituteValue.TYPE.IGNORE, values.get(0).getType());
    }

    // ========== SUBSTITUTION: EXACT REQUESTS ==========

    /**
     * Golden test over all outbound sample mappings: request body, resolved publish topic, source id
     * and request API. For an event mapping the topic wildcard {@code #} is replaced by the value of
     * the {@code _TOPIC_LEVEL_[2]} substitution.
     */
    @ParameterizedTest(name = "[{index}] {0}")
    @MethodSource("expectedRequests")
    void sampleMapping_producesExactRequest(String mappingName, API api, Map<String, Object> notification,
            String expectedTopic, String expectedBody, String expectedKey) throws Exception {
        Mapping mapping = findMapping(mappingName);
        ProcessingContext<Object> context = newContext(mapping, new HashMap<>(notification), api);
        context.setTopic(mapping.getPublishTopic());

        jsonataProcessor.extractFromSource(context);
        substitutionProcessor.process(context);

        assertTrue(context.getErrors().isEmpty(), mappingName + " must not produce errors: " + context.getErrors());
        assertEquals(1, context.getRequests().size(), mappingName + ": number of requests");
        DynamicMapperRequest request = context.getRequests().get(0);
        assertEquals(expectedTopic, context.getResolvedPublishTopic(), mappingName + ": resolved publish topic");
        assertEquals(expectedTopic, request.getPublishTopic(), mappingName + ": topic carried by the request");
        assertEquals(SOURCE_ID, request.getSourceId(), mappingName + ": source id on the request");
        assertEquals(api, request.getApi(), mappingName + ": request API");
        assertEquals(RequestMethod.POST, request.getMethod());
        assertEquals(expectedKey, context.getKey(), mappingName + ": broker message key");
        assertJson(expectedBody, request.getRequest(), mappingName);
    }

    static Stream<Arguments> expectedRequests() {
        Map<String, Object> busEvent = new HashMap<>(Map.of("id", "999", "type", "c8y_BusEvent",
                "text", "Bus was stopped", "time", "2025-01-19T10:00:00.000Z", "bus_event", "stop_event",
                "source", new HashMap<>(Map.of("id", SOURCE_ID))));
        Map<String, Object> busOperation = new HashMap<>(Map.of("deviceId", SOURCE_ID,
                "bus_opp", "New engine restart operation!", "c8y_Restart", new HashMap<>()));
        return Stream.of(
                // wildcard topic: '#' is replaced by the source id (_TOPIC_LEVEL_[2])
                Arguments.of("Mapping - 51", API.EVENT, busEvent, "evt/outbound/12345",
                        j("{'deviceId':'berlin_01','description':'This is a new test event.','time':'<NOW>',"
                                + "'eventType':'c8y_BusEvent','bus_event':'stop_event'}"), null),
                // static topic; _CONTEXT_DATA_.key carries the source id as the broker message key
                Arguments.of("Mapping - 54", API.EVENT, busEvent, "ednvcfnr-event",
                        j("{'deviceId':'berlin_01','description':'This is a new test event.','time':'<NOW>',"
                                + "'eventType':'c8y_BusEvent','bus_event':'stop_event'}"), SOURCE_ID),
                // '#' is replaced by the external id (_IDENTITY_.externalId -> _TOPIC_LEVEL_[2])
                Arguments.of("Mapping - 53", API.EVENT, busEvent, "evt/outDeviceId/berlin_01",
                        j("{'c8y_Id':'12345','description':'Bus was stopped','time':'<NOW>',"
                                + "'eventType':'c8y_BusEvent','bus_event':'stop_event'}"), null),
                Arguments.of("Mapping - 52", API.OPERATION, busOperation, "operation/outbound/berlin_01",
                        j("{'c8y_Id':'12345','description':'New engine restart operation!',"
                                + "'type':'bus_operation'}"), null));
    }

    @Test
    void sameMappingProducesTheValuesOfTheCurrentNotification() throws Exception {
        // guards against hard-coded output: a different notification gives a different request
        Mapping mapping = findMapping("Mapping - 53");
        Map<String, Object> notification = eventPayload("c8y_OtherEvent");
        notification.put("text", "Another text");
        notification.put("bus_event", "start_event");
        ProcessingContext<Object> context = newContext(mapping, notification, API.EVENT);
        context.setTopic(mapping.getPublishTopic());

        jsonataProcessor.extractFromSource(context);
        substitutionProcessor.process(context);

        assertEquals(1, context.getRequests().size());
        assertJson(j("{'c8y_Id':'12345','description':'Another text','time':'<NOW>',"
                + "'eventType':'c8y_OtherEvent','bus_event':'start_event'}"),
                context.getRequests().get(0).getRequest(), "Mapping - 53 with other payload");
    }

    @Test
    void missingSourceWithDefaultRepairWritesNullIntoTheTarget() throws Exception {
        // Mapping 53 without bus_event: the DEFAULT repair strategy writes null (not the template's
        // 'stop_event', and the field is not removed)
        Mapping mapping = findMapping("Mapping - 53");
        Map<String, Object> notification = eventPayload("c8y_BusEvent");
        notification.remove("bus_event");
        ProcessingContext<Object> context = newContext(mapping, notification, API.EVENT);
        context.setTopic(mapping.getPublishTopic());

        jsonataProcessor.extractFromSource(context);
        substitutionProcessor.process(context);

        assertEquals(1, context.getRequests().size());
        JsonNode body = objectMapper.readTree(context.getRequests().get(0).getRequest());
        assertTrue(body.has("bus_event") && body.get("bus_event").isNull(),
                "bus_event must be present as null, body: " + body);
        assertEquals("c8y_BusEvent", body.path("eventType").asText());
    }

    @Test
    @SuppressWarnings("unchecked")
    void aTopicLevelWithoutValueFailsInsteadOfPublishingToATopicEndingInNull() throws Exception {
        // Mapping 51 takes its topic level from _IDENTITY_.c8ySourceId. Without it the level extracts to
        // null; appending that would publish to the literal topic 'evt/outbound/null'.
        Mapping mapping = findMapping("Mapping - 51");
        ProcessingContext<Object> context = newContext(mapping, eventPayload("c8y_BusEvent"), API.EVENT);
        context.setTopic(mapping.getPublishTopic());
        ((Map<String, Object>) ((Map<String, Object>) context.getPayload()).get(Mapping.TOKEN_IDENTITY))
                .remove("c8ySourceId");

        jsonataProcessor.extractFromSource(context);
        substitutionProcessor.process(context);

        assertTrue(context.getRequests().isEmpty(),
                "no request may be created for an unresolvable topic, got: " + context.getRequests());
        assertEquals(1, context.getErrors().size(), "errors: " + context.getErrors());
        assertTrue(context.getErrors().get(0).getMessage().contains("topic level"),
                "the error must say which part of the topic has no value: " + context.getErrors().get(0).getMessage());
        assertEquals(null, context.getResolvedPublishTopic(), "no topic may be resolved");
    }

    @Test
    void aTopicLevelTargetWithNoCachedValueFailsInsteadOfPublishingToNotDefined() throws Exception {
        // A repair strategy that drops the value can leave the topic-level target with an empty cache list.
        // The generic fallback 'NOT_DEFINED' is useful in a request body, but in a topic it would publish
        // to 'evt/outbound/NOT_DEFINED'.
        Mapping mapping = findMapping("Mapping - 51");
        ProcessingContext<Object> context = newContext(mapping, eventPayload("c8y_BusEvent"), API.EVENT);
        context.setTopic(mapping.getPublishTopic());
        jsonataProcessor.extractFromSource(context);
        context.getProcessingCache().put("_TOPIC_LEVEL_[2]", new ArrayList<>());

        substitutionProcessor.process(context);

        assertTrue(context.getRequests().isEmpty(),
                "no request may be created for an unresolvable topic, got: " + context.getRequests());
        assertEquals(1, context.getErrors().size(), "errors: " + context.getErrors());
        assertTrue(context.getErrors().get(0).getMessage().contains("_TOPIC_LEVEL_[2]"),
                "the error must name the target: " + context.getErrors().get(0).getMessage());
    }

    @Test
    void aBodyFieldWithNoCachedValueStillGetsTheVisibleNotDefinedMarker() throws Exception {
        // Unchanged, deliberate behavior for ordinary targets: the gap stays visible in the request.
        Mapping mapping = findMapping("Mapping - 51");
        ProcessingContext<Object> context = newContext(mapping, eventPayload("c8y_BusEvent"), API.EVENT);
        context.setTopic(mapping.getPublishTopic());
        jsonataProcessor.extractFromSource(context);
        context.getProcessingCache().put("bus_event", new ArrayList<>());

        substitutionProcessor.process(context);

        assertTrue(context.getErrors().isEmpty(), "errors: " + context.getErrors());
        assertEquals(1, context.getRequests().size());
        assertEquals("NOT_DEFINED",
                objectMapper.readTree(context.getRequests().get(0).getRequest()).path("bus_event").asText());
    }

    @ParameterizedTest
    @EnumSource(value = RepairStrategy.class, names = { "REMOVE_IF_MISSING_OR_NULL", "IGNORE" })
    @SuppressWarnings("unchecked")
    void aMissingTopicLevelFailsWhateverTheRepairStrategyIs(RepairStrategy strategy) throws Exception {
        // REMOVE_IF_MISSING_OR_NULL would delete the level and shift the rest of the topic (out/+/cmd ->
        // out/cmd/cmd); IGNORE would leave the wildcard '#' in the published topic. Neither may reach a broker.
        Mapping mapping = findMapping("Mapping - 51");
        for (Substitution sub : mapping.getSubstitutions()) {
            if (sub.getPathTarget().startsWith(Mapping.TOKEN_TOPIC_LEVEL)) {
                sub.setRepairStrategy(strategy);
            }
        }
        ProcessingContext<Object> context = newContext(mapping, eventPayload("c8y_BusEvent"), API.EVENT);
        context.setTopic(mapping.getPublishTopic());
        ((Map<String, Object>) ((Map<String, Object>) context.getPayload()).get(Mapping.TOKEN_IDENTITY))
                .remove("c8ySourceId");

        jsonataProcessor.extractFromSource(context);
        substitutionProcessor.process(context);

        assertTrue(context.getRequests().isEmpty(),
                strategy + ": no request may be created, got: " + context.getRequests());
        assertEquals(1, context.getErrors().size(), "errors: " + context.getErrors());
        assertTrue(context.getErrors().get(0).getMessage().contains("_TOPIC_LEVEL_[2]"),
                context.getErrors().get(0).getMessage());
    }

    @Test
    @SuppressWarnings("unchecked")
    void anExplicitPublishTopicOverrideWinsOverAMissingTopicLevel() throws Exception {
        // The topic levels are not used when _CONTEXT_DATA_.publishTopic names the destination, so a
        // missing level must not fail the message.
        Mapping mapping = findMapping("Mapping - 51");
        Substitution override = Substitution.builder()
                .pathSource("'override/topic'")
                .pathTarget(Mapping.TOKEN_CONTEXT_DATA + ".publishTopic")
                .repairStrategy(RepairStrategy.DEFAULT)
                .expandArray(false)
                .build();
        Substitution[] withOverride = Arrays.copyOf(mapping.getSubstitutions(),
                mapping.getSubstitutions().length + 1);
        withOverride[withOverride.length - 1] = override;
        mapping.setSubstitutions(withOverride);
        ProcessingContext<Object> context = newContext(mapping, eventPayload("c8y_BusEvent"), API.EVENT);
        context.setTopic(mapping.getPublishTopic());
        ((Map<String, Object>) ((Map<String, Object>) context.getPayload()).get(Mapping.TOKEN_IDENTITY))
                .remove("c8ySourceId");

        jsonataProcessor.extractFromSource(context);
        substitutionProcessor.process(context);

        assertTrue(context.getErrors().isEmpty(), "errors: " + context.getErrors());
        assertEquals(1, context.getRequests().size());
        assertEquals("override/topic", context.getResolvedPublishTopic());
        assertEquals("override/topic", context.getRequests().get(0).getPublishTopic());
    }

    // ========== NOTIFICATION FILTER ==========

    @Test
    void notificationFilterSelectsOnlyMatchingOutboundMappings() throws Exception {
        MappingCacheManager cacheManager = mock(MappingCacheManager.class);
        when(cacheManager.outboundMappingsView(TEST_TENANT)).thenReturn(outboundMappings);
        MappingResolverService resolver = new MappingResolverService(cacheManager, mock(InventoryFilterEvaluator.class));
        outboundMappings.forEach(m -> m.setActive(true));

        // The fixture filters match the shipped sample mappings: 'bus_event = "stop_event"' for the three
        // EVENT mappings and '$exists(bus_opp)' for the OPERATION mapping, so each sample mapping fires
        // for the notification in its own sample. The OPERATION mapping (52) is excluded by API.
        assertEquals(List.of("Mapping - 51", "Mapping - 54", "Mapping - 53"),
                resolveNames(resolver, API.EVENT, eventPayload("c8y_BusEvent")),
                "the mappings' own sample notification (bus_event = stop_event) selects the three EVENT mappings");

        Map<String, Object> otherValue = eventPayload("c8y_BusEvent");
        otherValue.put("bus_event", "start_event");
        assertEquals(List.of(), resolveNames(resolver, API.EVENT, otherValue),
                "a different bus_event value does not satisfy the filter");

        // bus_event missing -> filter result is undefined -> filtered out
        Map<String, Object> noBusEvent = eventPayload("c8y_BusEvent");
        noBusEvent.remove("bus_event");
        assertEquals(List.of(), resolveNames(resolver, API.EVENT, noBusEvent),
                "filter is not satisfied without the field");

        // OPERATION notification: bus_opp present (the sample carries a text) -> mapping 52 only; missing -> none
        assertEquals(List.of("Mapping - 52"), resolveNames(resolver, API.OPERATION,
                new HashMap<>(Map.of("bus_opp", "New engine restart operation!"))));
        assertEquals(List.of(), resolveNames(resolver, API.OPERATION, new HashMap<>(Map.of("other", "x"))));
    }

    @Test
    void notificationFilterExpressionIsEvaluatedAgainstTheNotification() throws Exception {
        MappingCacheManager cacheManager = mock(MappingCacheManager.class);
        Mapping mapping = findMapping("Mapping - 51");
        mapping.setActive(true);
        mapping.setFilterMapping("type = 'c8y_BusEvent' and bus_event = 'stop_event'");
        when(cacheManager.outboundMappingsView(TEST_TENANT)).thenReturn(List.of(mapping));
        MappingResolverService resolver = new MappingResolverService(cacheManager, mock(InventoryFilterEvaluator.class));

        assertEquals(List.of("Mapping - 51"), resolveNames(resolver, API.EVENT, eventPayload("c8y_BusEvent")));
        assertEquals(List.of(), resolveNames(resolver, API.EVENT, eventPayload("c8y_OtherEvent")),
                "type differs -> filtered out");
        Map<String, Object> otherValue = eventPayload("c8y_BusEvent");
        otherValue.put("bus_event", "start_event");
        assertEquals(List.of(), resolveNames(resolver, API.EVENT, otherValue), "bus_event differs -> filtered out");
    }

    // ========== HELPERS ==========

    private List<String> resolveNames(MappingResolverService resolver, API api, Map<String, Object> notification)
            throws Exception {
        C8YMessage message = new C8YMessage();
        message.setApi(api);
        message.setTenant(TEST_TENANT);
        message.setParsedPayload(notification);
        return resolver.resolveOutbound(TEST_TENANT, message).stream().map(Mapping::getName).toList();
    }

    private static String j(String singleQuotedJson) {
        return singleQuotedJson.replace('\'', '"');
    }

    private static Map<String, Object> eventPayload(String type) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("id", "999");
        payload.put("type", type);
        payload.put("text", "Bus was stopped");
        payload.put("time", "2025-01-19T10:00:00.000Z");
        payload.put("source", new HashMap<>(Map.of("id", SOURCE_ID)));
        payload.put("bus_event", "stop_event");
        return payload;
    }

    private static void assertCached(Map<String, List<SubstituteValue>> cache, String key, Object... expected) {
        List<SubstituteValue> values = cache.get(key);
        assertNotNull(values, "cache must contain '" + key + "', has: " + cache.keySet());
        assertEquals(List.of(expected), values.stream().map(SubstituteValue::getValue).toList(),
                "values cached for '" + key + "'");
    }

    private static void assertIsNow(Object value) {
        assertNotNull(value, "$now() must produce a value");
        Instant instant = Instant.parse(value.toString());
        assertTrue(Duration.between(instant, Instant.now()).abs().compareTo(Duration.ofMinutes(5)) < 0,
                "$now() should be close to the current time, was " + value);
    }

    /** Compares JSON trees; the {@value #NOW} marker in the expectation matches any current instant. */
    private void assertJson(String expectedJson, String actualJson, String message) throws IOException {
        assertNotNull(actualJson, message + ": request body");
        compare(objectMapper.readTree(expectedJson), objectMapper.readTree(actualJson), message + " $");
    }

    private void compare(JsonNode expected, JsonNode actual, String path) {
        if (expected.isObject()) {
            assertTrue(actual.isObject(), path + ": expected an object but was " + actual);
            assertEquals(fieldNames(expected), fieldNames(actual), path + ": field names");
            expected.fieldNames().forEachRemaining(n -> compare(expected.get(n), actual.get(n), path + "." + n));
        } else if (expected.isTextual() && NOW.equals(expected.asText())) {
            assertTrue(actual.isTextual(), path + ": expected a timestamp but was " + actual);
            assertIsNow(actual.asText());
        } else {
            assertEquals(expected, actual, path);
        }
    }

    private static List<String> fieldNames(JsonNode node) {
        List<String> names = new ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        return names.stream().sorted().toList();
    }

    private Mapping findMapping(String name) {
        return outboundMappings.stream()
                .filter(m -> name.equals(m.getName()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Mapping '" + name + "' missing in " + OUTBOUND_MAPPINGS_PATH));
    }

    private List<Mapping> loadMappingsFromFile(String relativePath) throws IOException {
        Path testClassPath = Paths.get(getClass().getProtectionDomain().getCodeSource().getLocation().getPath());
        // target/test-classes -> target -> dynamic-mapper-service -> project root
        Path projectRoot = testClassPath.getParent().getParent().getParent();
        File file = projectRoot.resolve(relativePath).normalize().toFile();
        if (!file.exists()) {
            return List.of();
        }
        return objectMapper.readValue(Files.readString(file.toPath()), new TypeReference<List<Mapping>>() {
        });
    }

    /** Builds the context the way EnrichmentOutboundProcessor hands it to extraction (with _IDENTITY_). */
    private ProcessingContext<Object> newContext(Mapping mapping, Map<String, Object> payload, API api) {
        Map<String, Object> identity = new HashMap<>();
        identity.put("externalId", EXTERNAL_ID);
        identity.put("externalIdType", "c8y_Serial");
        identity.put("c8ySourceId", SOURCE_ID);
        payload.put(Mapping.TOKEN_IDENTITY, identity);

        return ProcessingContext.<Object>builder()
                .tenant(TEST_TENANT)
                .mapping(mapping)
                .payload(payload) // MUST be Map<String, Object> for JSONata
                .serviceConfiguration(serviceConfiguration)
                .api(api)
                .sourceId(SOURCE_ID)
                .sendPayload(true)
                .testing(true)
                .build();
    }
}
