/*
 * Copyright (c) 2022-2026 Cumulocity GmbH.
 *
 * SPDX-License-Identifier: Apache-2.0
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 * @authors Christof Strack
 */

package dynamic.mapper.processor.util;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import dynamic.mapper.model.API;
import dynamic.mapper.model.DynamicMapperRequest;
import dynamic.mapper.processor.ProcessingException;
import dynamic.mapper.processor.model.MappingAction;

/**
 * Custom routing: a request that calls a microservice of the same tenant instead of writing a Cumulocity object
 * or publishing to a broker. Shared by Smart Functions and Java extensions, inbound and outbound.
 *
 * <p>The path must start with {@value #SERVICE_PREFIX}, so only microservices subscribed to the tenant can be
 * called. No device is resolved. The action selects the HTTP method.
 */
public final class CustomRoute {

    public static final String SERVICE_PREFIX = "/service/";

    private CustomRoute() {
    }

    /**
     * @param path       the service path, taken from {@code targetPath} or, for a device message, from its topic
     * @param pathSource the name of the property the path came from, used in the error message
     * @param action     selects the HTTP method; none means POST
     * @param payload    the body; a missing payload is sent as the JSON value {@code null}
     * @throws ProcessingException if the path does not start with {@value #SERVICE_PREFIX}
     */
    public static DynamicMapperRequest request(String path, String pathSource, MappingAction action, Object payload,
            ObjectMapper objectMapper) throws ProcessingException {
        if (path == null || !path.startsWith(SERVICE_PREFIX)) {
            throw new ProcessingException(
                    "Custom routing " + pathSource + " must start with " + SERVICE_PREFIX + ", got: " + path);
        }
        try {
            return DynamicMapperRequest.builder()
                    .predecessor(-1)
                    .method(ProcessingResultHelper.mapActionToRequestMethod(action))
                    .api(API.CUSTOM)
                    .pathCumulocity(path)
                    .request(objectMapper.writeValueAsString(payload))
                    .build();
        } catch (JsonProcessingException e) {
            throw new ProcessingException("Custom routing " + pathSource + ": the payload is not valid JSON: "
                    + e.getMessage(), e);
        }
    }
}
