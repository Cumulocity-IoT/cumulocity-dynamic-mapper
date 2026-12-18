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
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import com.cumulocity.model.idtype.GId;
import com.cumulocity.rest.representation.identity.ExternalIDRepresentation;
import com.cumulocity.rest.representation.inventory.ManagedObjectRepresentation;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import dynamic.mapper.configuration.ServiceConfiguration;
import dynamic.mapper.core.C8YAgent;
import dynamic.mapper.mapping.MappingService;
import dynamic.mapper.model.API;
import dynamic.mapper.model.Direction;
import dynamic.mapper.model.DynamicMapperRequest;
import dynamic.mapper.model.Mapping;
import dynamic.mapper.model.status.MappingStatus;
import dynamic.mapper.processor.inbound.processor.FilterInboundProcessor;
import dynamic.mapper.processor.inbound.processor.JSONataInboundProcessor;
import dynamic.mapper.processor.inbound.processor.SubstitutionResultInboundProcessor;
import dynamic.mapper.processor.model.SubstituteValue;
import dynamic.mapper.processor.runtime.ProcessingContext;
import lombok.extern.slf4j.Slf4j;

/**
 * Integration tests that run the real inbound processors (JSONata extraction followed by the
 * substitution processor) against the sample mappings in {@code mappings-fixture-INBOUND.json}.
 *
 * <p>The sample mapping's own {@code sourceTemplate} is used as the payload and its
 * {@code mappingTopicSample} as the topic, so each expected value below can be derived by hand from
 * the fixture (substitution {@code pathSource -> pathTarget} applied to the source template). Only
 * the device lookup ({@link C8YAgent#resolveExternalId2GlobalId}, always resolving to managed object
 * {@code 12345}) is mocked. Mapping filters are covered with {@link FilterInboundProcessor}.
 *
 * <p>This complements MappingScenarioIntegrationTest, which validates configuration only.
 */
@Slf4j
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class MappingInboundExecutionIntegrationTest {

    @Mock
    private MappingService mappingService;

    @Mock
    private C8YAgent c8yAgent;

    @Mock
    private ServiceConfiguration serviceConfiguration;

    private JSONataInboundProcessor jsonataProcessor;
    private SubstitutionResultInboundProcessor substitutionProcessor;

    private ObjectMapper objectMapper;
    private List<Mapping> inboundMappings;

    private static final String TEST_TENANT = "testTenant";
    private static final String RESOLVED_DEVICE_ID = "12345";
    private static final String INBOUND_MAPPINGS_PATH = "dynamic-mapper-service/src/test/resources/mappings-fixture-INBOUND.json";
    /** Marks a value that comes from JSONata {@code $now()}: any ISO-8601 instant close to the current time. */
    private static final String NOW = "<NOW>";

    @BeforeEach
    void setUp() throws Exception {
        objectMapper = new ObjectMapper();

        inboundMappings = loadMappingsFromFile(INBOUND_MAPPINGS_PATH);
        // A missing fixture must fail loudly instead of making every findMapping() return null.
        assertFalse(inboundMappings.isEmpty(), "Fixture " + INBOUND_MAPPINGS_PATH + " must contain mappings");

        jsonataProcessor = new JSONataInboundProcessor(mappingService);
        // serviceRegistry is not exercised by these tests (no inventory-filter mappings)
        substitutionProcessor = new SubstitutionResultInboundProcessor(c8yAgent, mappingService, null, null);

        when(serviceConfiguration.getLogPayload()).thenReturn(false);
        when(serviceConfiguration.getLogSubstitution()).thenReturn(false);

        ManagedObjectRepresentation mockDevice = new ManagedObjectRepresentation();
        mockDevice.setId(new GId(RESOLVED_DEVICE_ID));
        ExternalIDRepresentation mockExternalIdRep = new ExternalIDRepresentation();
        mockExternalIdRep.setManagedObject(mockDevice);
        when(c8yAgent.resolveExternalId2GlobalId(eq(TEST_TENANT), any(), anyBoolean()))
                .thenReturn(mockExternalIdRep);
    }

    // ========== EXTRACTION: EXACT PROCESSING-CACHE CONTENT ==========

    @Test
    void mapping01_topicLevelsAndPayloadAreExtractedIntoTheCache() throws Exception {
        // sourceTemplate {"value":100}; topic /plant1/line1/device1_measure1_Type
        Mapping mapping = findMapping("Mapping - 01");
        ProcessingContext<Object> context = newContext(mapping, payload("{'value':100}"),
                "/plant1/line1/device1_measure1_Type");

        jsonataProcessor.extractFromSource(context);

        Map<String, List<SubstituteValue>> cache = context.getProcessingCache();
        assertEquals(List.of("_IDENTITY_.externalId", "measure1_Type.V.value", "time", "type"),
                sorted(cache.keySet()), "one cache entry per substitution target");
        assertCached(cache, "_IDENTITY_.externalId", "plant1_line1_device1");
        assertCached(cache, "type", "measure1_Type");
        assertCached(cache, "measure1_Type.V.value", 100);
        assertEquals(SubstituteValue.TYPE.NUMBER, cache.get("measure1_Type.V.value").get(0).getType());
        assertEquals(1, cache.get("time").size(), "$now() yields one value");
        assertIsNow(cache.get("time").get(0).getValue());
        assertTrue(context.getErrors().isEmpty(), "no errors expected: " + context.getErrors());
    }

    @Test
    void mapping02_arrayExpansionProducesOneCacheValuePerArrayItem() throws Exception {
        Mapping mapping = findMapping("Mapping - 02");
        // mea.values[0].value takes the FIRST value of EACH mea item: three mea items -> three values,
        // the second entry of the first item (5.6) must not appear
        ProcessingContext<Object> context = newContext(mapping, payload(
                "{'mea':["
                        + "{'tid':'uuid_01','values':[{'value':4.6,'timestamp':1744103621000},"
                        + "{'value':5.6,'timestamp':1744103648000}]},"
                        + "{'tid':'uuid_02','values':[{'value':6.6,'timestamp':1744103700000}]},"
                        + "{'tid':'uuid_03','values':[{'value':7.6,'timestamp':1744103800000}]}]}"),
                "devices/dev4711");

        jsonataProcessor.extractFromSource(context);

        Map<String, List<SubstituteValue>> cache = context.getProcessingCache();
        assertCached(cache, "_IDENTITY_.externalId", "dev4711");
        assertCached(cache, "c8y_ProcessLoadMeasurement.L.value", 4.6, 6.6, 7.6);
        assertCached(cache, "time",
                "2025-04-08T09:13:41.000Z", "2025-04-08T09:15:00.000Z", "2025-04-08T09:16:40.000Z");

        // and the substitution step creates one measurement per extracted value
        substitutionProcessor.process(context);
        assertEquals(3, context.getRequests().size(), "one measurement per mea item");
        for (int i = 0; i < 3; i++) {
            JsonNode body = objectMapper.readTree(context.getRequests().get(i).getRequest());
            assertEquals(List.of(4.6, 6.6, 7.6).get(i), body.at("/c8y_ProcessLoadMeasurement/L/value").asDouble(), "value " + i);
            assertEquals("dev4711", context.getRequests().get(i).getExternalId());
        }
    }

    @Test
    void mapping02_nonExpandedSubstitutionKeepsASingleValue() throws Exception {
        // a single array item must still produce exactly one value (no fan-out, no wrapping array)
        Mapping mapping = findMapping("Mapping - 02");
        ProcessingContext<Object> context = newContext(mapping, payload(
                "{'mea':[{'values':[{'value':4.6,'timestamp':1744103621000}]}]}"), "devices/dev4711");

        jsonataProcessor.extractFromSource(context);

        assertCached(context.getProcessingCache(), "c8y_ProcessLoadMeasurement.L.value", 4.6);
        assertCached(context.getProcessingCache(), "time", "2025-04-08T09:13:41.000Z");
    }

    @Test
    void mapping03_expressionConcatenationAndTopicLevel() throws Exception {
        // Topic "/hobart/freshway/scale" has the levels ["/", "hobart", "freshway", "scale"]
        Mapping mapping = findMapping("Mapping - 03");
        ProcessingContext<Object> context = newContext(mapping, payload(
                "{'line':'Bus-Berlin-Rom','operator':'EuroBus','capacity':64,'customType':'type_International'}"),
                "device/express/berlin_01");

        jsonataProcessor.extractFromSource(context);

        Map<String, List<SubstituteValue>> cache = context.getProcessingCache();
        assertEquals(List.of("_IDENTITY_.externalId", "capacity", "name", "type"), sorted(cache.keySet()));
        assertCached(cache, "_IDENTITY_.externalId", "berlin_01"); // _TOPIC_LEVEL_[2]
        assertCached(cache, "name", "EuroBus-Bus-Berlin-Rom"); // operator&"-"&line
        assertCached(cache, "type", "type_International");
        assertCached(cache, "capacity", 64);
    }

    @Test
    void mapping06_multiDeviceExpansionKeepsDevicesAndNamesAligned() throws Exception {
        Mapping mapping = findMapping("Mapping - 06");
        ProcessingContext<Object> context = newContext(mapping, payload(
                "{'device':['d1_id','d2_id'],'types':{'type_A':'type_A','type_B':'type_B'},"
                        + "'used_name':['Pressure_d1','Pressure_d2']}"),
                "multiarray/devices");

        jsonataProcessor.extractFromSource(context);

        Map<String, List<SubstituteValue>> cache = context.getProcessingCache();
        assertCached(cache, "_IDENTITY_.externalId", "d1_id", "d2_id");
        // used_name[0] contains 'd1' -> 'Special_i0' & 0, otherwise value & index
        assertCached(cache, "name", "Special_i00", "Pressure_d21");
        assertCached(cache, "type", "type_A");
    }

    @Test
    void mapping22_dollarTargetExpandsIntoOneObjectPerKeyValueEntry() throws Exception {
        Mapping mapping = findMapping("Mapping - 22");
        ProcessingContext<Object> context = newContext(mapping, payload(
                "{'values':[{'key':'velocidad_cabezal','value':136.34},{'key':'temperature','value':25}]}"),
                "v3/things/berlin_01");

        jsonataProcessor.extractFromSource(context);

        List<SubstituteValue> expanded = context.getProcessingCache().get("$");
        assertNotNull(expanded, "target '$' must be cached, keys: " + context.getProcessingCache().keySet());
        assertEquals(2, expanded.size(), "one object per key/value entry");
        assertEquals(Map.of("velocidad_cabezal", Map.of("Measurement", Map.of("value", 136.34, "unit", "U"))),
                expanded.get(0).getValue());
        assertEquals(Map.of("temperature", Map.of("Measurement", Map.of("value", 25, "unit", "U"))),
                expanded.get(1).getValue());
    }

    @Test
    void mapping08_objectValueIsExtractedAsObjectAndMissingOneIsRemoved() throws Exception {
        Mapping mapping = findMapping("Mapping - 08");

        ProcessingContext<Object> present = newContext(mapping, payload(
                "{'msg_type':'c8y_BusStopEvent','txt':'Bus stopped','model':{'name':'MAN e-Bus'}}"),
                "eventObject/berlin_01");
        jsonataProcessor.extractFromSource(present);
        assertCached(present.getProcessingCache(), "customProperties", Map.of("name", "MAN e-Bus"));
        assertEquals(SubstituteValue.TYPE.OBJECT, present.getProcessingCache().get("customProperties").get(0).getType());

        ProcessingContext<Object> missing = newContext(mapping, payload(
                "{'msg_type':'c8y_BusStopEvent','txt':'Bus stopped'}"), "eventObject/berlin_01");
        jsonataProcessor.extractFromSource(missing);
        List<SubstituteValue> values = missing.getProcessingCache().get("customProperties");
        assertNotNull(values, "customProperties must still be cached when the source is missing");
        assertEquals(1, values.size());
        assertEquals(null, values.get(0).getValue(), "missing source extracts to null");
    }

    @Test
    void failingExpressionIsReportedAsAnErrorNotAsAnEmptyCache() throws Exception {
        Mapping mapping = findMapping("Mapping - 01");
        mapping.getSubstitutions()[3].setPathSource("value &&& (");
        ProcessingContext<Object> context = newContext(mapping, payload("{'value':100}"),
                "/plant1/line1/device1_measure1_Type");

        // process() routes the exception through handleProcessingError, extractFromSource() throws it
        jsonataProcessor.process(context);

        assertEquals(1, context.getErrors().size(), "a syntax error in a substitution must be recorded once");
        assertTrue(context.getErrors().get(0).getMessage().contains("value &&& ("),
                "error should name the offending expression: " + context.getErrors().get(0).getMessage());
    }

    // ========== SUBSTITUTION: EXACT REQUESTS ==========

    /**
     * Golden test: for every JSON sample mapping the expected requests (API, external id, body) are
     * written out in full. {@value #NOW} stands for a {@code $now()} timestamp.
     */
    @ParameterizedTest(name = "[{index}] {0}")
    @MethodSource("expectedRequests")
    void sampleMapping_producesExactRequests(String mappingName, API expectedApi, String topic, String sourceId,
            List<String> expectedExternalIds, List<String> expectedBodies) throws Exception {
        Mapping mapping = findMapping(mappingName);
        assertEquals(expectedApi, mapping.getTargetAPI(), "target API of " + mappingName);
        Map<String, Object> payload = objectMapper.readValue(mapping.getSourceTemplate(),
                new TypeReference<Map<String, Object>>() {
                });

        ProcessingContext<Object> context = newContext(mapping, payload, topic);
        jsonataProcessor.extractFromSource(context);
        substitutionProcessor.process(context);

        assertTrue(context.getErrors().isEmpty(), mappingName + " must not produce errors: " + context.getErrors());
        List<DynamicMapperRequest> requests = context.getRequests();
        assertEquals(expectedBodies.size(), requests.size(), mappingName + ": number of requests");
        assertEquals(sourceId, context.getSourceId(), mappingName + ": resolved source id");
        List<String> externalIds = new ArrayList<>();
        for (int i = 0; i < requests.size(); i++) {
            DynamicMapperRequest request = requests.get(i);
            assertEquals(expectedApi, request.getApi(), mappingName + " request " + i + ": API");
            externalIds.add(request.getExternalId());
            assertJson(expectedBodies.get(i), request.getRequest(), mappingName + " request " + i);
        }
        assertEquals(expectedExternalIds, externalIds, mappingName + ": external id per request");
    }

    static Stream<Arguments> expectedRequests() {
        return Stream.of(
                Arguments.of("Mapping - 01", API.MEASUREMENT, "/plant1/line1/device1_measure1_Type", "12345",
                        List.of("plant1_line1_device1"),
                        List.of(j("{'measure1_Type':{'V':{'value':100,'unit':'C'}},'time':'<NOW>',"
                                + "'type':'measure1_Type','source':{'id':'12345'}}"))),
                // two array items -> two measurements, one device
                Arguments.of("Mapping - 02", API.MEASUREMENT, "devices/device_best_01", "12345",
                        List.of("device_best_01", "device_best_01"),
                        List.of(j("{'c8y_ProcessLoadMeasurement':{'L':{'value':4.6,'unit':'%'}},"
                                + "'time':'2022-03-29T13:58:05.347Z','source':{'id':'12345'},"
                                + "'type':'c8y_ProcessLoadMeasurement'}"),
                                j("{'c8y_ProcessLoadMeasurement':{'L':{'value':5.6,'unit':'%'}},"
                                        + "'time':'2022-03-29T14:14:45.347Z','source':{'id':'12345'},"
                                        + "'type':'c8y_ProcessLoadMeasurement'}"))),
                // inventory requests carry no source id: the device is created/updated by external id
                Arguments.of("Mapping - 03", API.INVENTORY, "device/express/berlin_01", null,
                        List.of("berlin_01"),
                        List.of(j("{'c8y_IsDevice':{},'com_cumulocity_model_Agent':{},'name':'EuroBus-Bus-Berlin-Rom',"
                                + "'type':'type_International','capacity':64,'id':'909090',"
                                + "'time':'2022-08-05T00:14:49.389+02:00'}"))),
                Arguments.of("Mapping - 04", API.EVENT, "event/berlin_01", "12345",
                        List.of("berlin_01"),
                        List.of(j("{'source':{'id':'12345'},'text':'Bus stopped at petrol station today!',"
                                + "'time':'<NOW>','type':'c8y_BusStopEvent'}"))),
                Arguments.of("Mapping - 05", API.MEASUREMENT, "measurement/berlin_01/gazoline", "12345",
                        List.of("berlin_01"),
                        List.of(j("{'c8y_FuelMeasurement':{'L':{'value':65,'unit':'L'}},'time':'<NOW>',"
                                + "'type':'c8y_FuelMeasurement','source':{'id':'12345'}}"))),
                // two devices -> two inventory requests, names aligned with the devices
                Arguments.of("Mapping - 06", API.INVENTORY, "multiarray/devices", null,
                        List.of("d1_id", "d2_id"),
                        List.of(j("{'c8y_IsDevice':{},'name':'Special_i00','type':'type_A'}"),
                                j("{'c8y_IsDevice':{},'name':'Pressure_d21','type':'type_A'}"))),
                // model is present -> REMOVE_IF_MISSING_OR_NULL keeps it, as an object
                Arguments.of("Mapping - 08", API.EVENT, "eventObject/berlin_01", "12345",
                        List.of("berlin_01"),
                        List.of(j("{'text':'Bus stopped at petrol station today!','time':'2022-08-05T00:14:49.389+02:00',"
                                + "'type':'c8y_BusStopEvent','customProperties':{'name':'MAN e-Bus'},"
                                + "'source':{'id':'12345'}}"))),
                // fuel*3.78541; oil present -> c8y_OilMeasurement is filled
                Arguments.of("Mapping - 09", API.MEASUREMENT, "measurementObject/berlin_01/gazoline", "12345",
                        List.of("berlin_01"),
                        List.of(j("{'c8y_FuelMeasurement':{'Tank':{'value':246.05165000000002,'unit':'l'}},"
                                + "'c8y_OilMeasurement':{'Motor':{'value':4.5,'unit':'l'}},'time':'<NOW>',"
                                + "'type':'c8y_FuelMeasurement','source':{'id':'12345'}}"))),
                Arguments.of("Mapping - 11", API.OPERATION, "operation/berlin_01", "12345",
                        List.of("berlin_01"),
                        List.of(j("{'description':'Special operation restart_<NOW>','type':'maker_Vibration_Sensor',"
                                + "'deviceId':'12345'}"))),
                Arguments.of("Mapping - 13", API.INVENTORY, "device/update/berlin_01", null,
                        List.of("berlin_01"),
                        List.of(j("{'type':'type_Overnight'}"))),
                Arguments.of("Mapping - 16", API.MEASUREMENT, "panel", "12345",
                        List.of("863859042393327"),
                        List.of(j("{'c8y_TemperatureMeasurement':{'T':{'value':90,'unit':'C'}},'time':'<NOW>',"
                                + "'type':'c8y_TemperatureMeasurement','source':{'id':'12345'}}"))),
                Arguments.of("Mapping - 17", API.EVENT, "panel", "12345",
                        List.of("863859042393327"),
                        List.of(j("{'text':'New device status: BTR!','time':'<NOW>','type':'c8y_GeneralPanelEvent',"
                                + "'source':{'id':'12345'}}"))),
                Arguments.of("Mapping - 18", API.MEASUREMENT, "flexM/berlin_01/gazoline", "12345",
                        List.of("berlin_01"),
                        List.of(j("{'Airsensor':{'Humidity':{'value':10,'unit':'%'}},'time':'<NOW>',"
                                + "'type':'Airsensor_type','source':{'id':'12345'}}"))),
                Arguments.of("Mapping - 19", API.ALARM, "alarm/tires", "12345",
                        List.of("berlin_01"),
                        List.of(j("{'type':'c8y_FlatTireAlarm','text':'Left rear tire loses air!','severity':'MAJOR',"
                                + "'status':'ACTIVE','time':'2022-03-19T12:03:27.845Z','source':{'id':'12345'}}"))),
                // '$' target: the key/value array becomes sibling fragments of one measurement
                Arguments.of("Mapping - 21", API.MEASUREMENT, "v2/things/berlin_01", "12345",
                        List.of("berlin_01"),
                        List.of(j("{'time':'<NOW>','type':'c8y_FlexibleMeasurement',"
                                + "'velocidad_cabezal':{'Measurement':{'value':136.34,'key':'U'}},"
                                + "'temperature':{'Measurement':{'value':25,'key':'U'}},'source':{'id':'12345'}}"))),
                // same payload with an expanded '$' target: one measurement per key/value entry
                Arguments.of("Mapping - 22", API.MEASUREMENT, "v3/things/berlin_01", "12345",
                        List.of("berlin_01", "berlin_01"),
                        List.of(j("{'time':'<NOW>','type':'c8y_FlexibleMeasurement',"
                                + "'velocidad_cabezal':{'Measurement':{'value':136.34,'unit':'U'}},"
                                + "'source':{'id':'12345'}}"),
                                j("{'time':'<NOW>','type':'c8y_FlexibleMeasurement',"
                                        + "'temperature':{'Measurement':{'value':25,'unit':'U'}},"
                                        + "'source':{'id':'12345'}}"))),
                Arguments.of("Mapping - 23", API.MEASUREMENT, "datalogger/0018", "12345",
                        List.of("0018"),
                        List.of(j("{'onguardMeasurement':{'Product1_Flow':{'value':14.93,'unit':'l/h'},"
                                + "'Water_Flow':{'value':18.54,'unit':'l/h'},"
                                + "'Product2_Flow':{'value':272.9,'unit':'l/h'}},"
                                + "'time':'2024-06-18T13:20:45.000Z','type':'onguardMeasurement',"
                                + "'source':{'id':'12345'}}"))),
                // c8ySourceId is used as-is: no external id lookup, so no external id on the request
                Arguments.of("Mapping - 25", API.ALARM, "alarm/tires_c8ySourceId", "10203040",
                        Collections.singletonList(null),
                        List.of(j("{'type':'c8y_FlatTireAlarm','text':'Left rear tire loses air!','severity':'MAJOR',"
                                + "'status':'ACTIVE','time':'2022-03-19T12:03:27.845Z','source':{'id':'10203040'}}"))));
    }

    @Test
    void optionalFragmentIsRemovedWhenItsSourceIsMissing() throws Exception {
        // Mapping 09: oil is absent -> (oil ? {...} : null) is null -> REMOVE_IF_MISSING_OR_NULL drops the fragment
        Mapping mapping = findMapping("Mapping - 09");
        ProcessingContext<Object> context = newContext(mapping,
                payload("{'fuel':10,'ts':'2022-08-05T00:14:49.389+02:00','mea':'c8y_FuelMeasurement'}"),
                "measurementObject/berlin_01/gazoline");

        jsonataProcessor.extractFromSource(context);
        substitutionProcessor.process(context);

        assertEquals(1, context.getRequests().size());
        JsonNode body = objectMapper.readTree(context.getRequests().get(0).getRequest());
        assertEquals(37.8541, body.at("/c8y_FuelMeasurement/Tank/value").asDouble(), 1e-9, "fuel*3.78541");
        assertTrue(body.path("c8y_OilMeasurement").isMissingNode(),
                "c8y_OilMeasurement must be removed, got: " + body);
    }

    @Test
    void mappingDrivenByASourceIdFailsWhenNoDeviceCanBeResolved() throws Exception {
        // Mapping 05: device lookup returns nothing and createNonExistingDevice is false -> error, no request
        when(c8yAgent.resolveExternalId2GlobalId(eq(TEST_TENANT), any(), anyBoolean())).thenReturn(null);
        Mapping mapping = findMapping("Mapping - 05");
        ProcessingContext<Object> context = newContext(mapping,
                payload("{'fuel':65,'ts':'2022-08-05T00:14:49.389+02:00','mea':'c8y_FuelMeasurement'}"),
                "measurement/unknown_device/gazoline");
        when(mappingService.getMappingStatus(eq(TEST_TENANT), any()))
                .thenReturn(new MappingStatus(mapping.getId(), mapping.getName(),
                        mapping.getIdentifier(), Direction.INBOUND, mapping.getMappingTopic(),
                        "", 0L, 0L, 0L, null));

        jsonataProcessor.extractFromSource(context);
        substitutionProcessor.process(context);

        assertTrue(context.getRequests().isEmpty(), "no request may be created for an unknown device");
        assertEquals(1, context.getErrors().size(), "errors: " + context.getErrors());
        assertTrue(context.getErrors().get(0).getMessage().contains("createNonExistingDevice is disabled"),
                "error should explain the disabled device creation: " + context.getErrors().get(0).getMessage());
    }

    // ========== MAPPING FILTER ==========

    @Test
    void mappingFilterLetsMatchingMessageThroughAndDropsTheOther() throws Exception {
        FilterInboundProcessor filter = new FilterInboundProcessor(null, null);
        Mapping mapping = findMapping("Mapping - 05");
        mapping.setFilterMapping("fuel > 50");

        // passing message: filter true -> processing continues and a request is produced
        ProcessingContext<Object> passing = newContext(mapping,
                payload("{'fuel':65,'ts':'2022-08-05T00:14:49.389+02:00','mea':'c8y_FuelMeasurement'}"),
                "measurement/berlin_01/gazoline");
        filter.process(passing);
        assertFalse(passing.isIgnoreFurtherProcessing(), "fuel=65 satisfies 'fuel > 50'");
        assertTrue(passing.getWarnings().isEmpty(), "no warning expected: " + passing.getWarnings());
        jsonataProcessor.extractFromSource(passing);
        substitutionProcessor.process(passing);
        assertEquals(1, passing.getRequests().size());
        assertJson(j("{'c8y_FuelMeasurement':{'L':{'value':65,'unit':'L'}},'time':'<NOW>',"
                + "'type':'c8y_FuelMeasurement','source':{'id':'12345'}}"),
                passing.getRequests().get(0).getRequest(), "passing message");

        // filtered-out message: filter false -> flagged to be ignored, warning names the filter
        ProcessingContext<Object> dropped = newContext(mapping,
                payload("{'fuel':10,'ts':'2022-08-05T00:14:49.389+02:00','mea':'c8y_FuelMeasurement'}"),
                "measurement/berlin_01/gazoline");
        filter.process(dropped);
        assertTrue(dropped.isIgnoreFurtherProcessing(), "fuel=10 must be filtered out by 'fuel > 50'");
        assertEquals(List.of("Payload will be ignored due to filter: fuel > 50"), dropped.getWarnings());
        assertTrue(dropped.getRequests().isEmpty(), "a filtered-out message creates no request");
    }

    @Test
    void mappingFilterWithUnparseableExpressionFailsClosed() throws Exception {
        FilterInboundProcessor filter = new FilterInboundProcessor(null, null);
        Mapping mapping = findMapping("Mapping - 05");
        mapping.setFilterMapping("fuel >>> (");
        ProcessingContext<Object> context = newContext(mapping, payload("{'fuel':65}"),
                "measurement/berlin_01/gazoline");

        filter.process(context);

        assertTrue(context.isIgnoreFurtherProcessing(), "a broken filter must drop the message");
        assertEquals(List.of("Payload will be ignored - filter evaluation failed: fuel >>> ("),
                context.getWarnings());
    }

    // ========== ARRAY-ROOT PAYLOAD ==========

    /**
     * Mapping 07 has a JSON-array root payload. The test context needs a Map payload, so the array is
     * wrapped under {@code __root__} and the first element's fields are flattened next to it, which is
     * what lets {@code $[0].devicePath} resolve. Only the externalId substitution is meaningful then;
     * the {@code $[]....} paths are asserted as they evaluate against this Map.
     */
    @Test
    void mapping07_arrayRootPayload() throws Exception {
        Mapping mapping = findMapping("Mapping - 07");
        List<Object> arrayPayload = objectMapper.readValue(mapping.getSourceTemplate(),
                new TypeReference<List<Object>>() {
                });
        Map<String, Object> payload = new HashMap<>();
        payload.put("__root__", arrayPayload);
        @SuppressWarnings("unchecked")
        Map<String, Object> first = (Map<String, Object>) arrayPayload.get(0);
        payload.putAll(first);

        ProcessingContext<Object> context = newContext(mapping, payload, mapping.getMappingTopicSample());
        jsonataProcessor.extractFromSource(context);

        Map<String, List<SubstituteValue>> cache = context.getProcessingCache();
        assertEquals(List.of("_IDENTITY_.externalId", "c8y_TemperatureMeasurement.T.value", "time"),
                sorted(cache.keySet()));
        // $substringBefore($[0].devicePath, "_AL")
        assertCached(cache, "_IDENTITY_.externalId", "c2818e07-4c09-42f0-ba24-ddb712573ab5");
        assertEquals(API.MEASUREMENT, mapping.getTargetAPI());
    }

    // ========== HELPERS ==========

    /** Replaces single quotes by double quotes so JSON literals stay readable in Java. */
    private static String j(String singleQuotedJson) {
        return singleQuotedJson.replace('\'', '"');
    }

    private Map<String, Object> payload(String singleQuotedJson) throws IOException {
        return objectMapper.readValue(j(singleQuotedJson), new TypeReference<Map<String, Object>>() {
        });
    }

    private static List<String> sorted(Collection<String> keys) {
        return keys.stream().sorted().toList();
    }

    private static void assertCached(Map<String, List<SubstituteValue>> cache, String key, Object... expected) {
        List<SubstituteValue> values = cache.get(key);
        assertNotNull(values, "cache must contain '" + key + "', has: " + cache.keySet());
        List<Object> actual = values.stream().map(SubstituteValue::getValue).toList();
        assertEquals(List.of(expected), actual, "values cached for '" + key + "'");
    }

    private static void assertIsNow(Object value) {
        assertNotNull(value, "$now() must produce a value");
        Instant instant = Instant.parse(value.toString());
        assertTrue(Duration.between(instant, Instant.now()).abs().compareTo(Duration.ofMinutes(5)) < 0,
                "$now() should be close to the current time, was " + value);
    }

    /** Compares JSON trees; a {@value #NOW} marker in the expectation matches any current instant. */
    private void assertJson(String expectedJson, String actualJson, String message) throws IOException {
        assertNotNull(actualJson, message + ": request body");
        compare(objectMapper.readTree(expectedJson), objectMapper.readTree(actualJson), message + " $");
    }

    private void compare(JsonNode expected, JsonNode actual, String path) {
        if (expected.isObject()) {
            assertTrue(actual.isObject(), path + ": expected an object but was " + actual);
            assertEquals(sorted(fieldNames(expected)), sorted(fieldNames(actual)), path + ": field names");
            expected.fieldNames().forEachRemaining(name -> compare(expected.get(name), actual.get(name), path + "." + name));
        } else if (expected.isTextual() && expected.asText().contains(NOW)) {
            assertTrue(actual.isTextual(), path + ": expected a timestamp but was " + actual);
            String prefix = expected.asText().substring(0, expected.asText().indexOf(NOW));
            assertTrue(actual.asText().startsWith(prefix), path + ": expected prefix '" + prefix + "' in " + actual);
            assertIsNow(actual.asText().substring(prefix.length()));
        } else {
            assertEquals(expected, actual, path);
        }
    }

    private static List<String> fieldNames(JsonNode node) {
        List<String> names = new ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    private Mapping findMapping(String name) {
        return inboundMappings.stream()
                .filter(m -> name.equals(m.getName()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Mapping '" + name + "' missing in " + INBOUND_MAPPINGS_PATH));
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

    /** Builds the context the way the enrichment/deserialization steps would hand it to extraction. */
    private ProcessingContext<Object> newContext(Mapping mapping, Map<String, Object> payload, String topic) {
        // _TOPIC_LEVEL_ is normally added by EnrichmentInboundProcessor
        payload.put(Mapping.TOKEN_TOPIC_LEVEL, Mapping.splitTopicExcludingSeparatorAsList(topic, false));
        return ProcessingContext.<Object>builder()
                .tenant(TEST_TENANT)
                .mapping(mapping)
                .payload(payload) // MUST be Map<String, Object> for JSONata
                .serviceConfiguration(serviceConfiguration)
                .topic(topic)
                .clientId("test-client-001")
                .testing(true)
                .api(mapping.getTargetAPI())
                .build();
    }
}
