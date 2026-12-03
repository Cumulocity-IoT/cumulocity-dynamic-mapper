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

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.commons.lang3.mutable.MutableInt;
import org.joda.time.DateTime;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.RequestMethod;

import com.jayway.jsonpath.DocumentContext;
import com.jayway.jsonpath.JsonPath;

import dynamic.mapper.configuration.ServiceConfiguration;
import dynamic.mapper.core.C8YAgent;
import dynamic.mapper.model.API;
import dynamic.mapper.model.Mapping;
import dynamic.mapper.model.status.MappingStatus;
import dynamic.mapper.processor.ProcessingException;
import dynamic.mapper.model.DynamicMapperRequest;
import dynamic.mapper.processor.runtime.ProcessingContext;
import dynamic.mapper.model.RepairStrategy;
import dynamic.mapper.processor.model.SubstituteValue;
import dynamic.mapper.processor.model.SubstituteValue.TYPE;
import dynamic.mapper.processor.util.OutboundRequestFinalizer;
import dynamic.mapper.processor.util.ProcessingResultHelper;
import dynamic.mapper.mapping.MappingService;
import dynamic.mapper.util.Utils;
import lombok.extern.slf4j.Slf4j;

import com.cumulocity.model.idtype.GId;
import com.cumulocity.rest.representation.inventory.ManagedObjectRepresentation;

@Slf4j
@Component
public class SubstitutionResultOutboundProcessor extends BaseProcessor {

    private final C8YAgent c8yAgent;

    private final MappingService mappingService;

    public SubstitutionResultOutboundProcessor(C8YAgent c8yAgent, MappingService mappingService) {
        this.c8yAgent = c8yAgent;
        this.mappingService = mappingService;
    }

    public void process(ProcessingContext<?> context) throws Exception {
        String tenant = context.getTenant();
        Mapping mapping = context.getMapping();

        try {
            substituteInTargetAndCreateRequests(context);
        } catch (Exception e) {
            String errorMessage = String.format("Tenant %s - Error in substitution processor for mapping: %s: %s",
                    tenant, mapping.getName(), e.getMessage());
            log.error(errorMessage, e);
            context.addError(new ProcessingException(errorMessage, e));
            if (context.affectsMappingStatus()) {
                MappingStatus mappingStatus = mappingService.getMappingStatus(tenant, mapping);
                mappingStatus.incrementErrors();
                mappingService.increaseAndHandleFailureCount(tenant, mapping, mappingStatus);
            }
        }

    }

    /**
     * Perform substitution and create C8Y requests
     */
    private void substituteInTargetAndCreateRequests(ProcessingContext<?> context) throws Exception {

        /*
         * step 3 replace target with extract content from outbound payload
         */
        Mapping mapping = context.getMapping();
        String tenant = context.getTenant();
        ServiceConfiguration serviceConfiguration = context.getServiceConfiguration();

        Map<String, List<SubstituteValue>> processingCache = context.getProcessingCache();
        Set<String> pathTargets = processingCache.keySet();
        String targetTemplate = mapping.getTargetTemplate();
        if (mapping.getTargetTemplate().startsWith("[")) {
            targetTemplate = "{ \"TempArray\": " + mapping.getTargetTemplate() + "}";
        }
        DocumentContext payloadTarget = JsonPath.parse(targetTemplate);
        /*
         * step 0 patch payload with dummy property _TOPIC_LEVEL_ in case the content
         * is required in the payload for a substitution
         */
        List<String> splitTopicExAsList = Mapping.splitTopicExcludingSeparatorAsList(context.getTopic(), false);

        payloadTarget.put("$", Mapping.TOKEN_TOPIC_LEVEL, splitTopicExAsList);
        Map<String, String> cod;
        cod = new HashMap<String, String>() {
            {
                put(ProcessingContext.RETAIN, "false");
                put(Mapping.CONTEXT_DATA_KEY_NAME, Mapping.CONTEXT_DATA_KEY_PLACEHOLDER);
                put(Mapping.CONTEXT_DATA_METHOD_NAME, "POST");
                put("publishTopic", "");
            }
        };

        payloadTarget.put("$", Mapping.TOKEN_CONTEXT_DATA, cod);
        if (serviceConfiguration.getLogPayload() || mapping.getDebug()) {
            String patchedPayloadTarget = payloadTarget.jsonString();
            log.info("{} - Patched payload: {}", tenant, patchedPayloadTarget);
        }

        String deviceSource = context.getSourceId();

        // A topic level that has no usable value must never end up in the destination: 'NOT_DEFINED' or
        // 'null' would be published to, REMOVE_IF_MISSING_OR_NULL would delete the level and shift the rest
        // of the topic, and IGNORE would leave the wildcard in place. The problem is recorded here and only
        // raised below if no explicit _CONTEXT_DATA_.publishTopic override supplies the destination.
        String topicProblem = null;

        for (String pathTarget : pathTargets) {
            SubstituteValue substitute = new SubstituteValue(
                    "NOT_DEFINED", TYPE.TEXTUAL,
                    RepairStrategy.DEFAULT, false);
            boolean isTopicLevel = pathTarget.startsWith(Mapping.TOKEN_TOPIC_LEVEL);
            if (processingCache.get(pathTarget).size() > 0) {
                substitute = processingCache.get(pathTarget).get(0).clone();
                if (isTopicLevel && substitute.getValue() == null && topicProblem == null) {
                    topicProblem = topicLevelProblem(mapping, pathTarget, "has no value (missing or null in the message)");
                }
            } else if (isTopicLevel && topicProblem == null) {
                topicProblem = topicLevelProblem(mapping, pathTarget, "produced no value");
            }
            if (pathTarget.startsWith("["))
                pathTarget = "$.TempArray" + pathTarget;
            SubstituteValue.substituteValueInPayload(substitute, payloadTarget, pathTarget);
        }

        // An explicit publishTopic override decides the destination; topic levels are then not used.
        String publishTopicOverride = readPublishTopicOverride(payloadTarget);
        if (topicProblem != null && publishTopicOverride.isEmpty()) {
            throw new ProcessingException(topicProblem);
        }

        /*
         * step 4 prepare target payload for sending to mqttBroker
         */
        if (Arrays.stream(API.values()).anyMatch(v -> mapping.getTargetAPI().equals(v))) {
            // if (!mapping.getTargetAPI().equals(API.INVENTORY)) {
            List<String> topicLevels = payloadTarget.read(Mapping.TOKEN_TOPIC_LEVEL);
            if (topicLevels != null && topicLevels.size() > 0) {
                // A level without a value would be appended as the text "null" and the message published
                // to e.g. 'evt/outbound/null'. Fail instead, naming the level, so nothing reaches a wrong
                // topic, unless an explicit publishTopic override supplies the destination anyway.
                if (publishTopicOverride.isEmpty()) {
                    for (int level = 0; level < topicLevels.size(); level++) {
                        if (topicLevels.get(level) == null) {
                            throw new ProcessingException(topicLevelProblem(mapping,
                                    Mapping.TOKEN_TOPIC_LEVEL + "[" + level + "]", "has no value"));
                        }
                    }
                }
                // now merge the replaced topic levels
                MutableInt c = new MutableInt(0);
                // MutableInt index = new MutableInt(0);
                String[] splitTopicInAsList = Mapping.splitTopicIncludingSeparatorAsArray(context.getTopic());
                String[] splitTopicInAsListOriginal = Mapping.splitTopicIncludingSeparatorAsArray(context.getTopic());
                topicLevels.forEach(tl -> {
                    while (c.intValue() < splitTopicInAsList.length
                            && ("/".equals(splitTopicInAsList[c.intValue()]) && c.intValue() > 0)) {
                        c.increment();
                    }
                    splitTopicInAsList[c.intValue()] = tl;
                    c.increment();
                });
                if (mapping.getDebug() || context.getServiceConfiguration().getLogPayload()) {
                    log.info("{} - Resolved topic from {} to {}",
                            tenant, splitTopicInAsListOriginal, splitTopicInAsList);
                }

                StringBuffer resolvedPublishTopic = new StringBuffer();
                for (int d = 0; d < splitTopicInAsList.length; d++) {
                    resolvedPublishTopic.append(splitTopicInAsList[d]);
                }
                context.setResolvedPublishTopic(resolvedPublishTopic.toString());
            } else {
                context.setResolvedPublishTopic(mapping.getPublishTopic());
            }

            // remove TOPIC_LEVEL
            payloadTarget.delete("$." + Mapping.TOKEN_TOPIC_LEVEL);
            RequestMethod method = RequestMethod.POST;
            String key = payloadTarget
                    .read(String.format("$.%s.%s", Mapping.TOKEN_CONTEXT_DATA, Mapping.CONTEXT_DATA_KEY_NAME));
            // Skip the unmapped placeholder seeded above, otherwise it is published as the actual
            // broker message key (e.g. a Kafka record key literally reading "dummy").
            if (key != null && !Mapping.CONTEXT_DATA_KEY_PLACEHOLDER.equals(key)) {
                context.setKey(key);
            }

            // extract method
            try {
                String methodString = payloadTarget
                        .read(String.format("$.%s.%s", Mapping.TOKEN_CONTEXT_DATA,
                                Mapping.CONTEXT_DATA_METHOD_NAME));
                method = RequestMethod.resolve(methodString.toUpperCase());
            } catch (Exception e) {
                // method is not defined or unknown, so we assume "POST"
            }

            // extract publishTopic
            try {
                String publishTopic = payloadTarget
                        .read(String.format("$.%s.%s", Mapping.TOKEN_CONTEXT_DATA, "publishTopic"));
                if (publishTopic != null && !publishTopic.equals(""))
                    context.setResolvedPublishTopic(publishTopic);
            } catch (Exception e) {
                // publishTopic is not defined or unknown, so we continue using the value
                // defined in the mapping
            }

            // extract retain
            try {
                Boolean retain = payloadTarget
                        .read(String.format("$.%s.%s", Mapping.TOKEN_CONTEXT_DATA, ProcessingContext.RETAIN));
                if (retain != null)
                    context.setRetain(retain);
            } catch (Exception e) {
                // ignore if not defined
            }
            // remove TOKEN_CONTEXT_DATA
            payloadTarget.delete("$." + Mapping.TOKEN_CONTEXT_DATA);
            DynamicMapperRequest dynamicMapperRequest = ProcessingResultHelper.createAndAddDynamicMapperRequest(context,
                    payloadTarget.jsonString(), null, mapping);
            dynamicMapperRequest.setMethod(method);
            dynamicMapperRequest.setSourceId(deviceSource);
            // Per request, like the flow and extension processors: the test result and the UI read the topic here.
            dynamicMapperRequest.setPublishTopic(context.getResolvedPublishTopic());
            // PUT/PATCH/DELETE address the device in the URL path, not in the body; without this
            // an internal webhook would send them to the collection path. POST is left untouched.
            // The request carries the notification's API; the publish topic names the real target.
            API topicApi = OutboundRequestFinalizer.deriveApi(null, context.getResolvedPublishTopic());
            if (topicApi != null) {
                dynamicMapperRequest.setApi(topicApi);
            }
            // Only for an internal Cumulocity destination (the topic names a Cumulocity API): the request
            // otherwise keeps the notification's API, and finalizing it would rewrite the method or
            // reject the payload of an external webhook request.
            if (topicApi != null && deviceSource != null && !deviceSource.isEmpty()
                    && (method == RequestMethod.PUT || method == RequestMethod.PATCH
                            || method == RequestMethod.DELETE)) {
                OutboundRequestFinalizer.finalizeRequest(dynamicMapperRequest, deviceSource,
                        dynamicMapperRequest.getRequest(), tenant);
                OutboundRequestFinalizer.throwIfRejected(dynamicMapperRequest);
            }

        } else {
            // FIXME Why are INVENTORY API messages ignored?! Needs to be implemented
            log.warn("{} - Ignoring payload: {}, {}, {}", tenant, payloadTarget, mapping.getTargetAPI(),
                    processingCache.size());
        }
        if (mapping.getDebug() || context.getServiceConfiguration().getLogPayload()) {
            log.info("{} - Transformed message sent: API: {}, numberDevices: {}, message: {}", tenant,
                    mapping.getTargetAPI(),
                    payloadTarget.jsonString(),
                    1);
        }
        // Create alarms for messages reported during processing substitutions
        // A test run raises no processing alarms: the problem is in the test result already, and the
        // source may be a real device (an outbound test's source id comes from the test payload).
        if (context.affectsMappingStatus() && context.getSourceId() != null && !context.getAlarms().isEmpty()) {
            ManagedObjectRepresentation sourceMor = new ManagedObjectRepresentation();
            sourceMor.setId(new GId(context.getSourceId()));
            context.getAlarms()
                    .forEach(alarm -> c8yAgent.createAlarm("WARNING", alarm, Utils.MAPPER_PROCESSING_ALARM, new DateTime(),
                            sourceMor, tenant));
        }

    }

    private static String topicLevelProblem(Mapping mapping, String target, String what) {
        return String.format("Cannot resolve the publish topic '%s': the substitution for %s %s."
                + " Check its source expression and repair strategy (REMOVE_IF_MISSING_OR_NULL and IGNORE"
                + " cannot be used for a topic level).", mapping.getPublishTopic(), target, what);
    }

    /** The effective _CONTEXT_DATA_.publishTopic after substitution, or "" when none is set. */
    private static String readPublishTopicOverride(DocumentContext payloadTarget) {
        try {
            String publishTopic = payloadTarget
                    .read(String.format("$.%s.%s", Mapping.TOKEN_CONTEXT_DATA, "publishTopic"));
            return publishTopic == null ? "" : publishTopic;
        } catch (Exception e) {
            return "";
        }
    }
}
