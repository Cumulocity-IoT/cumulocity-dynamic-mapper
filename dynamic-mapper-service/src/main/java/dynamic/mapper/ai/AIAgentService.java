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

package dynamic.mapper.ai;

import com.cumulocity.microservice.api.CumulocityClientProperties;
import com.cumulocity.microservice.context.ContextService;
import com.cumulocity.microservice.context.credentials.MicroserviceCredentials;
import com.cumulocity.microservice.subscription.service.MicroserviceSubscriptionsService;
import com.cumulocity.sdk.client.RestConnector;
import com.dashjoin.jsonata.json.Json;
import dynamic.mapper.configuration.ServiceConfiguration;

import dynamic.mapper.configuration.ServiceConfigurationService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import java.util.Arrays;

import org.springframework.http.client.SimpleClientHttpRequestFactory;

import static com.dashjoin.jsonata.Jsonata.jsonata;
import static dynamic.mapper.model.Substitution.toPrettyJsonString;

@Service
@Slf4j
public class AIAgentService {

    /** Connect and read timeout of the AI agent health check. */
    static final int HEALTH_CHECK_TIMEOUT_MS = 5_000;

    /** Replaceable by tests so the timeout path does not take seconds. */
    int healthCheckTimeoutMs = HEALTH_CHECK_TIMEOUT_MS;

    private final ContextService<MicroserviceCredentials> contextService;

    private final CumulocityClientProperties clientProperties;

    private final ServiceConfigurationService serviceConfigurationService;

    public AIAgentService(ContextService<MicroserviceCredentials> contextService,
            MicroserviceSubscriptionsService subscriptionsService,
            CumulocityClientProperties clientProperties,
            RestConnector restConnector,
            ServiceConfigurationService serviceConfigurationService) {
        this.contextService = contextService;
        this.clientProperties = clientProperties;
        this.serviceConfigurationService = serviceConfigurationService;
    }

    private static final String DEFAULT_JSONATA_AGENT_NAME = "dynamic-mapper-jsonata-agent";
    private static final String DEFAULT_SMART_FUNCTION_AGENT_NAME = "dynamic-mapper-smart-function-agent";
    private static final String AI_AGENT_HEALTH_ENDPOINT = "/service/ai/health";

    /**
     * The agent definitions are provisioned by the platform from the {@code agents} section of
     * {@code cumulocity.json}; nothing is created here. On tenant subscription this only points the
     * service configuration at the default agents, when an AI Agent Manager is present and the names are not
     * yet configured.
     */
    public void configureDefaultAIAgents() {
        if (checkAIAgentAvailable()) {
            addingAIAgentsToServiceConfiguration();
        }
    }

    public void addingAIAgentsToServiceConfiguration() {
        ServiceConfiguration serviceConfiguration = serviceConfigurationService.getServiceConfiguration(contextService.getContext().getTenant());
        if(serviceConfiguration != null){
            if (serviceConfiguration .getJsonataAgent() == null)
                serviceConfiguration.setJsonataAgent(DEFAULT_JSONATA_AGENT_NAME);
            if (serviceConfiguration .getSmartFunctionAgent() == null)
                serviceConfiguration .setSmartFunctionAgent(DEFAULT_SMART_FUNCTION_AGENT_NAME);
            try {
                serviceConfigurationService.saveServiceConfiguration(contextService.getContext().getTenant(), serviceConfiguration);
            } catch (Exception e) {
                log.error("{} - Failed to update service configuration with AI agents",
                        contextService.getContext().getTenant(), e);
            }
        }
    }

    public boolean checkAIAgentAvailable() {
        HttpHeaders headers = new HttpHeaders();
        headers.set("Authorization",
                contextService.getContext().toCumulocityCredentials().getAuthenticationString());
        headers.setAccept(Arrays.asList(MediaType.APPLICATION_JSON));
        String tenant = contextService.getContext().toCumulocityCredentials().getTenantId();
        ResponseEntity<String> response = null;
        try {
            String serverUrl = clientProperties.getBaseURL() + AI_AGENT_HEALTH_ENDPOINT;
            // A health check must never hang a thread on a half-open connection: bound connect and read.
            SimpleClientHttpRequestFactory requestFactory =
                    new SimpleClientHttpRequestFactory();
            requestFactory.setConnectTimeout(healthCheckTimeoutMs);
            requestFactory.setReadTimeout(healthCheckTimeoutMs);
            RestTemplate restTemplate = new RestTemplate(requestFactory);
            HttpEntity<Void> requestEntity = new HttpEntity<>(headers);
            response = restTemplate.exchange(serverUrl, HttpMethod.GET, requestEntity, String.class);
        } catch (Exception e) {
            log.info("{} - AI Agent Manager is not available. AI capabilities won't be available", tenant);
            return false;
        }
        if (response != null && response.getStatusCode().is2xxSuccessful()) {
            log.info("{} - AIAgent is available", tenant);
            return true;
        } else {
            log.info("{} - AI Agent Manager is not available. AI capabilities won't be available", tenant);
            return false;
        }
    }

    /**
     * Test a JSONata expression against a JSON string.
     * 
     * @param expression JSONata expression to be evaluated against the source JSON
     * @param sourceJSON JSON string to be used as source for the JSONata expression
     *                   evaluation
     * @return The result of the JSONata expression evaluation as a pretty-printed
     *         JSON string
     * @throws RuntimeException         if the evaluation fails
     * @throws IllegalArgumentException if the expression or source JSON is null or
     *                                  empty
     */
    @Tool(name = "evaluate-jsonata-expression", description = "Evaluate a JSONata expression against a JSON object")
    //@McpTool(name = "evaluateJsonataExpression", description = "Evaluate a JSONata expression against a JSON object")
    public String evaluateJsonataExpression(@ToolParam(description = "JSONata expression to evaluate", required = true) String expression,
                                            @ToolParam(description = "JSON document to apply the expression on", required = true) String sourceJSON) {
        if (expression == null || expression.isEmpty())
            throw new IllegalArgumentException("JSONata expression cannot be null");
        if (sourceJSON == null || sourceJSON.isEmpty())
            throw new IllegalArgumentException("Source JSON cannot be null");
        try {
            var expr = jsonata(expression);
            Object parsedJson = Json.parseJson(sourceJSON);
            Object result = expr.evaluate(parsedJson);
            return toPrettyJsonString(result);
        } catch (Exception e) {
            log.error("Error evaluating JSONata expression: ", e);
            throw new RuntimeException(e);
        }
    }
}
