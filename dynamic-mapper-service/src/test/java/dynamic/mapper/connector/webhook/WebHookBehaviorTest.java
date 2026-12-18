/*
 * Copyright (c) 2022-2026 Cumulocity GmbH.
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package dynamic.mapper.connector.webhook;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

import jakarta.ws.rs.NotSupportedException;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import dynamic.mapper.connector.core.client.ConnectionTestResult;
import dynamic.mapper.configuration.ConnectorConfiguration;
import dynamic.mapper.configuration.ServiceConfiguration;
import dynamic.mapper.connector.core.client.ConnectionStateManager;
import dynamic.mapper.model.API;
import dynamic.mapper.model.Direction;
import dynamic.mapper.model.DynamicMapperRequest;
import dynamic.mapper.model.Mapping;
import dynamic.mapper.processor.ConnectorNotConnectedException;
import dynamic.mapper.processor.ProcessingException;
import dynamic.mapper.processor.runtime.ProcessingContext;
import dynamic.mapper.processor.util.ProcessingResultHelper;

/**
 * The webhook connector against a real local HTTP server: how a request is built (path, headers, authentication),
 * how the answer maps to errors that decide between retry and acknowledge, the Cumulocity-internal mode with its
 * GET + merge + PUT, the connection test and the health check.
 */
class WebHookBehaviorTest {

    private record Recorded(String method, String uri, Map<String, String> headers, String body) {
    }

    private HttpServer server;
    private final List<Recorded> recorded = new CopyOnWriteArrayList<>();
    /** Answers a request; the default is 200 with an empty body. */
    private volatile Function<Recorded, int[]> statusFor = r -> new int[] { 200 };
    private volatile Function<Recorded, String> bodyFor = r -> "";
    private final Map<String, Object> properties = new HashMap<>();
    private ConnectorConfiguration configuration;
    private ConnectionStateManager stateManager;
    private WebHook webHook;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("0.0.0.0"), 0), 0);
        server.createContext("/", exchange -> {
            Map<String, String> headers = new LinkedHashMap<>();
            exchange.getRequestHeaders().forEach((k, v) -> headers.put(k.toLowerCase(), v.get(0)));
            Recorded request = new Recorded(exchange.getRequestMethod(), exchange.getRequestURI().toString(),
                    headers, new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            recorded.add(request);
            int status = statusFor.apply(request)[0];
            byte[] answer = bodyFor.apply(request).getBytes(StandardCharsets.UTF_8);
            if (answer.length == 0 || "HEAD".equals(request.method())) {
                exchange.sendResponseHeaders(status, -1);
            } else {
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(status, answer.length);
                exchange.getResponseBody().write(answer);
            }
            exchange.close();
        });
        server.start();

        configuration = mock(ConnectorConfiguration.class);
        when(configuration.getProperties()).thenReturn(properties);
        when(configuration.getEnabled()).thenReturn(true);
        stateManager = mock(ConnectionStateManager.class);
        properties.put("cumulocityInternal", false);

        webHook = new WebHook() {
            @Override
            protected boolean isReadyToPublish() {
                return ReflectionTestUtils.getField(this, "webhookClient") != null;
            }
        };
        ReflectionTestUtils.setField(webHook, "tenant", "t1");
        ReflectionTestUtils.setField(webHook, "connectorName", "webhook");
        ReflectionTestUtils.setField(webHook, "connectorConfiguration", configuration);
        ReflectionTestUtils.setField(webHook, "objectMapper", new ObjectMapper());
        ReflectionTestUtils.setField(webHook, "connectionStateManager", stateManager);
        useBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    private void useBaseUrl(String baseUrl) {
        properties.put("baseUrl", baseUrl);
        ReflectionTestUtils.setField(webHook, "baseUrl", baseUrl);
        ReflectionTestUtils.setField(webHook, "baseUrlEndsWithSlash", baseUrl.endsWith("/"));
        ReflectionTestUtils.setField(webHook, "webhookClient", WebClient.builder()
                .baseUrl(baseUrl.split("\\?")[0])
                .clientConnector(new ReactorClientHttpConnector(HttpClient.create(ConnectionProvider.newConnection())))
                .build());
    }

    private ProcessingContext<Object> publish(DynamicMapperRequest... requests) {
        ProcessingContext<Object> context = ProcessingContext.builder()
                .mapping(Mapping.builder().name("outbound").debug(false).build())
                .serviceConfiguration(new ServiceConfiguration())
                .resolvedPublishTopic("device/out")
                .requests(List.of(requests))
                .build();
        webHook.publishMEAO(context);
        return context;
    }

    private static DynamicMapperRequest request(RequestMethod method, String payload, String topic) {
        return DynamicMapperRequest.builder().method(method).request(payload).publishTopic(topic).build();
    }

    private static int status(ProcessingContext<?> context) {
        return ProcessingResultHelper.httpStatusOf(context.getErrors().get(0));
    }

    // ---------------------------------------------------------------- status mapping

    @Test
    void aClientErrorIsRecordedWithItsStatusOnTheRequestAndTheContext() {
        statusFor = r -> new int[] { 400 };

        ProcessingContext<Object> context = publish(request(RequestMethod.POST, "{}", "out"));

        assertEquals(1, context.getErrors().size());
        assertEquals(400, status(context));
        assertTrue(context.getRequests().get(0).hasError());
        assertTrue(context.getErrors().get(0).getMessage().startsWith("Error publishing to "), context.getErrors().get(0).getMessage());
    }

    @Test
    void aServerErrorKeepsItsStatusSoTheMessageIsRetried() {
        statusFor = r -> new int[] { 503 };

        ProcessingContext<Object> context = publish(request(RequestMethod.POST, "{}", "out"));

        assertEquals(503, status(context));
        assertFalse(context.getRequests().get(0).getError() instanceof ConnectorNotConnectedException,
                "an answering endpoint is reachable");
    }

    @Test
    void aFailedRequestDoesNotStopTheNextOneOfTheSameContext() {
        statusFor = r -> new int[] { r.uri().endsWith("/bad") ? 422 : 200 };

        ProcessingContext<Object> context = publish(request(RequestMethod.POST, "{\"n\":1}", "bad"),
                request(RequestMethod.POST, "{\"n\":2}", "good"));

        assertEquals(List.of("/bad", "/good"), recorded.stream().map(Recorded::uri).toList());
        assertEquals(1, context.getErrors().size());
        assertTrue(context.getRequests().get(0).hasError());
        assertFalse(context.getRequests().get(1).hasError());
    }

    @Test
    void aDeleteIsSentWithoutBody() {
        publish(request(RequestMethod.DELETE, "{\"ignored\":true}", "things/7"));

        assertEquals(1, recorded.size());
        assertEquals("DELETE", recorded.get(0).method());
        assertEquals("/things/7", recorded.get(0).uri());
        assertEquals("", recorded.get(0).body());
    }

    @Test
    void anExternalPatchIsSentAsOneRequestWithTheGivenBody() {
        publish(request(RequestMethod.PATCH, "{\"a\":1}", "things/7"));

        assertEquals(1, recorded.size());
        assertEquals("PATCH", recorded.get(0).method());
        assertEquals("{\"a\":1}", recorded.get(0).body());
    }

    // ---------------------------------------------------------------- path building

    @Test
    void theTopicIsAppendedWithASlashWhenTheBaseUrlHasNone() {
        publish(request(RequestMethod.POST, "{}", "out/1"));

        assertEquals("/out/1", recorded.get(0).uri());
    }

    @Test
    void aBaseUrlWithATrailingSlashIsNotDoubled() {
        useBaseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/api/");

        publish(request(RequestMethod.POST, "{}", "out/1"));

        assertEquals("/api/out/1", recorded.get(0).uri());
    }

    @Test
    void aLeadingSlashOfTheTopicIsKept() {
        publish(request(RequestMethod.POST, "{}", "/out"));

        assertEquals("/out", recorded.get(0).uri());
    }

    @Test
    void theQueryOfTheBaseUrlMovesBehindTheTopic() {
        useBaseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/api?key=abc");

        publish(request(RequestMethod.POST, "{}", "out"));

        assertEquals("/api/out?key=abc", recorded.get(0).uri());
    }

    @Test
    void theContextTopicIsUsedWhenTheRequestHasNone() {
        publish(request(RequestMethod.POST, "{}", null));

        assertEquals("/device/out", recorded.get(0).uri());
    }

    @Test
    void aRequestWithoutPayloadIsSkippedAndOneWithoutAnyPathIsMarkedFailed() {
        ProcessingContext<Object> context = ProcessingContext.builder()
                .mapping(Mapping.builder().name("outbound").debug(false).build())
                .serviceConfiguration(new ServiceConfiguration())
                .resolvedPublishTopic(null)
                .requests(List.of(request(RequestMethod.POST, null, "out"),
                        request(RequestMethod.POST, "{}", null)))
                .build();

        webHook.publishMEAO(context);

        assertTrue(recorded.isEmpty());
        assertFalse(context.getRequests().get(0).hasError());
        assertEquals("No publish path specified", context.getRequests().get(1).getError().getMessage());
        assertTrue(context.getErrors().isEmpty(), "the missing path is only on the request");
    }

    @Test
    void aContextWithoutRequestsPublishesNothing() {
        ProcessingContext<Object> context = ProcessingContext.builder()
                .mapping(Mapping.builder().name("outbound").build())
                .serviceConfiguration(new ServiceConfiguration())
                .requests(new ArrayList<>())
                .build();

        webHook.publishMEAO(context);

        assertTrue(recorded.isEmpty());
        assertTrue(context.getErrors().isEmpty());
    }

    // ---------------------------------------------------------------- unreachable endpoint and housekeeping

    @Test
    void anUnreachableEndpointWithAHealthEndpointMarksTheConnectorUnavailable() {
        properties.put("baseUrlHealthEndpoint", "/health");
        when(stateManager.isConnected()).thenReturn(true);
        server.stop(0);

        ProcessingContext<Object> context = publish(request(RequestMethod.POST, "{}", "out"));

        assertEquals(503, status(context));
        assertTrue(context.getRequests().get(0).getError() instanceof ConnectorNotConnectedException);
        assertEquals(Boolean.TRUE, ReflectionTestUtils.getField(webHook, "downByPublish"));
        verify(stateManager).setConnected(eq(false), any(Throwable.class));
    }

    @Test
    void anUnreachableEndpointWithoutAHealthEndpointStaysConnectedOnPaper() {
        server.stop(0);

        ProcessingContext<Object> context = publish(request(RequestMethod.POST, "{}", "out"));

        assertEquals(503, status(context));
        assertEquals(Boolean.FALSE, ReflectionTestUtils.getField(webHook, "downByPublish"));
        verify(stateManager, never()).setConnected(eq(false), any(Throwable.class));
    }

    @Test
    void housekeepingReportsTheConnectorConnectedAgainOnceTheHealthEndpointAnswers() {
        properties.put("baseUrlHealthEndpoint", "/health");
        ReflectionTestUtils.setField(webHook, "downByPublish", true);
        statusFor = r -> new int[] { 500 };

        ReflectionTestUtils.invokeMethod(webHook, "connectorSpecificHousekeeping", "t1");

        assertEquals(Boolean.TRUE, ReflectionTestUtils.getField(webHook, "downByPublish"), "still down");
        verify(stateManager, never()).setConnected(true);

        statusFor = r -> new int[] { 200 };

        ReflectionTestUtils.invokeMethod(webHook, "connectorSpecificHousekeeping", "t1");

        assertEquals(Boolean.FALSE, ReflectionTestUtils.getField(webHook, "downByPublish"));
        verify(stateManager).setConnected(true);
        assertEquals(List.of("/health", "/health"), recorded.stream().map(Recorded::uri).toList());
    }

    @Test
    void housekeepingLeavesAConnectorAloneThatWasNotMarkedDown() {
        properties.put("baseUrlHealthEndpoint", "/health");
        when(stateManager.isConnected()).thenReturn(false);

        ReflectionTestUtils.invokeMethod(webHook, "connectorSpecificHousekeeping", "t1");

        assertTrue(recorded.isEmpty());
        verify(stateManager, never()).setConnected(true);
    }

    // ---------------------------------------------------------------- Cumulocity-internal mode

    @Test
    void anInternalRequestGoesToTheApiPathWithTheCumulocityPayload() {
        properties.put("cumulocityInternal", true);
        DynamicMapperRequest request = DynamicMapperRequest.builder().api(API.MEASUREMENT).request("{\"raw\":1}")
                .requestCumulocity("{\"type\":\"c8y_Temp\"}").build();

        ProcessingContext<Object> context = publish(request);

        assertTrue(context.getErrors().isEmpty(), String.valueOf(context.getErrors()));
        assertEquals(1, recorded.size());
        assertEquals("POST", recorded.get(0).method(), "no method defaults to POST");
        assertEquals("/measurement/measurements", recorded.get(0).uri());
        assertEquals("{\"type\":\"c8y_Temp\"}", recorded.get(0).body());
    }

    @Test
    void theTopicDecidesTheInternalApiOverThePresetOne() {
        properties.put("cumulocityInternal", true);
        DynamicMapperRequest request = DynamicMapperRequest.builder().api(API.EVENT).request("{}")
                .publishTopic("alarms/55").method(RequestMethod.POST).build();

        publish(request);

        assertEquals("/alarm/alarms", recorded.get(0).uri());
        assertEquals(API.ALARM, request.getApi());
    }

    @Test
    void anInternalPathFromTheRequestWinsOverTheApiPath() {
        properties.put("cumulocityInternal", true);
        DynamicMapperRequest request = DynamicMapperRequest.builder().api(API.INVENTORY).request("{\"a\":1}")
                .pathCumulocity("/inventory/managedObjects/5").method(RequestMethod.PUT).build();

        publish(request);

        assertEquals("PUT", recorded.get(0).method());
        assertEquals("/inventory/managedObjects/5", recorded.get(0).uri());
    }

    @Test
    void anInternalPatchReadsMergesAndWritesBackWithoutTheReadOnlyFields() {
        properties.put("cumulocityInternal", true);
        statusFor = r -> new int[] { 200 };
        bodyFor = r -> "GET".equals(r.method())
                ? "{\"id\":\"5\",\"self\":\"http://x\",\"owner\":\"me\",\"name\":\"old\","
                        + "\"c8y_Hardware\":{\"model\":\"A\",\"serial\":\"S\"}}"
                : "";
        DynamicMapperRequest request = DynamicMapperRequest.builder().api(API.INVENTORY)
                .request("{\"c8y_Hardware\":{\"model\":\"B\"},\"extra\":1}")
                .pathCumulocity("/inventory/managedObjects/5").method(RequestMethod.PATCH).build();

        ProcessingContext<Object> context = publish(request);

        assertTrue(context.getErrors().isEmpty(), String.valueOf(context.getErrors()));
        assertEquals(List.of("GET", "PUT"), recorded.stream().map(Recorded::method).toList());
        JsonNode put = readJson(recorded.get(1).body());
        assertEquals("old", put.get("name").asText());
        assertEquals("B", put.get("c8y_Hardware").get("model").asText());
        assertEquals("S", put.get("c8y_Hardware").get("serial").asText());
        assertEquals(1, put.get("extra").asInt());
        assertFalse(put.has("id") || put.has("self") || put.has("owner"), put.toString());
    }

    @Test
    void anInternalPatchWhoseObjectIsMissingWritesNothing() {
        properties.put("cumulocityInternal", true);
        statusFor = r -> new int[] { 404 };
        DynamicMapperRequest request = DynamicMapperRequest.builder().api(API.INVENTORY).request("{\"a\":1}")
                .pathCumulocity("/inventory/managedObjects/9").method(RequestMethod.PATCH).build();

        ProcessingContext<Object> context = publish(request);

        assertEquals(List.of("GET"), recorded.stream().map(Recorded::method).toList());
        assertEquals(404, status(context));
    }

    @Test
    void anInternalPatchWithAnUnparsableBodyIsReportedAndNothingIsWritten() {
        properties.put("cumulocityInternal", true);
        bodyFor = r -> "not json";
        DynamicMapperRequest request = DynamicMapperRequest.builder().api(API.INVENTORY).request("{\"a\":1}")
                .pathCumulocity("/inventory/managedObjects/9").method(RequestMethod.PATCH).build();

        ProcessingContext<Object> context = publish(request);

        assertEquals(List.of("GET"), recorded.stream().map(Recorded::method).toList());
        assertEquals(1, context.getErrors().size());
        assertTrue(context.getRequests().get(0).hasError());
    }

    @Test
    void aRawPayloadIsNeverSentToCumulocity() {
        properties.put("cumulocityInternal", true);
        DynamicMapperRequest request = DynamicMapperRequest.builder().api(API.MEASUREMENT).request("AAEC")
                .rawPayload(true).build();

        ProcessingContext<Object> context = publish(request);

        assertTrue(recorded.isEmpty());
        assertEquals("A raw payload cannot be sent to Cumulocity: use a connector for an external system",
                request.getError().getMessage());
        assertEquals(1, context.getErrors().size());
    }

    @Test
    void anInternalRequestWithoutApiAndWithAnUnknownTopicIsRejected() {
        properties.put("cumulocityInternal", true);
        DynamicMapperRequest unknownTopic = DynamicMapperRequest.builder().request("{}").publishTopic("nonsense/x")
                .build();
        DynamicMapperRequest nothing = DynamicMapperRequest.builder().request("{}").build();

        ProcessingContext<Object> context = ProcessingContext.builder()
                .mapping(Mapping.builder().name("outbound").build())
                .serviceConfiguration(new ServiceConfiguration())
                .requests(List.of(unknownTopic, nothing))
                .build();
        webHook.publishMEAO(context);

        assertTrue(recorded.isEmpty());
        assertEquals("Cannot derive API type from topic: nonsense/x", unknownTopic.getError().getMessage());
        assertEquals("No publishTopic available and no API set for cumulocityInternal connector",
                nothing.getError().getMessage());
    }

    @Test
    void anUnknownTopicKeepsThePresetApi() {
        properties.put("cumulocityInternal", true);
        DynamicMapperRequest request = DynamicMapperRequest.builder().api(API.EVENT).request("{}")
                .publishTopic("nonsense/x").build();

        publish(request);

        assertEquals("/event/events", recorded.get(0).uri());
    }

    private JsonNode readJson(String json) {
        try {
            return new ObjectMapper().readTree(json);
        } catch (IOException e) {
            throw new AssertionError(json, e);
        }
    }

    // ---------------------------------------------------------------- merge

    @Test
    void mergingTakesTheUpdateOverTheExistingValueAndDropsTheReadOnlyFields() throws IOException {
        String merged = webHook.mergeJsonObjects(
                "{\"id\":\"1\",\"owner\":\"o\",\"keep\":1,\"nested\":{\"a\":1,\"b\":2},\"list\":[1]}",
                "{\"nested\":{\"b\":3,\"c\":4},\"list\":[2],\"new\":true}", null);

        JsonNode result = readJson(merged);
        assertEquals(1, result.get("keep").asInt());
        assertEquals(1, result.get("nested").get("a").asInt());
        assertEquals(3, result.get("nested").get("b").asInt());
        assertEquals(4, result.get("nested").get("c").asInt());
        assertEquals(2, result.get("list").get(0).asInt(), "a non-object value is replaced, not merged");
        assertTrue(result.get("new").asBoolean());
        assertFalse(result.has("id") || result.has("owner"), merged);
    }

    @Test
    void mergingInvalidJsonFails() {
        assertThrows(IOException.class, () -> webHook.mergeJsonObjects("{", "{}", null));
    }

    // ---------------------------------------------------------------- connection test

    private static String lanAddress() throws IOException {
        for (NetworkInterface nic : Collections.list(NetworkInterface.getNetworkInterfaces())) {
            if (!nic.isUp() || nic.isLoopback()) {
                continue;
            }
            for (InetAddress address : Collections.list(nic.getInetAddresses())) {
                if (address instanceof Inet4Address && !address.isLinkLocalAddress() && !address.isLoopbackAddress()) {
                    return address.getHostAddress();
                }
            }
        }
        return null;
    }

    /** The SSRF guard refuses loopback, so the connection tests need a non-loopback address of this host. */
    private void useLanBaseUrl() throws IOException {
        String lan = lanAddress();
        assumeTrue(lan != null, "no non-loopback IPv4 address on this host");
        properties.put("baseUrl", "http://" + lan + ":" + server.getAddress().getPort());
    }

    @Test
    void theConnectionTestRefusesALoopbackTarget() {
        ConnectionTestResult result = webHook.testConnection();

        assertFalse(result.success());
        assertTrue(result.message().startsWith("Connection failed: Host '127.0.0.1' resolves to an address that is not allowed"),
                result.message());
        assertTrue(recorded.isEmpty());
    }

    @Test
    void theConnectionTestNeedsABaseUrl() {
        properties.remove("baseUrl");

        ConnectionTestResult result = webHook.testConnection();

        assertFalse(result.success());
        assertEquals("baseUrl is required", result.message());
    }

    @Test
    void theConnectionTestSendsBasicCredentialsAcceptAndCustomHeaders() throws IOException {
        useLanBaseUrl();
        properties.put("authentication", "Basic");
        properties.put("user", "alice");
        properties.put("password", "s3cret");
        properties.put("headerAccept", "text/plain");
        Map<String, String> headers = new HashMap<>();
        headers.put("X-Api-Key", "k1");
        headers.put("X-Skipped", null);
        properties.put("headers", headers);

        ConnectionTestResult result = webHook.testConnection();

        assertTrue(result.success(), result.message());
        Recorded request = recorded.get(0);
        assertEquals("GET", request.method());
        assertEquals("Basic " + Base64.getEncoder().encodeToString("alice:s3cret".getBytes(StandardCharsets.UTF_8)),
                request.headers().get("authorization"));
        assertEquals("text/plain", request.headers().get("accept"));
        assertEquals("k1", request.headers().get("x-api-key"));
        assertFalse(request.headers().containsKey("x-skipped"));
    }

    @Test
    void theConnectionTestSendsABearerToken() throws IOException {
        useLanBaseUrl();
        properties.put("authentication", "Bearer");
        properties.put("token", "tok-1");

        webHook.testConnection();

        assertEquals("Bearer tok-1", recorded.get(0).headers().get("authorization"));
    }

    @Test
    void theConnectionTestSendsNoAuthorizationWhenTheCredentialsAreIncomplete() throws IOException {
        useLanBaseUrl();
        properties.put("authentication", "Basic");
        properties.put("user", "alice");

        webHook.testConnection();

        assertFalse(recorded.get(0).headers().containsKey("authorization"));
    }

    @Test
    void theConnectionTestAcceptsA404OfTheBaseUrlButNotOfAHealthEndpoint() throws IOException {
        useLanBaseUrl();
        statusFor = r -> new int[] { 404 };

        ConnectionTestResult withoutHealth = webHook.testConnection();

        assertTrue(withoutHealth.success(), withoutHealth.message());
        assertEquals(Integer.valueOf(404), withoutHealth.statusCode());
        assertTrue(withoutHealth.message().contains("typical for POST-only receivers"));

        properties.put("baseUrlHealthEndpoint", "/health");

        ConnectionTestResult withHealth = webHook.testConnection();

        assertFalse(withHealth.success());
        assertEquals("Server returned HTTP 404", withHealth.message());
        assertEquals("/health", recorded.get(1).uri());
    }

    @Test
    void theConnectionTestReportsRejectedCredentialsAndServerErrors() throws IOException {
        useLanBaseUrl();
        statusFor = r -> new int[] { 403 };

        ConnectionTestResult forbidden = webHook.testConnection();

        assertFalse(forbidden.success());
        assertTrue(forbidden.message().startsWith("Authentication failed (HTTP 403)"), forbidden.message());

        statusFor = r -> new int[] { 500 };

        ConnectionTestResult broken = webHook.testConnection();

        assertFalse(broken.success());
        assertEquals("Server returned HTTP 500", broken.message());
    }

    @Test
    void theConnectionTestOfAHealthyEndpointNamesTheHealthEndpoint() throws IOException {
        useLanBaseUrl();
        properties.put("baseUrlHealthEndpoint", "/up?deep=1");

        ConnectionTestResult result = webHook.testConnection();

        assertTrue(result.success());
        assertEquals("Connected, HTTP 200 (health endpoint)", result.message());
        assertEquals("/up?deep=1", recorded.get(0).uri());
    }

    // ---------------------------------------------------------------- health check

    @Test
    void theHealthCheckFailsWithTheStatusOfTheAnswer() {
        properties.put("baseUrlHealthEndpoint", "/health");
        statusFor = r -> new int[] { 404 };

        Exception notFound = assertThrows(Exception.class, () -> webHook.checkHealth().block());
        assertTrue(rootMessage(notFound).startsWith("Health check failed with client error: 404"), rootMessage(notFound));

        statusFor = r -> new int[] { 502 };

        Exception bad = assertThrows(Exception.class, () -> webHook.checkHealth().block());
        assertTrue(rootMessage(bad).startsWith("Health check failed with server error: 502"), rootMessage(bad));
    }

    @Test
    void theHealthCheckRefusesAnAbsoluteUrl() {
        properties.put("baseUrlHealthEndpoint", "http://evil.example/health");

        Exception error = assertThrows(Exception.class, () -> webHook.checkHealth().block());

        assertTrue(rootMessage(error).startsWith("Health endpoint must be a relative path"), rootMessage(error));
        assertTrue(recorded.isEmpty());
    }

    private static String rootMessage(Throwable t) {
        Throwable current = t;
        while (current.getClass().getSimpleName().equals("ReactiveException") && current.getCause() != null) {
            current = current.getCause();
        }
        return String.valueOf(current.getMessage());
    }

    // ---------------------------------------------------------------- configuration

    @Test
    void anExternalConfigurationIsValidWithTheCredentialsOfItsAuthentication() {
        properties.put("authentication", "None");
        assertTrue(webHook.isConfigValid(configuration));

        properties.put("authentication", "Basic");
        assertFalse(webHook.isConfigValid(configuration), "Basic needs user and password");
        properties.put("user", "alice");
        assertFalse(webHook.isConfigValid(configuration));
        properties.put("password", "pw");
        assertTrue(webHook.isConfigValid(configuration));

        properties.put("authentication", "Bearer");
        assertFalse(webHook.isConfigValid(configuration), "Bearer needs a token");
        properties.put("token", "t");
        assertTrue(webHook.isConfigValid(configuration));
    }

    @Test
    void aConfigurationWithoutABaseUrlIsInvalid() {
        properties.remove("baseUrl");

        assertFalse(webHook.isConfigValid(configuration));
        assertFalse(webHook.isConfigValid(null));
    }

    @Test
    void theWebhookIsOutboundOnlyAndRefusesInboundSubscriptions() {
        assertEquals(List.of(Direction.OUTBOUND), webHook.supportedDirections());
        assertTrue(webHook.supportsWildcardInTopic(Direction.OUTBOUND), "default of the outbound wildcard flag");
        assertFalse(webHook.supportsWildcardInTopic(Direction.INBOUND));
        assertTrue(webHook.supportsConnectionTest());
        NotSupportedException refused = assertThrows(NotSupportedException.class,
                () -> ReflectionTestUtils.invokeMethod(webHook, "subscribe", "topic", null));
        assertTrue(refused.getMessage().contains("does not support inbound mappings"));
    }

    @Test
    void theWildcardFlagsFollowTheConfiguredProperties() {
        properties.put("supportsWildcardInTopicOutbound", "false");
        properties.put("supportsWildcardInTopicInbound", true);

        assertFalse(webHook.supportsWildcardInTopic(Direction.OUTBOUND));
        assertTrue(webHook.supportsWildcardInTopic(Direction.INBOUND));
    }

    @Test
    void theSpecificationOffersTheDocumentedProperties() {
        Map<String, ?> specification = webHook.getConnectorSpecification().getProperties();

        assertTrue(specification.keySet().containsAll(List.of("cumulocityInternal", "baseUrl", "authentication",
                "user", "password", "token", "headerAccept", "baseUrlHealthEndpoint", "headers")),
                specification.keySet().toString());
        assertNull(webHook.getConnectorIdentifier());
        assertEquals("webhook", webHook.getConnectorName());
    }
}
