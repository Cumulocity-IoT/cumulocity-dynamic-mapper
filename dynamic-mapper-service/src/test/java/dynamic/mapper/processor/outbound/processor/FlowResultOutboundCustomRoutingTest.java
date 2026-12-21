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
package dynamic.mapper.processor.outbound.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Value;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.bind.annotation.RequestMethod;

import com.fasterxml.jackson.databind.ObjectMapper;

import dynamic.mapper.configuration.ServiceConfiguration;
import dynamic.mapper.core.C8YAgent;
import dynamic.mapper.mapping.MappingService;
import dynamic.mapper.model.API;
import dynamic.mapper.model.Direction;
import dynamic.mapper.model.DynamicMapperRequest;
import dynamic.mapper.model.Mapping;
import dynamic.mapper.model.MappingType;
import dynamic.mapper.model.Qos;
import dynamic.mapper.model.Substitution;
import dynamic.mapper.model.TransformationType;
import dynamic.mapper.model.status.MappingStatus;
import dynamic.mapper.processor.model.CumulocityObject;
import dynamic.mapper.processor.model.CumulocityType;
import dynamic.mapper.processor.model.DeviceMessage;
import dynamic.mapper.processor.model.MappingAction;
import dynamic.mapper.processor.runtime.ProcessingContext;
import dynamic.mapper.processor.util.JavaScriptInteropHelper;

/**
 * Custom routing of an outbound Smart Function: the result is sent to a tenant microservice under
 * {@code /service/} instead of a broker topic. Uses the production {@link FlowResultOutboundProcessor}
 * (the other outbound tests use a simplified subclass that skips this code).
 *
 * <p>A returned object with a {@code topic} is a {@link DeviceMessage} (the service path is its topic); one
 * without a {@code topic} is a {@link CumulocityObject} (the service path is its {@code targetPath}).
 */
class FlowResultOutboundCustomRoutingTest {

    private static final String TENANT = "tenantA";
    private static final ObjectMapper JSON = new ObjectMapper();

    private C8YAgent c8yAgent;
    private FlowResultOutboundProcessor processor;
    private ProcessingContext<Object> context;
    private Context graal;

    @BeforeEach
    void setUp() {
        MappingService mappingService = mock(MappingService.class);
        c8yAgent = mock(C8YAgent.class);
        processor = new FlowResultOutboundProcessor(mappingService, JSON, null);
        Mapping mapping = Mapping.builder()
                .id("m1").identifier("map-1").name("Mapping 1")
                .mappingType(MappingType.JSON).transformationType(TransformationType.SMART_FUNCTION)
                .targetAPI(API.MEASUREMENT).direction(Direction.OUTBOUND)
                .debug(true).active(true).qos(Qos.AT_MOST_ONCE)
                .publishTopic("out/topic")
                .substitutions(new Substitution[0])
                .build();
        when(mappingService.getMappingStatus(TENANT, mapping)).thenReturn(
                new MappingStatus("m1", "Mapping 1", "map-1", Direction.OUTBOUND, "t/#", "out", 0L, 0L, 0L, null));
        context = ProcessingContext.<Object>builder()
                .tenant(TENANT).mapping(mapping)
                .serviceConfiguration(mock(ServiceConfiguration.class))
                .payload(new HashMap<String, Object>()).clientId("client").build();
        graal = Context.newBuilder("js").allowAllAccess(true).option("engine.WarnInterpreterOnly", "false").build();
    }

    @AfterEach
    void tearDown() {
        graal.close();
    }

    private static Map<String, Object> map(Object... kv) {
        Map<String, Object> m = new HashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    private static CumulocityObject custom(String targetPath, MappingAction action, Object payload) {
        CumulocityObject o = new CumulocityObject();
        o.setCumulocityType(CumulocityType.CUSTOM);
        o.setTargetPath(targetPath);
        o.setAction(action);
        o.setPayload(payload);
        return o;
    }

    private static DeviceMessage customDeviceMessage(String topic, MappingAction action, Object payload) {
        DeviceMessage m = new DeviceMessage();
        m.setCumulocityType(CumulocityType.CUSTOM);
        m.setTopic(topic);
        m.setAction(action);
        m.setPayload(payload);
        return m;
    }

    private void run(Object flowResult) throws Exception {
        context.setFlowResult(flowResult);
        processor.process(context);
    }

    // ---- CumulocityObject with targetPath -------------------------------------------------------

    @Test
    void targetPathCallsTheServicePathWithoutDeviceResolution() throws Exception {
        run(custom("/service/my-ms/execute", MappingAction.CREATE, map("command", "restart")));

        assertEquals(1, context.getRequests().size());
        DynamicMapperRequest r = context.getRequests().get(0);
        assertEquals(API.CUSTOM, r.getApi());
        assertEquals("/service/my-ms/execute", r.getPathCumulocity());
        assertEquals(RequestMethod.POST, r.getMethod());
        assertEquals("restart", JSON.readValue(r.getRequest(), Map.class).get("command"));
        verify(c8yAgent, never()).resolveExternalId2GlobalId(anyString(), any(), anyBoolean());
    }

    @Test
    void theActionDecidesTheHttpMethod() throws Exception {
        run(List.of(
                custom("/service/a", MappingAction.CREATE, map("k", "v")),
                custom("/service/a", MappingAction.UPDATE, map("k", "v")),
                custom("/service/a", MappingAction.PATCH, map("k", "v")),
                custom("/service/a", MappingAction.DELETE, map("k", "v"))));

        assertEquals(List.of(RequestMethod.POST, RequestMethod.PUT, RequestMethod.PATCH, RequestMethod.DELETE),
                context.getRequests().stream().map(DynamicMapperRequest::getMethod).toList());
    }

    @Test
    void withoutAnActionTheMethodIsPost() throws Exception {
        run(custom("/service/a", null, map("k", "v")));

        assertEquals(RequestMethod.POST, context.getRequests().get(0).getMethod());
    }

    @Test
    void deleteWithoutPayloadSendsAJsonNullBody() throws Exception {
        run(custom("/service/a/1", MappingAction.DELETE, null));

        DynamicMapperRequest r = context.getRequests().get(0);
        assertEquals(RequestMethod.DELETE, r.getMethod());
        assertEquals("null", r.getRequest());
    }

    @Test
    void targetPathOutsideServicePrefixIsRejected() throws Exception {
        run(custom("/inventory/managedObjects", MappingAction.CREATE, map("k", "v")));

        assertTrue(context.getRequests().isEmpty());
        assertTrue(context.hasError());
        assertTrue(context.getErrors().get(0).getMessage().contains("must start with /service/"),
                context.getErrors().get(0).getMessage());
    }

    @Test
    void missingTargetPathIsRejected() throws Exception {
        run(custom(null, MappingAction.CREATE, map("k", "v")));

        assertTrue(context.getRequests().isEmpty());
        assertTrue(context.hasError());
    }

    // ---- DeviceMessage with cumulocityType "custom": the service path is the topic -------------

    @Test
    void deviceMessageTopicIsUsedAsTheServicePath() throws Exception {
        run(customDeviceMessage("/service/my-ms/ingest", MappingAction.UPDATE, map("k", "v")));

        assertEquals(1, context.getRequests().size());
        DynamicMapperRequest r = context.getRequests().get(0);
        assertEquals(API.CUSTOM, r.getApi());
        assertEquals("/service/my-ms/ingest", r.getPathCumulocity());
        assertEquals(RequestMethod.PUT, r.getMethod());
    }

    @Test
    void deviceMessageTopicOutsideServicePrefixIsRejected() throws Exception {
        run(customDeviceMessage("measurements/device-1", MappingAction.CREATE, map("k", "v")));

        assertTrue(context.getRequests().isEmpty());
        assertTrue(context.hasError());
        assertTrue(context.getErrors().get(0).getMessage().contains("must start with /service/"),
                context.getErrors().get(0).getMessage());
    }

    // ---- which kind of object a JavaScript result becomes ------------------------------------------

    @Test
    void anObjectWithATopicIsADeviceMessageSoTargetPathIsIgnored() {
        Value result = graal.eval("js",
                "({ cumulocityType: 'custom', action: 'create', topic: '/service/from-topic', "
                        + "targetPath: '/service/from-target-path', payload: { a: 1 } })");

        assertTrue(JavaScriptInteropHelper.isDeviceMessage(result));
        assertEquals("/service/from-topic", JavaScriptInteropHelper.convertToDeviceMessage(result).getTopic());
    }

    @Test
    void anObjectWithoutATopicIsACumulocityObjectCarryingTheTargetPath() {
        Value result = graal.eval("js",
                "({ cumulocityType: 'custom', action: 'create', targetPath: '/service/ms/x', payload: { a: 1 } })");

        assertFalse(JavaScriptInteropHelper.isDeviceMessage(result));
        assertTrue(JavaScriptInteropHelper.isCumulocityObject(result));
        assertEquals("/service/ms/x", JavaScriptInteropHelper.convertToCumulocityObject(result).getTargetPath());
    }
}
