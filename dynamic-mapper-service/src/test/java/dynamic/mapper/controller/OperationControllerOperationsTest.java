/*
 * Copyright (c) 2022-2026 Cumulocity GmbH.
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package dynamic.mapper.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.server.ResponseStatusException;

import com.cumulocity.microservice.context.ContextService;
import com.cumulocity.microservice.context.credentials.UserCredentials;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import dynamic.mapper.configuration.CodeTemplateLoader;
import dynamic.mapper.configuration.ConnectorConfigurationService;
import dynamic.mapper.configuration.ServiceConfiguration;
import dynamic.mapper.configuration.ServiceConfigurationService;
import dynamic.mapper.connector.core.registry.ConnectorRegistry;
import dynamic.mapper.core.C8YAgent;
import dynamic.mapper.core.CacheManager;
import dynamic.mapper.core.ConnectorLifecycleService;
import dynamic.mapper.core.ConnectorLifecycleService.ConnectorOperationException;
import dynamic.mapper.core.ConnectorLifecycleService.Reason;
import dynamic.mapper.core.DeviceToClientRegistry;
import dynamic.mapper.core.ExtensionManager;
import dynamic.mapper.core.GraalVMContextService;
import dynamic.mapper.core.ServiceRegistry;
import dynamic.mapper.core.facade.IdentityFacade;
import dynamic.mapper.core.facade.InventoryFacade;
import dynamic.mapper.mapping.MappingOrchestrationService;
import dynamic.mapper.mapping.MappingService;
import dynamic.mapper.mapping.deployment.DeploymentMapService;
import dynamic.mapper.mapping.status.MappingStatusService;
import dynamic.mapper.model.Direction;
import dynamic.mapper.model.Mapping;
import dynamic.mapper.model.Operation;
import dynamic.mapper.model.ServiceOperation;
import dynamic.mapper.model.status.LoggingEventType;
import dynamic.mapper.notification.NotificationSubscriber;
import dynamic.mapper.processor.flow.FlowStateStore;

/**
 * Behavior of every operation dispatched by {@link OperationController#runOperation}: parameter
 * validation (400), error mapping (400/403/404/500) and the service calls each case makes. The
 * permission table itself is pinned by {@code OperationControllerTest} and
 * {@code ControllerGuardAuditTest}.
 */
class OperationControllerOperationsTest {

    private static final String TENANT = "tenantA";

    private ConnectorRegistry connectorRegistry;
    private MappingOrchestrationService orchestration;
    private MappingService mappingService;
    private ServiceConfigurationService serviceConfigurationService;
    private CodeTemplateLoader codeTemplateLoader;
    private ConnectorLifecycleService lifecycle;
    private C8YAgent c8yAgent;
    private ServiceRegistry serviceRegistry;
    private NotificationSubscriber notificationSubscriber;
    private DeviceToClientRegistry deviceToClientRegistry;
    private CacheManager cacheManager;
    private DeploymentMapService deploymentMapService;
    private MappingStatusService mappingStatusService;
    private IdentityFacade identityFacade;
    private InventoryFacade inventoryFacade;
    private FlowStateStore flowStateStore;
    private ExtensionManager extensionManager;
    private OperationController controller;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        ContextService<UserCredentials> contextService = mock(ContextService.class);
        UserCredentials credentials = mock(UserCredentials.class);
        when(credentials.getTenant()).thenReturn(TENANT);
        when(contextService.getContext()).thenReturn(credentials);
        connectorRegistry = mock(ConnectorRegistry.class);
        orchestration = mock(MappingOrchestrationService.class);
        mappingService = mock(MappingService.class);
        serviceConfigurationService = mock(ServiceConfigurationService.class);
        codeTemplateLoader = mock(CodeTemplateLoader.class);
        lifecycle = mock(ConnectorLifecycleService.class);
        c8yAgent = mock(C8YAgent.class);
        serviceRegistry = mock(ServiceRegistry.class);
        notificationSubscriber = mock(NotificationSubscriber.class);
        deviceToClientRegistry = mock(DeviceToClientRegistry.class);
        cacheManager = mock(CacheManager.class);
        deploymentMapService = mock(DeploymentMapService.class);
        mappingStatusService = mock(MappingStatusService.class);
        identityFacade = mock(IdentityFacade.class);
        inventoryFacade = mock(InventoryFacade.class);
        flowStateStore = mock(FlowStateStore.class);
        extensionManager = mock(ExtensionManager.class);
        controller = new OperationController(connectorRegistry, mappingService, orchestration,
                mock(ConnectorConfigurationService.class), serviceConfigurationService, codeTemplateLoader,
                lifecycle, c8yAgent, contextService, serviceRegistry, notificationSubscriber,
                deviceToClientRegistry, cacheManager, deploymentMapService, mappingStatusService,
                identityFacade, inventoryFacade, flowStateStore, extensionManager, new ObjectMapper());
        grant("ROLE_DYNAMIC_MAPPER_ADMIN");
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private static void grant(String role) {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                "tester", "n/a", List.of(new SimpleGrantedAuthority(role))));
    }

    private ResponseEntity<?> run(Operation op, String... kv) {
        Map<String, String> params = new HashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            params.put(kv[i], kv[i + 1]);
        }
        return controller.runOperation(new ServiceOperation(op, params));
    }

    private ResponseStatusException runExpectingError(Operation op, String... kv) {
        return assertThrows(ResponseStatusException.class, () -> run(op, kv));
    }

    private void assertCreated(ResponseEntity<?> res) {
        assertEquals(HttpStatus.CREATED, res.getStatusCode());
    }

    @Test
    void reloadMappingsDelegatesToOrchestration() throws Exception {
        assertCreated(run(Operation.RELOAD_MAPPINGS));
        verify(orchestration).reloadMappings(TENANT);
    }

    @Test
    void connectAndDisconnectRequireConnectorIdentifier() {
        assertEquals(400, runExpectingError(Operation.CONNECT).getStatusCode().value());
        assertEquals(400, runExpectingError(Operation.CONNECT, "connectorIdentifier", " ").getStatusCode().value());
        assertEquals(400, runExpectingError(Operation.DISCONNECT).getStatusCode().value());
        verify(lifecycle, never()).connect(anyString(), anyString());
        verify(lifecycle, never()).disconnect(anyString(), anyString());
    }

    @Test
    void connectAndDisconnectUseCallersTenant() {
        assertCreated(run(Operation.CONNECT, "connectorIdentifier", "c1"));
        assertCreated(run(Operation.DISCONNECT, "connectorIdentifier", "c2"));
        verify(lifecycle).connect(TENANT, "c1");
        verify(lifecycle).disconnect(TENANT, "c2");
    }

    @Test
    void connectMapsLifecycleReasonToHttpStatus() {
        doThrow(new ConnectorOperationException(Reason.NOT_FOUND, "no c1")).when(lifecycle).connect(TENANT, "c1");
        doThrow(new ConnectorOperationException(Reason.NOT_ALLOWED, "disabled")).when(lifecycle).connect(TENANT, "c2");
        doThrow(new ConnectorOperationException(Reason.FAILED, "broker down")).when(lifecycle).disconnect(TENANT, "c3");

        ResponseStatusException notFound = runExpectingError(Operation.CONNECT, "connectorIdentifier", "c1");
        ResponseStatusException notAllowed = runExpectingError(Operation.CONNECT, "connectorIdentifier", "c2");
        ResponseStatusException failed = runExpectingError(Operation.DISCONNECT, "connectorIdentifier", "c3");

        assertEquals(404, notFound.getStatusCode().value());
        assertEquals("no c1", notFound.getReason());
        assertEquals(400, notAllowed.getStatusCode().value());
        assertEquals(500, failed.getStatusCode().value());
    }

    @Test
    void refreshAndResetStatusMapping() {
        assertCreated(run(Operation.REFRESH_STATUS_MAPPING));
        verify(mappingService).sendMappingStatus(TENANT);
        verify(mappingStatusService, never()).initializeTenant(anyString(), anyBoolean());

        assertCreated(run(Operation.RESET_STATISTICS_MAPPING));
        verify(mappingStatusService).initializeTenant(TENANT, true);
        verify(mappingService, Mockito.times(2)).sendMappingStatus(TENANT);
    }

    @Test
    void resetDeploymentMapResetsReconcilesAllConnectorsAndLogsEvent() throws Exception {
        assertCreated(run(Operation.RESET_DEPLOYMENT_MAP));

        verify(deploymentMapService).initializeTenant(TENANT, true);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Predicate<String>> affected = ArgumentCaptor
                .forClass(Predicate.class);
        verify(orchestration).reconcileConnectors(eq(TENANT), affected.capture());
        assertTrue(affected.getValue().test("any-connector"));
        verify(c8yAgent).createLoggingEvent(anyString(), eq(LoggingEventType.MAPPING_CHANGED_EVENT_TYPE), any(),
                eq(TENANT), any());
    }

    @Test
    void reloadExtensionsAndRefreshNotificationsAreTenantScoped() {
        assertCreated(run(Operation.RELOAD_EXTENSIONS));
        assertCreated(run(Operation.REFRESH_NOTIFICATIONS_SUBSCRIPTIONS));
        verify(extensionManager).reloadExtensions(TENANT);
        verify(notificationSubscriber).notificationSubscriberReconnect(TENANT);
    }

    @Test
    void rotateGraalVmEngineRotatesCallersTenant() {
        GraalVMContextService graal = mock(GraalVMContextService.class);
        when(serviceRegistry.getGraalVMContextService()).thenReturn(graal);

        assertCreated(run(Operation.ROTATE_GRAALVM_ENGINE));

        verify(graal).rotateEngine(TENANT);
    }

    @Test
    void clearCacheDeviceToClientClearsOnlyCallersTenant() {
        assertCreated(run(Operation.CLEAR_CACHE_DEVICE_TO_CLIENT));
        verify(deviceToClientRegistry).clearCacheDeviceToClient(TENANT);
    }

    @Test
    void activateMappingValidatesIdAndActive() {
        assertEquals(400, runExpectingError(Operation.ACTIVATE_MAPPING, "active", "true").getStatusCode().value());
        ResponseStatusException e = runExpectingError(Operation.ACTIVATE_MAPPING, "id", "m1");
        assertEquals(400, e.getStatusCode().value());
        assertEquals("Parameter 'active' is required", e.getReason());
    }

    @Test
    void activateMappingReturns400WithFailedConnectorsWhenActivationPartlyFails() throws Exception {
        Mapping mapping = new Mapping();
        when(mappingService.setActivationMapping(TENANT, "m1", true, null)).thenReturn(mapping);
        when(orchestration.applyActivation(TENANT, mapping)).thenReturn(Map.of("c1", "subscribe failed"));

        ResponseEntity<?> res = run(Operation.ACTIVATE_MAPPING, "id", "m1", "active", "true");

        assertEquals(HttpStatus.BAD_REQUEST, res.getStatusCode());
        assertEquals(Map.of("c1", "subscribe failed"), res.getBody());
    }

    @Test
    void activateMappingSucceedsAndTrimsVersion() throws Exception {
        Mapping mapping = new Mapping();
        when(mappingService.setActivationMapping(TENANT, "m1", false, "2")).thenReturn(mapping);
        when(orchestration.applyActivation(TENANT, mapping)).thenReturn(Map.of());

        assertCreated(run(Operation.ACTIVATE_MAPPING, "id", "m1", "active", "false", "version", " 2 "));

        verify(orchestration).applyActivation(TENANT, mapping);
    }

    @Test
    void applyMappingFilterRequiresIdAndPassesFilter() throws Exception {
        assertEquals(400, runExpectingError(Operation.APPLY_MAPPING_FILTER, "filterMapping", "x").getStatusCode().value());
        assertCreated(run(Operation.APPLY_MAPPING_FILTER, "id", "m1", "filterMapping", "a = 1"));
        verify(mappingService).setFilterMapping(TENANT, "m1", "a = 1");
    }

    @Test
    void updateCodeRequiresIdAndPassesCode() throws Exception {
        assertEquals(400, runExpectingError(Operation.UPDATE_CODE, "code", "x").getStatusCode().value());
        assertCreated(run(Operation.UPDATE_CODE, "id", "m1", "code", "return 1;"));
        verify(mappingService).setCodeMapping(TENANT, "m1", "return 1;");
    }

    @Test
    void debugMappingValidatesParametersAndParsesBoolean() throws Exception {
        assertEquals(400, runExpectingError(Operation.DEBUG_MAPPING, "debug", "true").getStatusCode().value());
        assertEquals(400, runExpectingError(Operation.DEBUG_MAPPING, "id", "m1").getStatusCode().value());

        assertCreated(run(Operation.DEBUG_MAPPING, "id", "m1", "debug", "true"));
        assertCreated(run(Operation.DEBUG_MAPPING, "id", "m2", "debug", "nonsense"));

        verify(mappingService).setDebugMapping(TENANT, "m1", true);
        verify(mappingService).setDebugMapping(TENANT, "m2", false);
    }

    @Test
    void unexpectedFailureBecomes500WithMessage() throws Exception {
        doThrow(new IllegalStateException("db gone")).when(mappingService).setCodeMapping(TENANT, "m1", "c");

        ResponseStatusException e = runExpectingError(Operation.UPDATE_CODE, "id", "m1", "code", "c");

        assertEquals(500, e.getStatusCode().value());
        assertEquals("db gone", e.getReason());
    }

    @Test
    void illegalArgumentBecomes400() throws Exception {
        doThrow(new IllegalArgumentException("bad id")).when(mappingService).setCodeMapping(TENANT, "m1", "c");

        ResponseStatusException e = runExpectingError(Operation.UPDATE_CODE, "id", "m1", "code", "c");

        assertEquals(400, e.getStatusCode().value());
        assertEquals("bad id", e.getReason());
    }

    @Test
    void clearCacheClearsTheNamedCacheWithConfiguredSize() {
        ServiceConfiguration config = mock(ServiceConfiguration.class);
        when(config.getInboundExternalIdCacheSize()).thenReturn(11);
        when(config.getOutboundExternalIdCacheSize()).thenReturn(22);
        when(config.getInventoryCacheSize()).thenReturn(33);
        when(serviceConfigurationService.getServiceConfiguration(TENANT)).thenReturn(config);

        assertCreated(run(Operation.CLEAR_CACHE, "cacheId", "INBOUND_ID_CACHE"));
        assertCreated(run(Operation.CLEAR_CACHE, "cacheId", "OUTBOUND_ID_CACHE"));
        assertCreated(run(Operation.CLEAR_CACHE, "cacheId", "INVENTORY_CACHE"));
        assertCreated(run(Operation.CLEAR_CACHE, "cacheId", "MOCK_IDENTITY_CACHE"));
        assertCreated(run(Operation.CLEAR_CACHE, "cacheId", "MOCK_INVENTORY_CACHE"));
        assertCreated(run(Operation.CLEAR_CACHE, "cacheId", "FLOW_STATE_CACHE"));

        verify(cacheManager).clearInboundExternalIdCache(TENANT, false, 11);
        verify(cacheManager).clearOutboundExternalIdCache(TENANT, false, 22);
        verify(cacheManager).clearInventoryCache(TENANT, false, 33);
        verify(identityFacade).clearMockIdentityCache();
        verify(inventoryFacade).clearInventoryCache();
        verify(flowStateStore).removeTenant(TENANT);
    }

    @Test
    void clearCacheWithUnknownIdIs400AndClearsNothing() {
        ResponseStatusException e = runExpectingError(Operation.CLEAR_CACHE, "cacheId", "NOPE");

        assertEquals(400, e.getStatusCode().value());
        assertTrue(e.getReason().contains("NOPE"));
        verify(flowStateStore, never()).removeTenant(anyString());
        verify(identityFacade, never()).clearMockIdentityCache();
    }

    @Test
    void addSampleMappingsRequiresDirection() {
        ResponseStatusException e = runExpectingError(Operation.ADD_SAMPLE_MAPPINGS);
        assertEquals("Parameter 'direction' is required", e.getReason());
        assertEquals(400, runExpectingError(Operation.ADD_SAMPLE_MAPPINGS, "direction", "").getStatusCode().value());
    }

    @Test
    void addSampleMappingsRejectsUnknownDirectionAs400() {
        ResponseStatusException e = runExpectingError(Operation.ADD_SAMPLE_MAPPINGS, "direction", "SIDEWAYS");
        assertEquals(400, e.getStatusCode().value());
    }

    @Test
    void addSampleMappingsUsesInboundOrOutboundSampleFile() {
        when(serviceConfigurationService.getSampleMappingsInbound_01())
                .thenReturn("[{\"id\":\"in1\",\"name\":\"inbound sample\"}]");
        when(serviceConfigurationService.getSampleMappingsOutbound_01())
                .thenReturn("[{\"id\":\"out1\",\"name\":\"outbound sample\"},{\"id\":\"out2\",\"name\":\"o2\"}]");

        assertCreated(run(Operation.ADD_SAMPLE_MAPPINGS, "direction", "INBOUND"));
        assertCreated(run(Operation.ADD_SAMPLE_MAPPINGS, "direction", "OUTBOUND"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Mapping>> in = ArgumentCaptor.forClass(List.class);
        verify(mappingService).addSampleMappings(eq(TENANT), eq(Direction.INBOUND), in.capture());
        assertEquals(1, in.getValue().size());
        assertEquals("in1", in.getValue().get(0).getId());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Mapping>> out = ArgumentCaptor.forClass(List.class);
        verify(mappingService).addSampleMappings(eq(TENANT), eq(Direction.OUTBOUND), out.capture());
        assertEquals(2, out.getValue().size());
        assertEquals("out2", out.getValue().get(1).getId());
    }

    @Test
    void addSampleMappingsWithInvalidJsonIs500() {
        when(serviceConfigurationService.getSampleMappingsInbound_01()).thenReturn("not json");

        assertEquals(500, runExpectingError(Operation.ADD_SAMPLE_MAPPINGS, "direction", "INBOUND")
                .getStatusCode().value());
    }

    @Test
    void initCodeTemplatesOverridesSystemTemplatesPersistsAndLogs() throws Exception {
        ServiceConfiguration config = mock(ServiceConfiguration.class);
        when(serviceConfigurationService.getServiceConfiguration(TENANT)).thenReturn(config);

        assertCreated(run(Operation.INIT_CODE_TEMPLATES));

        verify(codeTemplateLoader).initCodeTemplates(config, true);
        verify(serviceConfigurationService).saveServiceConfiguration(TENANT, config);
        verify(serviceRegistry).addServiceConfiguration(TENANT, config);
        verify(c8yAgent).createLoggingEvent(anyString(), eq(LoggingEventType.CODE_TEMPLATE_INIT_EVENT_TYPE), any(),
                eq(TENANT), any());
    }

    @Test
    void initCodeTemplatesSaveFailureIs500AndNothingIsRegistered() throws Exception {
        ServiceConfiguration config = mock(ServiceConfiguration.class);
        when(serviceConfigurationService.getServiceConfiguration(TENANT)).thenReturn(config);
        doThrow(new JsonProcessingException("cannot serialize") {
        }).when(serviceConfigurationService).saveServiceConfiguration(TENANT, config);

        ResponseStatusException e = runExpectingError(Operation.INIT_CODE_TEMPLATES);

        assertEquals(500, e.getStatusCode().value());
        verify(serviceRegistry, never()).addServiceConfiguration(anyString(), any());
        verify(c8yAgent, never()).createLoggingEvent(anyString(), any(), any(), anyString(), any());
    }

    @Test
    void createOnlyUserCannotRunAdminOperationsAndNothingHappens() {
        SecurityContextHolder.clearContext();
        grant("ROLE_DYNAMIC_MAPPER_CREATE");

        ResponseStatusException e = runExpectingError(Operation.CLEAR_CACHE, "cacheId", "INBOUND_ID_CACHE");

        assertEquals(403, e.getStatusCode().value());
        verify(cacheManager, never()).clearInboundExternalIdCache(anyString(), anyBoolean(), anyInt());
    }

    @Test
    void userWithoutAnyRoleIsRefusedEvenForCreateOperations() {
        SecurityContextHolder.clearContext();

        ResponseStatusException e = runExpectingError(Operation.RELOAD_MAPPINGS);

        assertEquals(403, e.getStatusCode().value());
        assertSame(HttpStatus.FORBIDDEN, HttpStatus.valueOf(e.getStatusCode().value()));
    }
}
