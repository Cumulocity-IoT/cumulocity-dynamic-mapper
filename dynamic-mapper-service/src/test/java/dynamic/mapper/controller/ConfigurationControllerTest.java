/*
 * Copyright (c) 2022-2026 Cumulocity GmbH.
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package dynamic.mapper.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Arrays;

import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;

import com.cumulocity.microservice.context.ContextService;
import com.cumulocity.microservice.context.credentials.UserCredentials;
import com.fasterxml.jackson.databind.ObjectMapper;

import dynamic.mapper.configuration.CodeTemplate;
import dynamic.mapper.configuration.CodeTemplateService;
import dynamic.mapper.configuration.CodeTemplateService.CodeTemplateException;
import dynamic.mapper.configuration.ConnectorConfiguration;
import dynamic.mapper.configuration.ConnectorConfigurationService;
import dynamic.mapper.configuration.ServiceConfiguration;
import dynamic.mapper.configuration.ServiceConfigurationService;
import dynamic.mapper.connector.core.ConnectorSpecification;
import dynamic.mapper.connector.core.client.ConnectionTestResult;
import dynamic.mapper.connector.core.client.ConnectorType;
import dynamic.mapper.connector.core.registry.ConnectorRegistry;
import dynamic.mapper.core.ConnectorLifecycleService;
import dynamic.mapper.core.ConnectorLifecycleService.ConnectorOperationException;
import dynamic.mapper.core.ConnectorLifecycleService.Reason;
import dynamic.mapper.core.ServiceRegistry;
import dynamic.mapper.mapping.MappingService;
import dynamic.mapper.model.Feature;

/**
 * Connector, service-configuration, feature and error-mapping behavior of
 * {@link ConfigurationController}. The code-template happy paths are in
 * {@code ConfigurationControllerCodeTemplateTest}.
 */
class ConfigurationControllerTest {

    private static final String TENANT = "tenantA";

    private ConnectorRegistry connectorRegistry;
    private ConnectorConfigurationService connectorConfigurationService;
    private ServiceConfigurationService serviceConfigurationService;
    private CodeTemplateService codeTemplateService;
    private ConnectorLifecycleService lifecycle;
    private ServiceRegistry serviceRegistry;
    private ConfigurationController controller;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        ContextService<UserCredentials> contextService = mock(ContextService.class);
        UserCredentials credentials = mock(UserCredentials.class);
        when(credentials.getTenant()).thenReturn(TENANT);
        when(contextService.getContext()).thenReturn(credentials);
        connectorRegistry = mock(ConnectorRegistry.class);
        connectorConfigurationService = mock(ConnectorConfigurationService.class);
        serviceConfigurationService = mock(ServiceConfigurationService.class);
        codeTemplateService = mock(CodeTemplateService.class);
        lifecycle = mock(ConnectorLifecycleService.class);
        serviceRegistry = mock(ServiceRegistry.class);
        controller = new ConfigurationController(connectorRegistry, mock(MappingService.class),
                connectorConfigurationService, serviceConfigurationService, codeTemplateService, lifecycle,
                contextService, serviceRegistry, new ObjectMapper());
        ReflectionTestUtils.setField(controller, "externalExtensionsEnabled", true);
        ReflectionTestUtils.setField(controller, "applicationVersion", "9.9.9");
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private static void grant(String... roles) {
        List<SimpleGrantedAuthority> authorities = Arrays.stream(roles)
                .map(SimpleGrantedAuthority::new).toList();
        SecurityContextHolder.getContext()
                .setAuthentication(new UsernamePasswordAuthenticationToken("u", "n/a", authorities));
    }

    private static ConnectorConfiguration connector(String id, String name, String password) {
        ConnectorConfiguration c = new ConnectorConfiguration();
        c.setIdentifier(id);
        c.setName(name);
        c.setConnectorType(ConnectorType.MQTT);
        Map<String, Object> props = new HashMap<>();
        props.put("host", "broker");
        props.put("password", password);
        c.setProperties(props);
        return c;
    }

    private ConnectorSpecification passwordIsSensitive() {
        ConnectorSpecification spec = mock(ConnectorSpecification.class);
        when(spec.isPropertySensitive("password")).thenReturn(true);
        when(spec.isPropertySensitive("host")).thenReturn(false);
        return spec;
    }

    // ---- features -------------------------------------------------------------------------

    @Test
    void featuresCombineConfigurationRolesAndBuildInfo() {
        ServiceConfiguration config = new ServiceConfiguration();
        config.setOutboundMappingEnabled(false);
        config.setDeviceIsolationMQTTServiceEnabled(true);
        config.setSuppressDeprecationWarning(true);
        config.setAcceptedDeprecationNotice("1.2");
        when(serviceConfigurationService.getServiceConfiguration(TENANT)).thenReturn(config);
        when(serviceRegistry.isPulsarAvailable(TENANT)).thenReturn(true);
        grant("ROLE_DYNAMIC_MAPPER_CREATE");

        Feature f = controller.getFeatures().getBody();

        assertFalse(f.getOutputMappingEnabled());
        assertTrue(f.getExternalExtensionsEnabled());
        assertTrue(f.getUserHasMappingCreateRole());
        assertFalse(f.getUserHasMappingAdminRole());
        assertTrue(f.getPulsarAvailable());
        assertTrue(f.getDeviceIsolationMQTTServiceEnabled());
        assertTrue(f.getSuppressDeprecationWarning());
        assertEquals("1.2", f.getAcceptedDeprecationNotice());
        assertEquals("9.9.9", f.getBackendVersion());
    }

    @Test
    void featuresForAdminImplyCreateAndAnonymousHasNeither() {
        when(serviceConfigurationService.getServiceConfiguration(TENANT)).thenReturn(new ServiceConfiguration());
        grant("ROLE_DYNAMIC_MAPPER_ADMIN");
        Feature admin = controller.getFeatures().getBody();
        assertTrue(admin.getUserHasMappingAdminRole());
        assertTrue(admin.getUserHasMappingCreateRole());

        SecurityContextHolder.clearContext();
        Feature anonymous = controller.getFeatures().getBody();
        assertFalse(anonymous.getUserHasMappingAdminRole());
        assertFalse(anonymous.getUserHasMappingCreateRole());
    }

    // ---- specifications --------------------------------------------------------------------

    @Test
    void connectorSpecificationsListsEverySpecification() {
        ConnectorSpecification mqtt = mock(ConnectorSpecification.class);
        ConnectorSpecification kafka = mock(ConnectorSpecification.class);
        Map<ConnectorType, ConnectorSpecification> specs = new EnumMap<>(ConnectorType.class);
        specs.put(ConnectorType.MQTT, mqtt);
        specs.put(ConnectorType.KAFKA, kafka);
        when(connectorRegistry.getConnectorSpecifications()).thenReturn(specs);

        List<ConnectorSpecification> body = controller.getConnectorSpecifications().getBody();

        assertEquals(List.of(mqtt, kafka), body);
    }

    // ---- connector instances ----------------------------------------------------------------

    @Test
    void createConnectorReturns201AndDelegates() {
        ConnectorConfiguration c = connector("c1", "n", "pw");

        ResponseEntity<HttpStatus> res = controller.createConnectorConfiguration(c);

        assertEquals(HttpStatus.CREATED, res.getStatusCode());
        verify(lifecycle).createConnectorConfiguration(TENANT, c);
    }

    @Test
    void createConnectorMapsLifecycleReasons() {
        ConnectorConfiguration c = connector("c1", "n", "pw");
        doThrow(new ConnectorOperationException(Reason.NOT_ALLOWED, "http not creatable"))
                .when(lifecycle).createConnectorConfiguration(TENANT, c);

        ResponseStatusException e = assertThrows(ResponseStatusException.class,
                () -> controller.createConnectorConfiguration(c));

        assertEquals(400, e.getStatusCode().value());
        assertEquals("http not creatable", e.getReason());
    }

    @Test
    void listedConnectorsHaveSecretsMaskedAndStoredConfigIsUntouched() {
        ConnectorConfiguration stored = connector("c1", "Prod", "s3cret");
        when(connectorConfigurationService.getConnectorConfigurations(TENANT)).thenReturn(List.of(stored));
        ConnectorSpecification spec = passwordIsSensitive();
        when(connectorRegistry.getConnectorSpecification(ConnectorType.MQTT)).thenReturn(spec);

        List<ConnectorConfiguration> body = controller.getConnectionConfigurations(null).getBody();

        assertEquals(1, body.size());
        assertEquals("****", body.get(0).getProperties().get("password"));
        assertEquals("broker", body.get(0).getProperties().get("host"));
        assertEquals("s3cret", stored.getProperties().get("password"));
    }

    @Test
    void listedConnectorsCanBeFilteredByWildcardName() {
        when(connectorConfigurationService.getConnectorConfigurations(TENANT)).thenReturn(List.of(
                connector("1", "mqtt-prod", "x"), connector("2", "mqtt-test", "x"), connector("3", "kafka-prod", "x")));
        ConnectorSpecification spec = passwordIsSensitive();
        when(connectorRegistry.getConnectorSpecification(ConnectorType.MQTT)).thenReturn(spec);

        List<String> mqtt = controller.getConnectionConfigurations("mqtt*").getBody().stream()
                .map(ConnectorConfiguration::getIdentifier).toList();
        List<String> exact = controller.getConnectionConfigurations("kafka-prod").getBody().stream()
                .map(ConnectorConfiguration::getIdentifier).toList();
        List<String> none = controller.getConnectionConfigurations("mqtt").getBody().stream()
                .map(ConnectorConfiguration::getIdentifier).toList();

        assertEquals(List.of("1", "2"), mqtt);
        assertEquals(List.of("3"), exact);
        assertEquals(List.of(), none);
    }

    @Test
    void listConnectorsFailureIs500() {
        when(connectorConfigurationService.getConnectorConfigurations(TENANT))
                .thenThrow(new IllegalStateException("inventory down"));

        ResponseStatusException e = assertThrows(ResponseStatusException.class,
                () -> controller.getConnectionConfigurations(null));

        assertEquals(500, e.getStatusCode().value());
        assertEquals("inventory down", e.getReason());
    }

    @Test
    void getSingleConnectorMasksSecretsAndPicksTheRightOne() {
        when(connectorConfigurationService.getConnectorConfigurations(TENANT)).thenReturn(List.of(
                connector("c1", "one", "p1"), connector("c2", "two", "p2")));
        ConnectorSpecification spec = passwordIsSensitive();
        when(connectorRegistry.getConnectorSpecification(ConnectorType.MQTT)).thenReturn(spec);

        ConnectorConfiguration body = controller.getConnectionConfiguration("c2").getBody();

        assertEquals("two", body.getName());
        assertEquals("****", body.getProperties().get("password"));
    }

    @Test
    void getSingleConnectorUnknownIs404() {
        when(connectorConfigurationService.getConnectorConfigurations(TENANT)).thenReturn(List.of());

        ResponseStatusException e = assertThrows(ResponseStatusException.class,
                () -> controller.getConnectionConfiguration("nope"));

        assertEquals(404, e.getStatusCode().value());
    }

    @Test
    void getSingleConnectorUnexpectedFailureIs500() {
        when(connectorConfigurationService.getConnectorConfigurations(TENANT))
                .thenThrow(new IllegalStateException("x"));

        assertEquals(500, assertThrows(ResponseStatusException.class,
                () -> controller.getConnectionConfiguration("c1")).getStatusCode().value());
    }

    @Test
    void deleteConnectorReturnsIdentifier() {
        ResponseEntity<String> res = controller.deleteConnectionConfiguration("c1");

        assertEquals(HttpStatus.OK, res.getStatusCode());
        assertEquals("c1", res.getBody());
        verify(lifecycle).deleteConnector(TENANT, "c1");
    }

    @Test
    void deleteConnectorRefusalsAreReturnedAsBodyButFailuresAreThrown() {
        doThrow(new ConnectorOperationException(Reason.NOT_ALLOWED, "still enabled"))
                .when(lifecycle).deleteConnector(TENANT, "c1");
        doThrow(new ConnectorOperationException(Reason.NOT_FOUND, "no c2"))
                .when(lifecycle).deleteConnector(TENANT, "c2");
        doThrow(new ConnectorOperationException(Reason.FAILED, "inventory error"))
                .when(lifecycle).deleteConnector(TENANT, "c3");

        ResponseEntity<String> notAllowed = controller.deleteConnectionConfiguration("c1");
        ResponseEntity<String> notFound = controller.deleteConnectionConfiguration("c2");
        ResponseStatusException failed = assertThrows(ResponseStatusException.class,
                () -> controller.deleteConnectionConfiguration("c3"));

        assertEquals(HttpStatus.BAD_REQUEST, notAllowed.getStatusCode());
        assertEquals("still enabled", notAllowed.getBody());
        assertEquals(HttpStatus.NOT_FOUND, notFound.getStatusCode());
        assertEquals("no c2", notFound.getBody());
        assertEquals(500, failed.getStatusCode().value());
    }

    @Test
    void testConnectionReturnsLifecycleResultAndMapsErrors() {
        ConnectorConfiguration c = connector("c1", "n", "pw");
        ConnectionTestResult ok = ConnectionTestResult.ok("connected", 200);
        when(lifecycle.testConnection(TENANT, c)).thenReturn(ok);
        assertSame(ok, controller.testConnectionConfiguration(c).getBody());

        ConnectorConfiguration other = connector("c2", "n", "pw");
        when(lifecycle.testConnection(TENANT, other))
                .thenThrow(new ConnectorOperationException(Reason.NOT_FOUND, "no stored"));
        assertEquals(404, assertThrows(ResponseStatusException.class,
                () -> controller.testConnectionConfiguration(other)).getStatusCode().value());
    }

    @Test
    void updateConnectorReturns201WithUpdatedConfigAndMapsErrors() {
        ConnectorConfiguration in = connector("c1", "n", "****");
        ConnectorConfiguration out = connector("c1", "n", "stored");
        when(lifecycle.updateConnectorConfiguration(TENANT, "c1", in)).thenReturn(out);

        ResponseEntity<ConnectorConfiguration> res = controller.updateConnectionConfiguration("c1", in);

        assertEquals(HttpStatus.CREATED, res.getStatusCode());
        assertSame(out, res.getBody());

        when(lifecycle.updateConnectorConfiguration(TENANT, "c9", in))
                .thenThrow(new ConnectorOperationException(Reason.FAILED, "save failed"));
        assertEquals(500, assertThrows(ResponseStatusException.class,
                () -> controller.updateConnectionConfiguration("c9", in)).getStatusCode().value());
    }

    // ---- service configuration --------------------------------------------------------------

    @Test
    void getServiceConfigurationReturnsOwnTenantConfig() {
        ServiceConfiguration config = new ServiceConfiguration();
        when(serviceConfigurationService.getServiceConfiguration(TENANT)).thenReturn(config);

        assertSame(config, controller.getServiceConfiguration().getBody());
        verify(serviceConfigurationService, never()).getServiceConfiguration("tenantB");
    }

    @Test
    void getServiceConfigurationMissingIsReportedAs404() {
        when(serviceConfigurationService.getServiceConfiguration(TENANT)).thenReturn(null);

        ResponseStatusException e = assertThrows(ResponseStatusException.class,
                () -> controller.getServiceConfiguration());

        assertEquals(404, e.getStatusCode().value());
        assertTrue(e.getReason().contains("Service connection not available"));
    }

    @Test
    void getServiceConfigurationFailureIsStillReportedAs500() {
        when(serviceConfigurationService.getServiceConfiguration(TENANT)).thenThrow(new IllegalStateException("store down"));

        ResponseStatusException e = assertThrows(ResponseStatusException.class,
                () -> controller.getServiceConfiguration());

        assertEquals(500, e.getStatusCode().value());
        assertTrue(e.getReason().contains("store down"));
    }

    @Test
    void updateServiceConfigurationPassesPartialUpdatesAndMapsErrors() {
        Map<String, Object> updates = Map.of("logPayload", true);

        ResponseEntity<HttpStatus> res = controller.updateServiceConfiguration(updates);

        assertEquals(HttpStatus.CREATED, res.getStatusCode());
        verify(lifecycle).updateServiceConfiguration(TENANT, updates);

        Map<String, Object> bad = Map.of("x", 1);
        doThrow(new ConnectorOperationException(Reason.NOT_ALLOWED, "unknown field"))
                .when(lifecycle).updateServiceConfiguration(TENANT, bad);
        assertEquals(400, assertThrows(ResponseStatusException.class,
                () -> controller.updateServiceConfiguration(bad)).getStatusCode().value());
    }

    // ---- code templates: error mapping ------------------------------------------------------

    @Test
    void codeTemplateReasonsMapToStatusCodes() {
        CodeTemplate t = new CodeTemplate();
        CodeTemplateException notAllowed = new CodeTemplateException(CodeTemplateService.Reason.NOT_ALLOWED, "ro");
        CodeTemplateException mismatch = new CodeTemplateException(CodeTemplateService.Reason.ID_MISMATCH, "id");
        CodeTemplateException exists = new CodeTemplateException(CodeTemplateService.Reason.ALREADY_EXISTS, "dup");
        CodeTemplateException failed = new CodeTemplateException(CodeTemplateService.Reason.FAILED, "io");
        doThrow(notAllowed).when(codeTemplateService).update(TENANT, "a", t);
        doThrow(mismatch).when(codeTemplateService).update(TENANT, "b", t);
        doThrow(exists).when(codeTemplateService).create(TENANT, t);
        doThrow(failed).when(codeTemplateService).update(TENANT, "c", t);

        assertEquals(406, assertThrows(ResponseStatusException.class,
                () -> controller.updateCodeTemplate("a", t)).getStatusCode().value());
        assertEquals(400, assertThrows(ResponseStatusException.class,
                () -> controller.updateCodeTemplate("b", t)).getStatusCode().value());
        assertEquals(409, assertThrows(ResponseStatusException.class,
                () -> controller.createCodeTemplate(t)).getStatusCode().value());
        assertEquals(500, assertThrows(ResponseStatusException.class,
                () -> controller.updateCodeTemplate("c", t)).getStatusCode().value());
    }

    @Test
    void getAllCodeTemplatesMapsFailure() {
        when(codeTemplateService.getAll(TENANT))
                .thenThrow(new CodeTemplateException(CodeTemplateService.Reason.FAILED, "x"));

        assertEquals(500, assertThrows(ResponseStatusException.class,
                () -> controller.getCodeTemplates()).getStatusCode().value());
    }

    @Test
    void missingCodeTemplateOnGetAndDeleteIsAnEmpty404() {
        when(codeTemplateService.get(TENANT, "x"))
                .thenThrow(new CodeTemplateException(CodeTemplateService.Reason.NOT_FOUND, "x"));
        when(codeTemplateService.delete(TENANT, "x"))
                .thenThrow(new CodeTemplateException(CodeTemplateService.Reason.NOT_FOUND, "x"));

        ResponseEntity<CodeTemplate> get = controller.getCodeTemplate("x");
        ResponseEntity<CodeTemplate> delete = controller.deleteCodeTemplate("x");

        assertEquals(HttpStatus.NOT_FOUND, get.getStatusCode());
        assertNull(get.getBody());
        assertEquals(HttpStatus.NOT_FOUND, delete.getStatusCode());
        assertNull(delete.getBody());
    }

    @Test
    void codeTemplateGetOtherFailuresAreThrown() {
        when(codeTemplateService.get(TENANT, "x"))
                .thenThrow(new CodeTemplateException(CodeTemplateService.Reason.NOT_ALLOWED, "no"));

        assertEquals(406, assertThrows(ResponseStatusException.class,
                () -> controller.getCodeTemplate("x")).getStatusCode().value());
    }

    @Test
    void getCodeTemplatesReturnsAll() {
        Map<String, CodeTemplate> all = Map.of("a", new CodeTemplate());
        when(codeTemplateService.getAll(TENANT)).thenReturn(all);

        assertSame(all, controller.getCodeTemplates().getBody());
    }

    // ---- test-only deprecation notice -------------------------------------------------------

    @Test
    void setAcceptedDeprecationNoticeStoresAndRegistersConfiguration() throws Exception {
        ServiceConfiguration config = new ServiceConfiguration();
        when(serviceConfigurationService.getServiceConfiguration(TENANT)).thenReturn(config);

        ResponseEntity<String> res = controller.setAcceptedDeprecationNotice("3.4");

        assertEquals("acceptedDeprecationNotice set to: 3.4", res.getBody());
        assertEquals("3.4", config.getAcceptedDeprecationNotice());
        verify(serviceConfigurationService).saveServiceConfiguration(TENANT, config);
        verify(serviceRegistry).addServiceConfiguration(TENANT, config);
    }

    @Test
    void setAcceptedDeprecationNoticeSaveFailureIs500AndNotRegistered() throws Exception {
        ServiceConfiguration config = new ServiceConfiguration();
        when(serviceConfigurationService.getServiceConfiguration(TENANT)).thenReturn(config);
        doThrow(new IllegalStateException("tenant option write failed"))
                .when(serviceConfigurationService).saveServiceConfiguration(anyString(), any());

        ResponseStatusException e = assertThrows(ResponseStatusException.class,
                () -> controller.setAcceptedDeprecationNotice("3.4"));

        assertEquals(500, e.getStatusCode().value());
        verify(serviceRegistry, never()).addServiceConfiguration(anyString(), any());
    }
}
