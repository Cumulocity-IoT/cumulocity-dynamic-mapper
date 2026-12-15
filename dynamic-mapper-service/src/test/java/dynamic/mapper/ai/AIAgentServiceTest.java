/*
 * Copyright (c) 2022-2026 Cumulocity GmbH.
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package dynamic.mapper.ai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.annotation.Tool;

import com.cumulocity.microservice.api.CumulocityClientProperties;
import com.cumulocity.microservice.context.ContextService;
import com.cumulocity.microservice.context.credentials.MicroserviceCredentials;
import com.cumulocity.microservice.subscription.service.MicroserviceSubscriptionsService;
import com.cumulocity.sdk.client.RestConnector;
import com.sun.net.httpserver.HttpServer;

import dynamic.mapper.configuration.ServiceConfiguration;
import dynamic.mapper.configuration.ServiceConfigurationService;

class AIAgentServiceTest {

    private ContextService<MicroserviceCredentials> contextService;
    private CumulocityClientProperties clientProperties;
    private ServiceConfigurationService configService;
    private AIAgentService service;
    private HttpServer server;
    private volatile String currentTenant;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        contextService = mock(ContextService.class);
        clientProperties = mock(CumulocityClientProperties.class);
        configService = mock(ServiceConfigurationService.class);
        service = new AIAgentService(contextService, mock(MicroserviceSubscriptionsService.class),
                clientProperties, mock(RestConnector.class), configService);
        useTenant("tenantA");
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    /** Context service answers per the "current" tenant, like the real thread-bound credentials. */
    private void useTenant(String tenant) {
        currentTenant = tenant;
        MicroserviceCredentials creds = MicroserviceCredentials.builder()
                .tenant(tenant).username("svc-" + tenant).password("pw-" + tenant).build();
        when(contextService.getContext()).thenReturn(creds);
    }

    // ---- @Tool surface ----

    @Test
    void exactlyOneToolIsExposedAndItIsTheJsonataEvaluator() {
        int tools = 0;
        for (Method m : AIAgentService.class.getDeclaredMethods()) {
            Tool t = m.getAnnotation(Tool.class);
            if (t != null) {
                tools++;
                assertEquals("evaluate-jsonata-expression", t.name());
                assertEquals("evaluateJsonataExpression", m.getName());
            }
        }
        assertEquals(1, tools);
    }

    // ---- evaluateJsonataExpression ----

    @Test
    void evaluatesExpressionAgainstJsonAndReturnsScalarAsText() {
        assertEquals("42", service.evaluateJsonataExpression("a.b + 40", "{\"a\":{\"b\":2}}"));
        assertEquals("hello", service.evaluateJsonataExpression("msg", "{\"msg\":\"hello\"}"));
    }

    @Test
    void returnsObjectsAndArraysAsPrettyPrintedJson() {
        String obj = service.evaluateJsonataExpression("{\"x\": a, \"y\": [1,2]}", "{\"a\":1}");
        assertTrue(obj.contains("\n"), "pretty printed: " + obj);
        assertTrue(obj.replaceAll("\\s", "").contains("\"x\":1"), obj);
        assertTrue(obj.replaceAll("\\s", "").contains("\"y\":[1,2]"), obj);
        String arr = service.evaluateJsonataExpression("items.n", "{\"items\":[{\"n\":1},{\"n\":2}]}");
        assertEquals("[1,2]", arr.replaceAll("\\s", ""));
    }

    @Test
    void expressionThatMatchesNothingReturnsNull() {
        assertNull(service.evaluateJsonataExpression("missing", "{\"a\":1}"));
    }

    @Test
    void rejectsNullOrEmptyExpressionAndSource() {
        IllegalArgumentException e1 = assertThrows(IllegalArgumentException.class,
                () -> service.evaluateJsonataExpression(null, "{}"));
        assertTrue(e1.getMessage().contains("expression"));
        assertThrows(IllegalArgumentException.class, () -> service.evaluateJsonataExpression("", "{}"));
        IllegalArgumentException e2 = assertThrows(IllegalArgumentException.class,
                () -> service.evaluateJsonataExpression("a", null));
        assertTrue(e2.getMessage().contains("Source JSON"));
        assertThrows(IllegalArgumentException.class, () -> service.evaluateJsonataExpression("a", ""));
    }

    @Test
    void whitespaceOnlyExpressionIsNotRejectedByValidation() {
        // pinned: only null/empty are validated; blank input falls through to the engine
        try {
            service.evaluateJsonataExpression("   ", "{}");
        } catch (RuntimeException e) {
            assertFalse(e instanceof IllegalArgumentException);
        }
    }

    @Test
    void invalidExpressionIsWrappedInRuntimeException() {
        RuntimeException e = assertThrows(RuntimeException.class,
                () -> service.evaluateJsonataExpression("(((", "{\"a\":1}"));
        assertEquals(RuntimeException.class, e.getClass());
        assertTrue(e.getCause() != null, "original engine error stays reachable");
    }

    @Test
    void invalidJsonSourceIsWrappedInRuntimeException() {
        RuntimeException e = assertThrows(RuntimeException.class,
                () -> service.evaluateJsonataExpression("a", "{not json"));
        assertTrue(e.getCause() != null);
    }

    @Test
    void evaluationNeverTouchesTenantServicesOrConfiguration() {
        service.evaluateJsonataExpression("a", "{\"a\":1}");
        verify(contextService, never()).getContext();
        verify(configService, never()).getServiceConfiguration(any());
    }

    // ---- addingAIAgentsToServiceConfiguration: tenant scoped ----

    @Test
    void fillsMissingAgentNamesAndSavesForTheCurrentTenant() throws Exception {
        ServiceConfiguration cfg = new ServiceConfiguration();
        when(configService.getServiceConfiguration("tenantA")).thenReturn(cfg);
        service.addingAIAgentsToServiceConfiguration();
        assertEquals("dynamic-mapper-jsonata-agent", cfg.getJsonataAgent());
        assertEquals("dynamic-mapper-smart-function-agent", cfg.getSmartFunctionAgent());
        verify(configService).saveServiceConfiguration("tenantA", cfg);
    }

    @Test
    void keepsAlreadyConfiguredAgentNames() throws Exception {
        ServiceConfiguration cfg = new ServiceConfiguration();
        cfg.setJsonataAgent("custom-j");
        when(configService.getServiceConfiguration("tenantA")).thenReturn(cfg);
        service.addingAIAgentsToServiceConfiguration();
        assertEquals("custom-j", cfg.getJsonataAgent());
        assertEquals("dynamic-mapper-smart-function-agent", cfg.getSmartFunctionAgent());

        ServiceConfiguration both = new ServiceConfiguration();
        both.setJsonataAgent("j");
        both.setSmartFunctionAgent("s");
        when(configService.getServiceConfiguration("tenantA")).thenReturn(both);
        service.addingAIAgentsToServiceConfiguration();
        assertEquals("j", both.getJsonataAgent());
        assertEquals("s", both.getSmartFunctionAgent());
    }

    @Test
    void tenantsAreIsolated_eachCallReadsAndWritesOnlyItsOwnTenantConfiguration() throws Exception {
        ServiceConfiguration cfgA = new ServiceConfiguration();
        ServiceConfiguration cfgB = new ServiceConfiguration();
        cfgB.setJsonataAgent("b-agent");
        when(configService.getServiceConfiguration("tenantA")).thenReturn(cfgA);
        when(configService.getServiceConfiguration("tenantB")).thenReturn(cfgB);

        service.addingAIAgentsToServiceConfiguration();
        useTenant("tenantB");
        service.addingAIAgentsToServiceConfiguration();

        assertEquals("dynamic-mapper-jsonata-agent", cfgA.getJsonataAgent());
        assertEquals("b-agent", cfgB.getJsonataAgent());
        verify(configService).saveServiceConfiguration("tenantA", cfgA);
        verify(configService).saveServiceConfiguration("tenantB", cfgB);
        verify(configService, never()).saveServiceConfiguration(eq("tenantA"), eq(cfgB));
        verify(configService, never()).saveServiceConfiguration(eq("tenantB"), eq(cfgA));
    }

    @Test
    void missingConfigurationIsNotCreatedOrSaved() throws Exception {
        when(configService.getServiceConfiguration("tenantA")).thenReturn(null);
        service.addingAIAgentsToServiceConfiguration();
        verify(configService, never()).saveServiceConfiguration(any(), any());
    }

    @Test
    void saveFailureIsSwallowedAndLeavesInMemoryDefaultsApplied() throws Exception {
        ServiceConfiguration cfg = new ServiceConfiguration();
        when(configService.getServiceConfiguration("tenantA")).thenReturn(cfg);
        doThrow(new SaveFailure()).when(configService).saveServiceConfiguration(any(), any());
        service.addingAIAgentsToServiceConfiguration(); // must not throw
        assertEquals("dynamic-mapper-jsonata-agent", cfg.getJsonataAgent());
    }

    private static final class SaveFailure extends RuntimeException {
        SaveFailure() {
            super("save failed");
        }
    }

    // ---- checkAIAgentAvailable / configureDefaultAIAgents ----

    private String startServer(int status, AtomicReference<String> seenAuth, AtomicReference<String> seenPath)
            throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            seenAuth.set(ex.getRequestHeaders().getFirst("Authorization"));
            seenPath.set(ex.getRequestURI().getPath());
            byte[] body = "{}".getBytes();
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(status, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @Test
    void availableWhenHealthEndpointAnswers2xx_usingTenantCredentials() throws Exception {
        AtomicReference<String> auth = new AtomicReference<>();
        AtomicReference<String> path = new AtomicReference<>();
        when(clientProperties.getBaseURL()).thenReturn(startServer(200, auth, path));
        assertTrue(service.checkAIAgentAvailable());
        assertEquals("/service/ai/health", path.get());
        assertEquals(MicroserviceCredentials.builder().tenant("tenantA").username("svc-tenantA").password("pw-tenantA")
                .build().toCumulocityCredentials().getAuthenticationString(), auth.get());
        assertTrue(auth.get().startsWith("Basic "));
    }

    @Test
    void authorizationHeaderFollowsTheCurrentTenant() throws Exception {
        AtomicReference<String> auth = new AtomicReference<>();
        AtomicReference<String> path = new AtomicReference<>();
        when(clientProperties.getBaseURL()).thenReturn(startServer(200, auth, path));
        service.checkAIAgentAvailable();
        String a = auth.get();
        useTenant("tenantB");
        service.checkAIAgentAvailable();
        assertFalse(a.equals(auth.get()), "tenant B must not reuse tenant A's credentials");
    }

    @Test
    void notAvailableOnServerError() throws Exception {
        when(clientProperties.getBaseURL()).thenReturn(startServer(500, new AtomicReference<>(), new AtomicReference<>()));
        assertFalse(service.checkAIAgentAvailable());
    }

    @Test
    void notAvailableOnNotFound() throws Exception {
        when(clientProperties.getBaseURL()).thenReturn(startServer(404, new AtomicReference<>(), new AtomicReference<>()));
        assertFalse(service.checkAIAgentAvailable());
    }

    @Test
    void notAvailableAndDoesNotHangWhenTheServerAcceptsButNeverAnswers() throws Exception {
        // A half-open connection must not block the caller: the health check has a read timeout.
        CountDownLatch never = new CountDownLatch(1);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            try {
                never.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            ex.close();
        });
        server.start();
        when(clientProperties.getBaseURL()).thenReturn("http://127.0.0.1:" + server.getAddress().getPort());
        service.healthCheckTimeoutMs = 300;

        long start = System.nanoTime();
        boolean available = service.checkAIAgentAvailable();
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        never.countDown();

        assertFalse(available);
        assertTrue(elapsedMs < 5_000, "must give up after the read timeout, took " + elapsedMs + " ms");
    }

    @Test
    void healthCheckTimeoutDefaultIsBounded() {
        assertEquals(5_000, AIAgentService.HEALTH_CHECK_TIMEOUT_MS);
        assertEquals(AIAgentService.HEALTH_CHECK_TIMEOUT_MS, service.healthCheckTimeoutMs);
    }

    @Test
    void notAvailableWhenNothingListens() throws Exception {
        // grab a free port, then close it so the connection is refused
        HttpServer probe = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        probe.start();
        int port = probe.getAddress().getPort();
        probe.stop(0);
        when(clientProperties.getBaseURL()).thenReturn("http://127.0.0.1:" + port);
        assertFalse(service.checkAIAgentAvailable());
    }

    @Test
    void configureDefaultsOnlyWhenAgentManagerIsAvailable() throws Exception {
        ServiceConfiguration cfg = new ServiceConfiguration();
        when(configService.getServiceConfiguration("tenantA")).thenReturn(cfg);
        when(clientProperties.getBaseURL()).thenReturn(startServer(503, new AtomicReference<>(), new AtomicReference<>()));
        service.configureDefaultAIAgents();
        assertNull(cfg.getJsonataAgent());
        verify(configService, never()).saveServiceConfiguration(any(), any());
        server.stop(0);

        when(clientProperties.getBaseURL()).thenReturn(startServer(200, new AtomicReference<>(), new AtomicReference<>()));
        service.configureDefaultAIAgents();
        assertEquals("dynamic-mapper-jsonata-agent", cfg.getJsonataAgent());
        assertEquals("dynamic-mapper-smart-function-agent", cfg.getSmartFunctionAgent());
        verify(configService).saveServiceConfiguration("tenantA", cfg);
    }
}
