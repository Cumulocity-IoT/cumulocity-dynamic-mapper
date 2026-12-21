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

import static com.dashjoin.jsonata.Jsonata.jsonata;

import dynamic.mapper.configuration.ServiceConfiguration;
import dynamic.mapper.model.Mapping;
import dynamic.mapper.processor.CommonProcessor;
import dynamic.mapper.processor.model.C8YMessage;
import dynamic.mapper.processor.runtime.ProcessingContext;
import dynamic.mapper.processor.util.PayloadCopy;
import jakarta.validation.constraints.NotNull;

import dynamic.mapper.model.Substitution;
import dynamic.mapper.model.TransformationType;

import lombok.extern.slf4j.Slf4j;

@Slf4j
public abstract class BaseProcessor extends CommonProcessor {

    protected static final String EXTERNAL_ID_TOKEN = "_externalId_";

    protected Object extractContent(ProcessingContext<?> context, Object payloadJsonNode,
            String payloadAsString, @NotNull String ps) {
        Object extractedSourceContent = null;
        try {
            // var expr = jsonata(mapping.transformGenericPath2C8YPath(ps));
            var expr = jsonata(ps);
            extractedSourceContent = expr.evaluate(payloadJsonNode);
        } catch (Exception e) {
            log.error("{} - EvaluateRuntimeException for: {}, {}: ", context.getTenant(),
                    ps,
                    payloadAsString != null ? payloadAsString
                            : Substitution.toPrettyJsonString(payloadJsonNode),
                    e);
        }
        return extractedSourceContent;
    }

    /**
     * Only a Smart Function may share the nested containers of the source: it sees the payload through lazy views
     * that copy on write. JSONata and the default substitution put extracted source objects into the target and then
     * write below them (a copy of {@code reading} to {@code out}, then a value to {@code out.value}), a Java extension
     * gets the real maps, and test mode normalizes the payload. All of those get a deep copy.
     */
    static boolean needsDeepCopy(Mapping mapping, Boolean testing) {
        return Boolean.TRUE.equals(testing)
                || !TransformationType.SMART_FUNCTION.equals(mapping.getTransformationType());
    }

    protected ProcessingContext<Object> createProcessingContextAsObject(String tenant, Mapping mapping,
            C8YMessage message, ServiceConfiguration serviceConfiguration, Boolean testing) {
        return ProcessingContext.<Object>builder()
                // Its own top level: the mappings of one notification run in parallel and enrichment writes its
                // tokens into the payload. Nested containers are shared only for a Smart Function (see needsDeepCopy).
                .payload(needsDeepCopy(mapping, testing)
                        ? PayloadCopy.deepCopy(message.getParsedPayload())
                        : PayloadCopy.shallowCopy(message.getParsedPayload()))
                .topic(mapping.getPublishTopic())
                .rawPayload(message.getPayload())
                .mappingType(mapping.getMappingType())
                .mapping(mapping)
                .sendPayload(message.getSendPayload())
                .testExternalIdPrefix(message.getTestExternalIdPrefix())
                .testing(testing)
                .tenant(tenant)
                .qos(mapping.getQos())
                .serviceConfiguration(serviceConfiguration)
                .api(message.getApi()).build();
    }

}