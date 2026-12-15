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

package dynamic.mapper.connector.webhook;

import dynamic.mapper.connector.core.client.ConnectionTestResult;
import com.cumulocity.microservice.context.credentials.MicroserviceCredentials;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dynamic.mapper.configuration.ConnectorConfiguration;
import dynamic.mapper.connector.core.ConnectorProperty;
import dynamic.mapper.connector.core.ConnectorPropertyBuilder;
import dynamic.mapper.connector.core.ConnectorPropertyGroup;
import dynamic.mapper.connector.core.ConnectorPropertyType;
import dynamic.mapper.connector.core.ConnectorSpecification;
import dynamic.mapper.connector.core.ConnectorSpecificationBuilder;
import dynamic.mapper.connector.core.client.AConnectorClient;
import dynamic.mapper.connector.core.client.ConnectorException;
import dynamic.mapper.connector.core.client.ConnectorType;
import dynamic.mapper.connector.core.registry.ConnectorRegistry;
import dynamic.mapper.core.ConnectorClientServices;
import dynamic.mapper.core.ServiceRegistry;
import dynamic.mapper.model.API;
import dynamic.mapper.model.status.ConnectorStatus;
import dynamic.mapper.model.Direction;
import dynamic.mapper.model.Mapping;
import dynamic.mapper.model.Qos;
import dynamic.mapper.processor.ProcessingException;
import dynamic.mapper.processor.inbound.InboundMessageDispatcher;
import dynamic.mapper.model.DynamicMapperRequest;
import dynamic.mapper.processor.runtime.ProcessingContext;
import dynamic.mapper.processor.util.APITopicUtil;
import jakarta.ws.rs.NotSupportedException;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.util.UriBuilder;
import reactor.core.publisher.Mono;

import dynamic.mapper.util.OutboundUrlValidator;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClientRequestException;

import dynamic.mapper.core.TenantCredentials;

/**
 * WebHook Connector Client.
 * Sends outbound messages to a configured REST endpoint via HTTP
 * POST/PUT/PATCH/DELETE.
 * Supports Basic and Bearer authentication.
 * Can be configured for internal Cumulocity communication or external
 * endpoints.
 */
@Slf4j
public class WebHook extends AConnectorClient {

    // Bounds every reactive call before .block(), independent of TCP-level connect/socket
    // timeouts — otherwise a slow downstream endpoint (e.g. the GET half of PATCH's
    // GET+merge+PUT chain) can stall the calling virtual thread indefinitely.
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);

    private static final String[] READ_ONLY_FIELDS = {
        "self", "id", "lastUpdated", "creationTime", "owner",
        "childDevices", "childAssets", "childAdditions",
        "deviceParents", "assetParents", "additionParents"
    };

    protected WebClient webhookClient;
    protected String baseUrl;
    protected Boolean baseUrlEndsWithSlash;

    /**
     * Default constructor
     */
    public WebHook() {
        this.connectorType = ConnectorType.WEB_HOOK;
        this.singleton = false;
        // Outbound-only connector: an HTTP call either succeeds or is retried, i.e. at-least-once.
        this.supportedQos = Arrays.asList(Qos.AT_LEAST_ONCE);
        this.connectorSpecification = createConnectorSpecification();
    }

    /**
     * Full constructor with dependencies
     */
    public WebHook(ServiceRegistry serviceRegistry,
            ConnectorClientServices services,
            ConnectorRegistry connectorRegistry,
            ConnectorConfiguration connectorConfiguration,
            InboundMessageDispatcher dispatcher,
            String additionalSubscriptionIdTest,
            String tenant) {
        this();
        wireFromRegistry(serviceRegistry, services, connectorRegistry, connectorConfiguration,
                dispatcher, additionalSubscriptionIdTest, tenant);

        // Configure for Cumulocity internal if needed
        configureCumulocityInternal();

        // Initialize managers
        initializeManagers();
    }

    private boolean isCumulocityInternal() {
        return Boolean.TRUE.equals(connectorConfiguration.getProperties()
                .getOrDefault("cumulocityInternal", false));
    }

    /**
     * Configure for internal Cumulocity communication
     */
    private void configureCumulocityInternal() {
        Boolean cumulocityInternal = (Boolean) connectorConfiguration.getProperties()
                .getOrDefault("cumulocityInternal", false);

        log.info("{} - Connector {} - Cumulocity internal: {}", tenant, connectorName, cumulocityInternal);

        if (cumulocityInternal) {
            MicroserviceCredentials msc = serviceRegistry.getMicroserviceCredential(tenant);
            String user = String.format("%s/%s", tenant, msc.getUsername());

            Map<String, ConnectorProperty> props = connectorSpecification.getProperties();

            props.put("user",
                    new ConnectorProperty(null, true, 2, ConnectorPropertyType.STRING_PROPERTY,
                            true, true, user, null, null));

            props.put("password",
                    new ConnectorProperty(null, true, 3, ConnectorPropertyType.SENSITIVE_STRING_PROPERTY,
                            true, true, msc.getPassword(), null, null));

            props.put("authentication",
                    new ConnectorProperty(null, false, 1, ConnectorPropertyType.OPTION_PROPERTY,
                            true, true, "Basic", null, null));

            props.put("baseUrl",
                    new ConnectorProperty(null, true, 0, ConnectorPropertyType.STRING_PROPERTY,
                            true, true, "http://cumulocity:8111", null, null));

            props.put("headerAccept",
                    new ConnectorProperty(null, false, 5, ConnectorPropertyType.STRING_PROPERTY,
                            true, true, "application/json", null, null));

            props.put("baseUrlHealthEndpoint",
                    new ConnectorProperty("Endpoint called with a GET request to test the connection.", false, 6,
                            ConnectorPropertyType.STRING_PROPERTY, true, true,
                            "/notification2", null, null));
        }
    }

    @Override
    public boolean initialize() {
        loadConfiguration();

        try {
            baseUrl = (String) connectorConfiguration.getProperties().getOrDefault("baseUrl", null);
            if (baseUrl == null) {
                throw new ConnectorException("baseUrl is required but not configured");
            }

            baseUrlEndsWithSlash = baseUrl.endsWith("/");

            log.info("{} - WebHook connector initialized, baseUrl: {}", tenant, baseUrl);
            if (isConfigValid(connectorConfiguration)) {
                connectionStateManager.updateStatus(ConnectorStatus.CONFIGURED, true, true);
            }
            return true;

        } catch (Exception e) {
            log.error("{} - Error initializing WebHook connector: {}", tenant, e.getMessage(), e);
            connectionStateManager.updateStatusWithError(e);
            return false;
        }
    }

    @Override
    public void connect() {
        log.info("{} - Connecting WebHook connector: {}", tenant, connectorName);

        if (isConnected()) {
            log.debug("{} - Already connected, disconnecting first", tenant);
            disconnect();
        }

        if (!shouldConnect()) {
            log.info("{} - Connector disabled or invalid configuration", tenant);
            return;
        }

        try {
            connectionStateManager.updateStatus(ConnectorStatus.CONNECTING, true, true);

            // Build WebClient
            webhookClient = buildWebClient();

            // Test health endpoint if configured
            String healthEndpoint = (String) connectorConfiguration.getProperties()
                    .get("baseUrlHealthEndpoint");

            if (!StringUtils.isEmpty(healthEndpoint)) {
                log.info("{} - Testing health endpoint: {}", tenant, healthEndpoint);
                checkHealth().timeout(REQUEST_TIMEOUT).block();
                log.info("{} - Health check passed", tenant);
            } else {
                log.warn(
                        "{} - No health endpoint configured for WebHook connector {}, skipping health check and assuming connection is valid",
                        tenant, connectorName);
            }

            downByPublish = false;
            connectionStateManager.setConnected(true);
            connectionStateManager.updateStatus(ConnectorStatus.CONNECTED, true, true);

            // Initialize outbound subscriptions
            mappingService.rebuildMappingCaches(tenant, connectorId);
            List<Mapping> outboundMappings = new ArrayList<>(
                    mappingService.getCacheOutboundMappings(tenant).values());
            initializeSubscriptionsOutbound(outboundMappings);

            log.info("{} - WebHook connector connected successfully", tenant);

        } catch (Exception e) {
            log.error("{} - Error connecting WebHook connector: {}", tenant, e.getMessage(), e);
            // setConnected() before updateStatusWithError(): the reverse order let a
            // blank DISCONNECTED event (fired by setConnected's own transition detection)
            // immediately supersede the FAILED event carrying the actual error message.
            connectionStateManager.setConnected(false);
            connectionStateManager.updateStatusWithError(e);
        }
    }

    @Override
    public boolean supportsConnectionTest() {
        return true;
    }

    /**
     * GET only, never POST: a webhook receiver's data endpoint may have side effects. Uses the
     * configured health endpoint when there is one (same check as {@link #connect()}), else the
     * base URL, where 404/405 still prove the host is reachable and the credentials were accepted.
     */
    @Override
    public ConnectionTestResult testConnection() {
        baseUrl = (String) connectorConfiguration.getProperties().getOrDefault("baseUrl", null);
        if (StringUtils.isEmpty(baseUrl)) {
            return ConnectionTestResult.failed("baseUrl is required", null);
        }
        String healthEndpoint = (String) connectorConfiguration.getProperties().get("baseUrlHealthEndpoint");
        boolean hasHealth = !StringUtils.isEmpty(healthEndpoint);
        try {
            WebClient client = buildWebClient();
            ResponseEntity<String> response = (hasHealth ? client.get().uri(healthUri(healthEndpoint)) : client.get())
                    .retrieve()
                    .onStatus(status -> true, r -> Mono.empty())
                    .toEntity(String.class)
                    .timeout(REQUEST_TIMEOUT)
                    .block();
            int code = response == null ? -1 : response.getStatusCode().value();
            if (code == 401 || code == 403) {
                return ConnectionTestResult.failed("Authentication failed (HTTP " + code
                        + "): the server rejected the configured credentials", code);
            }
            if (code >= 200 && code < 300) {
                return ConnectionTestResult.ok("Connected, HTTP " + code
                        + (hasHealth ? " (health endpoint)" : ""), code);
            }
            if (!hasHealth && code >= 400 && code < 500) {
                return ConnectionTestResult.ok("Connection OK: host reachable and credentials accepted. The base URL "
                        + "itself returned HTTP " + code + ", which is typical for POST-only receivers; configure a "
                        + "health endpoint for a definitive check.", code);
            }
            return ConnectionTestResult.failed("Server returned HTTP " + code, code);
        } catch (Exception e) {
            return ConnectionTestResult.failed("Connection failed: " + e.getMessage(), null);
        }
    }

    /**
     * Build WebClient with authentication and headers
     */
    private WebClient buildWebClient() {
        OutboundUrlValidator.requireSafe(baseUrl);
        String authentication = (String) connectorConfiguration.getProperties().get("authentication");
        String user = (String) connectorConfiguration.getProperties().get("user");
        String password = (String) connectorConfiguration.getProperties().get("password");
        String token = (String) connectorConfiguration.getProperties().get("token");
        String headerAccept = (String) connectorConfiguration.getProperties()
                .getOrDefault("headerAccept", "application/json");
        @SuppressWarnings("unchecked")
        Map<String, String> headers = (Map<String, String>) connectorConfiguration.getProperties().get("headers");

        WebClient.Builder builder = WebClient.builder()
                .baseUrl(baseUrl)
                .defaultHeader("Accept", headerAccept);

        // Add authentication
        if ("Basic".equalsIgnoreCase(authentication) && !StringUtils.isEmpty(user) && !StringUtils.isEmpty(password)) {
            String credentials = Base64.getEncoder()
                    .encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
            builder.defaultHeader("Authorization", "Basic " + credentials);
            log.debug("{} - Using Basic authentication", tenant);
        } else if ("Bearer".equalsIgnoreCase(authentication) && !StringUtils.isEmpty(token)) {
            builder.defaultHeader("Authorization", "Bearer " + token);
            log.debug("{} - Using Bearer authentication", tenant);
        } else if ("Basic".equalsIgnoreCase(authentication)) {
            log.warn("{} - Authentication is 'Basic' but user or password is empty: requests will be sent without Authorization header", tenant);
        } else if ("Bearer".equalsIgnoreCase(authentication)) {
            log.warn("{} - Authentication is 'Bearer' but token is empty: requests will be sent without Authorization header", tenant);
        } else {
            log.warn("{} - No usable authentication configured (authentication='{}'): requests will be sent without Authorization header", tenant, authentication);
        }

        // Add custom headers
        if (headers != null && !headers.isEmpty()) {
            headers.forEach((key, value) -> {
                if (value != null) {
                    builder.defaultHeader(key, value);
                }
            });
            log.debug("{} - Added {} custom headers", tenant, headers.size());
        }

        return builder.build();
    }

    /**
     * Resolve the configured health endpoint against the configured {@code baseUrl}.
     * <p>
     * The health endpoint must be a relative path (optionally with a query). A value carrying a
     * scheme or host would redirect the request, with the connector's credentials, to an arbitrary
     * server (SSRF), so it is rejected. Only the path and query are taken over, so the result can
     * never leave the base URL's host.
     */
    static Function<UriBuilder, URI> healthUri(String healthEndpoint) throws ConnectorException {
        final URI parsed;
        try {
            parsed = new URI(healthEndpoint.trim());
        } catch (URISyntaxException e) {
            throw new ConnectorException("Invalid health endpoint: " + e.getReason());
        }
        if (parsed.isAbsolute() || parsed.getRawAuthority() != null || parsed.getRawFragment() != null) {
            throw new ConnectorException(
                    "Health endpoint must be a relative path (e.g. /health), not a full URL or host");
        }
        final String path = parsed.getRawPath();
        final String query = parsed.getRawQuery();
        return uriBuilder -> uriBuilder.path(path).replaceQuery(query).build();
    }

    /**
     * Check health of the webhook endpoint
     */
    public Mono<ResponseEntity<String>> checkHealth() {
        String healthEndpoint = (String) connectorConfiguration.getProperties()
                .getOrDefault("baseUrlHealthEndpoint", null);

        log.debug("{} - Checking health of webHook endpoint: {}", tenant, healthEndpoint);

        final Function<UriBuilder, URI> healthUri;
        try {
            healthUri = healthUri(healthEndpoint);
        } catch (ConnectorException e) {
            return Mono.error(e);
        }

        return webhookClient.get()
                .uri(healthUri)
                .retrieve()
                .onStatus(HttpStatusCode::is4xxClientError, response -> {
                    String error = "Health check failed with client error: " + response.statusCode();
                    return Mono.error(new ConnectorException(error));
                })
                .onStatus(HttpStatusCode::is5xxServerError, response -> {
                    String error = "Health check failed with server error: " + response.statusCode();
                    return Mono.error(new ConnectorException(error));
                })
                .toEntity(String.class);
    }

    @Override
    protected void subscribe(String topic, Qos qos) throws ConnectorException {
        throw new NotSupportedException("WebHook does not support inbound mappings");
    }

    @Override
    protected void unsubscribe(String topic) throws ConnectorException {
        throw new NotSupportedException("WebHook does not support inbound mappings");
    }

    @Override
    public void disconnect() {
        if (!isConnected()) {
            log.debug("{} - Already disconnected", tenant);
            return;
        }

        log.info("{} - Disconnecting WebHook connector", tenant);
        downByPublish = false;
        connectionStateManager.updateStatus(ConnectorStatus.DISCONNECTING, true, true);

        try {
            connectionStateManager.setConnected(false);
            connectionStateManager.updateStatus(ConnectorStatus.DISCONNECTED, true, true);

            if (TenantCredentials.isRevoked(tenant)) {
                // unsubscribed: mappings can no longer be read, and nothing will use the caches
                log.info("{} - WebHook connector disconnected (tenant unsubscribed)", tenant);
                return;
            }
            // Rebuild caches
            mappingService.rebuildMappingCaches(tenant, connectorId);
            List<Mapping> outboundMappings = new ArrayList<>(
                    mappingService.getCacheOutboundMappings(tenant).values());

            initializeSubscriptionsOutbound(outboundMappings);

            log.info("{} - WebHook connector disconnected", tenant);

        } catch (Exception e) {
            log.error("{} - Error during disconnect: {}", tenant, e.getMessage(), e);
        }
    }

    /**
     * Set when a publish found the endpoint unreachable and the connector was marked disconnected for it (only
     * possible with a health endpoint, which tells when it is back). Housekeeping clears it.
     */
    private volatile boolean downByPublish;

    /** An unreachable endpoint holds the outbound messages in Cumulocity instead of dropping them. */
    @Override
    public boolean holdsOutboundWhileDisconnected() {
        return true;
    }

    @Override
    protected boolean isReadyToPublish() {
        return webhookClient != null && isConnected();
    }

    private boolean hasHealthEndpoint() {
        return connectorConfiguration != null && !StringUtils.isEmpty(
                (String) connectorConfiguration.getProperties().get("baseUrlHealthEndpoint"));
    }

    /**
     * Whether the endpoint could not be reached (connection refused, DNS, a timeout), as opposed to a request it
     * answered. An answer, even an error status, means it is reachable, and is handled by its status.
     */
    static boolean isEndpointUnreachable(Throwable error) {
        Throwable current = error;
        for (int depth = 0; current != null && depth < 10; depth++) {
            if (current instanceof ProcessingException processing && processing.getHttpStatusCode() > 0) {
                return false;
            }
            if (current instanceof IOException
                    || current instanceof java.util.concurrent.TimeoutException
                    || current instanceof io.netty.handler.timeout.TimeoutException
                    || current instanceof WebClientRequestException) {
                return true;
            }
            if (current.getCause() == current) {
                break;
            }
            current = current.getCause();
        }
        return false;
    }

    @Override
    public void publishMEAO(ProcessingContext<?> context) {
        // Not connected, or no client: retry the message instead of acknowledging it unpublished
        if (failPublishIfNotConnected(context)) {
            return;
        }

        var requests = context.getRequests();
        if (requests == null || requests.isEmpty()) {
            log.warn("{} - No requests to publish for mapping: {}", tenant, context.getMapping().getName());
            return;
        }

        boolean cumulocityInternal = isCumulocityInternal();

        // Process each request
        for (int i = 0; i < requests.size(); i++) {
            DynamicMapperRequest request = requests.get(i);

            log.info("{} - Processing request ({}/{}): method={}, api={}, hasRequest={}, hasRequestCumulocity={}",
                    tenant, i + 1, requests.size(),
                    request != null ? request.getMethod() : "null",
                    request != null && request.getApi() != null ? request.getApi().name : "null",
                    request != null && request.getRequest() != null,
                    request != null && request.getRequestCumulocity() != null);

            if (request == null || request.getRequest() == null) {
                log.warn("{} - Skipping null request or payload ({}/{})", tenant, i + 1, requests.size());
                continue;
            }

            String payload = request.getRequest();
            String contextPath;
            RequestMethod method = request.getMethod();
            API derivedAPI = request.getApi();

            // A raw payload is for a broker or an external webhook only: never route it to a Cumulocity API
            if (cumulocityInternal && request.isRawPayload()) {
                log.warn("{} - Raw payload cannot be sent to Cumulocity ({}/{}), skipping", tenant, i + 1,
                        requests.size());
                Exception rejected = new Exception(
                        "A raw payload cannot be sent to Cumulocity: use a connector for an external system");
                request.setError(rejected);
                context.addError(new ProcessingException(rejected.getMessage(), rejected));
                continue;
            }

            // For cumulocityInternal, resolve API and path from the request metadata
            if (cumulocityInternal) {
                String publishTopic = request.getPublishTopic() != null
                        ? request.getPublishTopic() : context.getResolvedPublishTopic();
                derivedAPI = resolveApiForInternalRequest(request, derivedAPI, publishTopic, i + 1, requests.size());
                if (derivedAPI == null) {
                    // resolveApiForInternalRequest already logged and set error
                    continue;
                }

                payload = request.getRequestCumulocity() != null && !request.getRequestCumulocity().isEmpty()
                        ? request.getRequestCumulocity() : payload;
                contextPath = request.getPathCumulocity() != null && !request.getPathCumulocity().isEmpty()
                        ? request.getPathCumulocity() : derivedAPI.path;
                if (method == null) {
                    method = RequestMethod.POST;
                }

                log.debug("{} - Internal request ({}/{}): api={}, path={}, method={}",
                        tenant, i + 1, requests.size(), derivedAPI.name, contextPath, method);
            } else {
                // For external webhooks, use publishTopic as the path
                contextPath = request.getPublishTopic() != null ? request.getPublishTopic() : context.getResolvedPublishTopic();
            }

            if (contextPath == null || contextPath.isEmpty()) {
                log.warn("{} - No path specified for request ({}/{}), skipping", tenant, i + 1, requests.size());
                request.setError(new Exception("No publish path specified"));
                continue;
            }

            // Build full path
            String fullPath = buildFullPath(contextPath);

            log.debug("{} - Publishing ({}/{}): path={}, method={}, API={}",
                    tenant, i + 1, requests.size(), fullPath, method, request.getApi());

            try {
                Mono<ResponseEntity<String>> responseEntity = executeHttpRequest(method, fullPath, payload, context,
                        cumulocityInternal ? null : request);

                ResponseEntity<String> response = responseEntity.timeout(REQUEST_TIMEOUT).block();

                if (response != null && response.getStatusCode().is2xxSuccessful()) {
                    // Always log success with method info to verify correct build is deployed
                    log.info("{} - Published successfully ({}/{}): method={}, status={}, API={}, path={}",
                            tenant, i + 1, requests.size(), method, response.getStatusCode(),
                            request.getApi() != null ? request.getApi().name : "EXTERNAL", fullPath);

                    if (context.getMapping().getDebug() || context.getServiceConfiguration().getLogPayload()) {
                        log.info("{} - Request details ({}/{}): mapping={}, payload={}",
                                tenant, i + 1, requests.size(), context.getMapping().getName(), payload);
                    }
                    log.debug("{} - Response body ({}/{}): {}", tenant, i + 1, requests.size(),
                            response.getBody() != null ? response.getBody() : "<empty>");
                } else {
                    String error = String.format("Failed to publish (%d/%d): status %s",
                            i + 1, requests.size(), response != null ? response.getStatusCode() : "unknown");
                    log.error("{} - {} - Payload: {}", tenant, error, payload);
                    request.setError(new Exception(error));
                    context.addError(new ProcessingException(error));
                }

            } catch (Exception e) {
                String error = String.format("Error publishing to %s (%d/%d): %s", fullPath, i + 1, requests.size(), e.getMessage());
                if (isEndpointUnreachable(e)) {
                    // Not a problem of the message: retry it, do not count it, and do not acknowledge it
                    log.warn("{} - {}", tenant, error);
                    if (hasHealthEndpoint()) {
                        downByPublish = true;
                        markUnavailable(e);
                    }
                    failPublishUnavailable(context, request, e);
                    continue;
                }
                log.error("{} - {} - Payload: {}", tenant, error, payload, e);
                request.setError(e);
                context.addError(new ProcessingException(error, e));
            }
        }
    }

    /**
     * Resolves the Cumulocity API for an internal (cumulocityInternal=true) request.
     * The publishTopic takes precedence; falls back to the pre-set API on the request.
     * Returns {@code null} and marks the request with an error if no API can be determined.
     */
    private API resolveApiForInternalRequest(DynamicMapperRequest request, API currentApi,
            String publishTopic, int idx, int total) {
        if (publishTopic != null && !publishTopic.isEmpty()) {
            API topicApi = APITopicUtil.deriveAPIFromTopic(publishTopic);
            if (topicApi != null) {
                if (currentApi != null && currentApi != topicApi) {
                    log.info("{} - publishTopic '{}' → API {} overrides pre-set API {} ({}/{})",
                            tenant, publishTopic, topicApi.name, currentApi.name, idx, total);
                } else {
                    log.info("{} - Topic '{}' → API {} ({}/{})", tenant, publishTopic, topicApi.name, idx, total);
                }
                request.setApi(topicApi);
                return topicApi;
            } else if (currentApi != null) {
                log.info("{} - Cannot derive API from topic '{}', keeping pre-set API {} ({}/{})",
                        tenant, publishTopic, currentApi.name, idx, total);
                return currentApi;
            } else {
                log.warn("{} - Cannot derive API from topic '{}' and no API set ({}/{}), skipping",
                        tenant, publishTopic, idx, total);
                request.setError(new Exception("Cannot derive API type from topic: " + publishTopic));
                return null;
            }
        } else if (currentApi != null) {
            log.debug("{} - No publishTopic, using pre-set API {} ({}/{})", tenant, currentApi.name, idx, total);
            return currentApi;
        } else {
            log.warn("{} - No publishTopic and no API set ({}/{}), skipping", tenant, idx, total);
            request.setError(new Exception("No publishTopic available and no API set for cumulocityInternal connector"));
            return null;
        }
    }

    /**
     * Build full path from context path
     */
    private String buildFullPath(String contextPath) {
        if (!baseUrlEndsWithSlash && !contextPath.startsWith("/")) {
            contextPath = "/" + contextPath;
        }
        if(hasURLParameters(baseUrl)) {
            return baseUrl.split("\\?")[0] + contextPath + "?" + baseUrl.split("\\?")[1];
        }
        return baseUrl + contextPath;
    }

    private boolean hasURLParameters(String url) {
        return url.contains("?");
    }

    /**
     * Execute HTTP request based on method
     */
    private Mono<ResponseEntity<String>> executeHttpRequest(RequestMethod method, String path, String payload,
            ProcessingContext<?> context, DynamicMapperRequest rawRequest) {
        // Only a request to an external system can carry a raw body: the Cumulocity-internal path always sends JSON
        Object body = rawRequest != null && rawRequest.getBinaryPayload() != null ? rawRequest.getBinaryPayload() : payload;
        MediaType mediaType = rawRequest != null && rawRequest.getContentType() != null
                ? MediaType.parseMediaType(rawRequest.getContentType())
                : MediaType.APPLICATION_JSON;
        switch (method) {
            case PUT:
                return executePut(path, body, mediaType);
            case DELETE:
                return executeDelete(path);
            case PATCH:
                return executePatch(path, payload, body, mediaType, context);
            default:
                return executePost(path, body, mediaType);
        }
    }

    /**
     * Execute POST request
     */
    private Mono<ResponseEntity<String>> executePost(String path, Object body, MediaType mediaType) {
        return webhookClient.post()
                .uri(path)
                .contentType(mediaType)
                .bodyValue(body)
                .retrieve()
                .onStatus(HttpStatusCode::is4xxClientError, this::handleClientError)
                .onStatus(HttpStatusCode::is5xxServerError, this::handleServerError)
                .toEntity(String.class);
    }

    /**
     * Execute PUT request
     */
    private Mono<ResponseEntity<String>> executePut(String path, Object body, MediaType mediaType) {
        return webhookClient.put()
                .uri(path)
                .contentType(mediaType)
                .bodyValue(body)
                .retrieve()
                .onStatus(HttpStatusCode::is4xxClientError, this::handleClientError)
                .onStatus(HttpStatusCode::is5xxServerError, this::handleServerError)
                .toEntity(String.class);
    }

    /**
     * Execute DELETE request
     */
    private Mono<ResponseEntity<String>> executeDelete(String path) {
        return webhookClient.delete()
                .uri(path)
                .retrieve()
                .onStatus(HttpStatusCode::is4xxClientError, this::handleClientError)
                .onStatus(HttpStatusCode::is5xxServerError, this::handleServerError)
                .toEntity(String.class);
    }

    /**
     * Execute PATCH request
     */
    private Mono<ResponseEntity<String>> executePatch(String path, String payload, Object body, MediaType mediaType,
            ProcessingContext<?> context) {
        if (isCumulocityInternal()) {
            // For Cumulocity internal, do GET + merge + PUT
            return patchObject(path, payload, context);
        } else {
            // For external, do direct PATCH
            return webhookClient.patch()
                    .uri(path)
                    .contentType(mediaType)
                    .bodyValue(body)
                    .retrieve()
                    .onStatus(HttpStatusCode::is4xxClientError, this::handleClientError)
                    .onStatus(HttpStatusCode::is5xxServerError, this::handleServerError)
                    .toEntity(String.class);
        }
    }

    /**
     * Handle PATCH for Cumulocity internal (GET + merge + PUT)
     */
    public Mono<ResponseEntity<String>> patchObject(String path, String payload, ProcessingContext<?> context) {
        // Get logging flags from context
        final boolean enableDetailedLogging = context != null &&
                (context.getMapping().getDebug() || context.getServiceConfiguration().getLogPayload());

        log.info("{} - PATCH: Starting GET+merge+PUT for path: {}", tenant, path);

        if (enableDetailedLogging) {
            log.info("{} - PATCH: Update payload: {}", tenant, payload);
        }

        return webhookClient.get()
                .uri(path)
                .retrieve()
                .onStatus(HttpStatusCode::is4xxClientError, this::handleClientError)
                .onStatus(HttpStatusCode::is5xxServerError, this::handleServerError)
                .toEntity(String.class)
                .flatMap(existingResponse -> {
                    try {
                        if (enableDetailedLogging) {
                            log.info("{} - PATCH: Existing object retrieved: {}", tenant, existingResponse.getBody());
                        }

                        String mergedPayload = mergeJsonObjects(existingResponse.getBody(), payload, context);

                        if (enableDetailedLogging) {
                            log.info("{} - PATCH: Merged payload for PUT: {}", tenant, mergedPayload);
                        }

                        return webhookClient.put()
                                .uri(path)
                                .contentType(MediaType.APPLICATION_JSON)
                                .body(BodyInserters.fromValue(mergedPayload))
                                .retrieve()
                                .onStatus(HttpStatusCode::is4xxClientError, this::handleClientError)
                                .onStatus(HttpStatusCode::is5xxServerError, this::handleServerError)
                                .toEntity(String.class);
                    } catch (IOException e) {
                        log.error("{} - PATCH: Error merging JSON: {}", tenant, e.getMessage(), e);
                        return Mono.error(new ProcessingException("Error merging JSON: " + e.getMessage(), e));
                    }
                });
    }

    /**
     * Merge JSON objects for PATCH operation
     */
    public String mergeJsonObjects(String existingJson, String newJson, ProcessingContext<?> context) throws IOException {
        JsonNode existingNode = objectMapper.readTree(existingJson);
        JsonNode newNode = objectMapper.readTree(newJson);
        JsonNode mergedNode = mergeNodes(existingNode, newNode, context);
        return objectMapper.writeValueAsString(mergedNode);
    }

    /**
     * Merge JSON nodes (top-level merge)
     */
    public JsonNode mergeNodes(JsonNode existingNode, JsonNode updateNode, ProcessingContext<?> context) {
        ObjectNode result = objectMapper.createObjectNode();

        // First, copy all existing fields
        Iterator<String> existingFieldNames = existingNode.fieldNames();
        while (existingFieldNames.hasNext()) {
            String fieldName = existingFieldNames.next();
            result.set(fieldName, existingNode.get(fieldName));
        }

        // Then, update/add fields from updateNode
        Iterator<String> updateFieldNames = updateNode.fieldNames();
        while (updateFieldNames.hasNext()) {
            String fieldName = updateFieldNames.next();
            JsonNode fieldValue = updateNode.get(fieldName);

            if (result.has(fieldName)) {
                JsonNode existingValue = result.get(fieldName);

                if (existingValue.isObject() && fieldValue.isObject()) {
                    result.set(fieldName, deepMergeObjects(existingValue, fieldValue));
                } else {
                    result.set(fieldName, fieldValue);
                }
            } else {
                result.set(fieldName, fieldValue);
            }
        }

        // Remove read-only fields that Cumulocity rejects in PUT requests
        removeReadOnlyFields(result, context);

        return result;
    }

    /**
     * Remove read-only system fields from a JSON node before sending to Cumulocity.
     * These fields are returned in GET responses but cannot be updated via PUT.
     */
    private void removeReadOnlyFields(ObjectNode node, ProcessingContext<?> context) {
        List<String> removedFields = new ArrayList<>();
        for (String field : READ_ONLY_FIELDS) {
            if (node.has(field)) {
                node.remove(field);
                removedFields.add(field);
            }
        }

        if (!removedFields.isEmpty()) {
            // Get logging flags from context
            boolean enableDetailedLogging = context != null &&
                    (context.getMapping().getDebug() || context.getServiceConfiguration().getLogPayload());

            if (enableDetailedLogging) {
                log.info("{} - PATCH: Removed read-only fields from merged object: {}", tenant, removedFields);
            } else {
                log.debug("{} - PATCH: Removed {} read-only fields from merged object", tenant, removedFields.size());
            }
        }
    }

    /**
     * Deep merge JSON objects (preserves all fields)
     */
    private JsonNode deepMergeObjects(JsonNode existingObj, JsonNode updateObj) {
        ObjectNode result = objectMapper.createObjectNode();

        // Copy all existing fields
        Iterator<String> existingFieldNames = existingObj.fieldNames();
        while (existingFieldNames.hasNext()) {
            String fieldName = existingFieldNames.next();
            result.set(fieldName, existingObj.get(fieldName));
        }

        // Update with new fields
        Iterator<String> updateFieldNames = updateObj.fieldNames();
        while (updateFieldNames.hasNext()) {
            String fieldName = updateFieldNames.next();
            JsonNode fieldValue = updateObj.get(fieldName);

            if (result.has(fieldName) && result.get(fieldName).isObject() && fieldValue.isObject()) {
                result.set(fieldName, deepMergeObjects(result.get(fieldName), fieldValue));
            } else {
                result.set(fieldName, fieldValue);
            }
        }

        return result;
    }

    /**
     * Handle client errors (4xx)
     */
    private Mono<Throwable> handleClientError(
            ClientResponse response) {
        String error = "Client error: " + response.statusCode();
        if (response.statusCode().value() == 401) {
            log.error("{} - {} for {} {} (WWW-Authenticate: {})", tenant, error,
                    response.request().getMethod(), response.request().getURI(),
                    response.headers().header("WWW-Authenticate"));
        } else {
            log.error("{} - {} for {} {}", tenant, error,
                    response.request().getMethod(), response.request().getURI());
        }
        return Mono.error(new ProcessingException(error, response.statusCode().value()));
    }

    /**
     * Handle server errors (5xx)
     */
    private Mono<Throwable> handleServerError(
            ClientResponse response) {
        String error = "Server error: " + response.statusCode();
        log.error("{} - {}", tenant, error);
        return Mono.error(new ProcessingException(error, response.statusCode().value()));
    }

    @Override
    public boolean isConfigValid(ConnectorConfiguration configuration) {
        if (configuration == null) {
            return false;
        }

        if (isCumulocityInternal()) {
            MicroserviceCredentials msc = serviceRegistry.getMicroserviceCredential(tenant);
            if (msc == null || StringUtils.isEmpty(msc.getUsername()) || StringUtils.isEmpty(msc.getPassword())) {
                return false;
            }
        }

        // Validate authentication
        String authentication = (String) configuration.getProperties().get("authentication");
        String user = (String) configuration.getProperties().get("user");
        String password = (String) configuration.getProperties().get("password");
        String token = (String) configuration.getProperties().get("token");

        if ("Basic".equalsIgnoreCase(authentication)) {
            if (StringUtils.isEmpty(user) || StringUtils.isEmpty(password)) {
                return false;
            }
        } else if ("Bearer".equalsIgnoreCase(authentication)) {
            if (StringUtils.isEmpty(token)) {
                return false;
            }
        }

        // Check required properties
        if (!validateSpecifiedProperties(configuration)) {
            return false;
        }

        return true;
    }

    @Override
    public Boolean supportsWildcardInTopic(Direction direction) {
        return readWildcardFlag(direction, false, true);
    }

    @Override
    public void monitorSubscriptions() {
        // WebHook is outbound only - no subscriptions to monitor
    }

    @Override
    protected void connectorSpecificHousekeeping(String tenant) {
        // Optional: Periodic health check
        String healthEndpoint = (String) connectorConfiguration.getProperties().get("baseUrlHealthEndpoint");

        // A publish found the endpoint unreachable and marked the connector disconnected: the health endpoint says
        // when it is back, and the connector reports itself connected again, which resumes its device WebSockets.
        if (downByPublish && !StringUtils.isEmpty(healthEndpoint) && webhookClient != null
                && shouldConnect() && !isConnectInProgress()) {
            try {
                checkHealth().timeout(REQUEST_TIMEOUT).block();
                downByPublish = false;
                log.info("{} - WebHook endpoint is reachable again, connector: {}", tenant, connectorName);
                connectionStateManager.setConnected(true);
            } catch (Exception e) {
                log.debug("{} - WebHook endpoint still unreachable: {}", tenant, e.getMessage());
            }
            return;
        }

        if (!StringUtils.isEmpty(healthEndpoint) && isConnected()) {
            try {
                checkHealth().subscribe(
                        response -> log.debug("{} - Health check passed", tenant),
                        error -> log.warn("{} - Health check failed: {}", tenant, error.getMessage()));
            } catch (Exception e) {
                log.warn("{} - Error during health check: {}", tenant, e.getMessage());
            }
        }
    }

    @Override
    public List<Direction> supportedDirections() {
        return Collections.singletonList(Direction.OUTBOUND);
    }

    @Override
    public String getConnectorIdentifier() {
        return connectorIdentifier;
    }

    @Override
    public String getConnectorName() {
        return connectorName;
    }

    /**
     * Create WebHook connector specification
     */
    private ConnectorSpecification createConnectorSpecification() {
        return ConnectorSpecificationBuilder
                .create("Webhook", ConnectorType.WEB_HOOK)
                .description("Webhook to send outbound messages to the configured REST endpoint as POST in JSON format. " +
                        "The publishTopic is appended to the REST endpoint. " +
                        "In case the endpoint does not end with a trailing / and the publishTopic does not start with a / it is automatically added. " +
                        "The health endpoint is tested with a GET request. " +
                        "Supports POST, PUT, PATCH, and DELETE methods.")
                .supportsMessageContext(true)
                .supportedDirections(supportedDirections())

                // Cumulocity internal mode toggle
                .property("cumulocityInternal", ConnectorPropertyBuilder.optionalBoolean()
                        .group(ConnectorPropertyGroup.CONNECTION)
                        .label("Use Cumulocity API of this tenant")
                        .order(7)
                        .description("When checked the webHook connector can automatically connect to the Cumulocity instance the mapper is deployed to.")
                        .defaultValue(false))

                // External URL configuration (only when not using internal mode)
                .property("baseUrl", ConnectorPropertyBuilder.requiredString()
                        .group(ConnectorPropertyGroup.CONNECTION)
                        .label("Base URL")
                        .description("Base URL of the REST endpoint. The publish topic of each mapping is appended to it.")
                        .order(0)
                        .condition("cumulocityInternal", "false"))

                .property("authentication", ConnectorPropertyBuilder.optionalOption()
                        .group(ConnectorPropertyGroup.AUTHENTICATION)
                        .description("Authentication sent with each request.")
                        .order(1)
                        .options("None", "Basic", "Bearer")
                        .defaultValue("None")
                        .condition("cumulocityInternal", "false"))

                .property("user", ConnectorPropertyBuilder.requiredString()
                        .group(ConnectorPropertyGroup.AUTHENTICATION)
                        .description("User name for Basic authentication.")
                        .order(2)
                        .condition("authentication", "Basic"))

                .property("password", ConnectorPropertyBuilder.requiredSensitive()
                        .group(ConnectorPropertyGroup.AUTHENTICATION)
                        .description("Password for Basic authentication.")
                        .order(3)
                        .condition("authentication", "Basic"))

                .property("token", ConnectorPropertyBuilder.requiredSensitive()
                        .group(ConnectorPropertyGroup.AUTHENTICATION)
                        .description("Bearer token sent in the Authorization header.")
                        .order(4)
                        .condition("authentication", "Bearer"))

                .property("headerAccept", ConnectorPropertyBuilder.optionalString()
                        .group(ConnectorPropertyGroup.REQUEST)
                        .label("Accept header")
                        .description("Value of the Accept header sent with each request.")
                        .order(5)
                        .defaultValue("application/json")
                        .condition("cumulocityInternal", "false"))

                .property("baseUrlHealthEndpoint", ConnectorPropertyBuilder.optionalString()
                        .group(ConnectorPropertyGroup.REQUEST)
                        .label("Health endpoint")
                        .order(6)
                        .description("Endpoint called with a GET request to test the connection.")
                        .condition("cumulocityInternal", "false"))

                .property("headers", ConnectorPropertyBuilder.create(ConnectorPropertyType.MAP_PROPERTY)
                        .group(ConnectorPropertyGroup.REQUEST)
                        .order(8)
                        .description("Additional headers sent with every request.")
                        .required(false)
                        .defaultValue(new HashMap<String, String>())
                        .condition("cumulocityInternal", "false"))

                // Wildcard support (read-only)
                .property("supportsWildcardInTopicInbound", ConnectorPropertyBuilder.optionalBoolean()
                        .group(ConnectorPropertyGroup.ADVANCED)
                        .label("Wildcards in inbound topics")
                        .description("Allow wildcards (+ and #) in the topic of inbound mappings.")
                        .order(9)
                        .readonly(true)
                        .hidden(true)
                        .defaultValue(false))

                .property("supportsWildcardInTopicOutbound", ConnectorPropertyBuilder.optionalBoolean()
                        .group(ConnectorPropertyGroup.ADVANCED)
                        .label("Wildcards in outbound topics")
                        .description("Allow wildcards (+ and #) in the publish topic of outbound mappings.")
                        .order(10)
                        .readonly(true)
                        .defaultValue(true))

                .build();
    }

}