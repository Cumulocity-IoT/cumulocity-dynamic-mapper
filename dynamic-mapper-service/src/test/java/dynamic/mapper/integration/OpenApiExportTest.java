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

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

/**
 * Exports the OpenAPI spec that springdoc builds from the controllers to a file.
 * <p>
 * Skipped unless {@code -Dopenapi.export.file=<path>} is set, so a normal test run never rewrites
 * the committed spec. The update-openapi workflow runs it as
 * {@code mvn test -Dtest=OpenApiExportTest -Dopenapi.export.file=../resources/openAPI/openapi.json}.
 * The spec is built in-process with MockMvc, so no running service or Cumulocity tenant is needed.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK, properties = {
        "springdoc.api-docs.enabled=true",
        "springdoc.default-server-url=/service/dynamic-mapper-service"
})
@ActiveProfiles("test")
@EnabledIfSystemProperty(named = "openapi.export.file", matches = ".+")
class OpenApiExportTest {

    @Autowired
    private WebApplicationContext context;

    @Test
    void exportOpenApiSpec() throws Exception {
        // No security filter chain: only the generated document matters, not who may read it.
        MockMvc mockMvc = MockMvcBuilders.webAppContextSetup(context).build();
        String json = mockMvc.perform(get("/api-docs"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertTrue(json.contains("\"openapi\""), "/api-docs did not return an OpenAPI document: " + json);

        // Same layout as the committed file ("key" : value, 2-space indent) to keep diffs minimal
        // (the committed file has no trailing newline).
        ObjectMapper mapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
        String pretty = mapper.writeValueAsString(mapper.readTree(json));
        Files.writeString(Path.of(System.getProperty("openapi.export.file")), pretty);
    }
}
