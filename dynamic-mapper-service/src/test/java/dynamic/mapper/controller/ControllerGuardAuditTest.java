/*
 * Copyright (c) 2022-2026 Cumulocity GmbH.
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package dynamic.mapper.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.security.access.expression.ExpressionUtils;
import org.springframework.security.access.expression.method.DefaultMethodSecurityExpressionHandler;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.util.SimpleMethodInvocation;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

/**
 * Audits the authorization of every REST endpoint.
 *
 * <p>Controller unit tests instantiate controllers directly, so {@code @PreAuthorize} never runs
 * there, and a handler without a guard is invisible to them. This test closes that gap without
 * starting the application:
 * <ol>
 * <li>It discovers every {@code @RestController} and every handler method, however the mapping is
 * written ({@code @GetMapping}, {@code @PostMapping}, ... <em>and</em>
 * {@code @RequestMapping(method = ...)}; an audit that greps only the first form is how an
 * unguarded {@code POST /test/mapping} once went unnoticed).</li>
 * <li>It evaluates each handler's real {@code @PreAuthorize} expression with Spring Security's own
 * SpEL handler against each role the service defines, and compares who is allowed with a reviewed
 * snapshot ({@value #GOLDEN}).</li>
 * </ol>
 *
 * <p>Any change to who can call an endpoint therefore shows up as a diff of the snapshot. To accept
 * an intended change, regenerate it with {@code mvn test -Dtest=ControllerGuardAuditTest
 * -Dupdate.golden=true} and review the diff.
 */
class ControllerGuardAuditTest {

    private static final String GOLDEN = "src/test/resources/security/controller-guards.golden.txt";

    private static final String ADMIN = "ROLE_DYNAMIC_MAPPER_ADMIN";
    private static final String CREATE = "ROLE_DYNAMIC_MAPPER_CREATE";
    private static final String HTTP_CONNECTOR_CREATE = "ROLE_DYNAMIC_MAPPER_HTTP_CONNECTOR_CREATE";

    /** Role columns of the snapshot. "NONE" is an authenticated user holding no mapper role. */
    private static final Map<String, Set<String>> PRINCIPALS = new LinkedHashMap<>();
    static {
        PRINCIPALS.put("ADMIN", Set.of(ADMIN));
        PRINCIPALS.put("CREATE", Set.of(CREATE));
        PRINCIPALS.put("HTTP_CONNECTOR_CREATE", Set.of(HTTP_CONNECTOR_CREATE));
        PRINCIPALS.put("NONE", Set.of());
    }

    /**
     * Handlers that are deliberately not guarded by {@code @PreAuthorize}. Adding to this list is a
     * security decision: say why next to the entry.
     */
    private static final String STATIC = "static agent definition served to the platform's agent runtime, no tenant data";
    private static final String TABLE = "guarded in code: REQUIRED_ROLES table, checked by requireRoleFor() before the switch "
            + "(OperationControllerTest, plus a class-load check that every operation has an entry)";
    private static final String ADMIN_IN_CODE = "guarded in code: Utils.userHasMappingAdminRole() -> 403 (ServiceLogsControllerTest)";
    private static final String ECHO = "intentionally open: scratch target for outbound webhook mappings; the service user holds "
            + "no mapper role, so a role guard would break it. Side-effect-free echo";
    private static final String OPEN_READ = "open read, by policy: the UI supports read-only viewers who hold none of the mapper "
            + "roles (mapping grid, mapping editor in read-only mode, version drawer, extension selector). Reads are open, "
            + "writes are guarded";

    private static final Map<String, String> ALLOWED_UNGUARDED = Map.ofEntries(
            Map.entry("MappingController#getDraft(String)", OPEN_READ),
            Map.entry("MappingController#getVersion(String,String)", OPEN_READ),
            Map.entry("MappingController#getVersions(String)", OPEN_READ),
            Map.entry("MappingController#getVersionCounts(Direction)", OPEN_READ),
            Map.entry("ExtensionController#getProcessorExtension(String)", OPEN_READ),
            Map.entry("ExtensionController#getProcessorExtensions()", OPEN_READ),
            Map.entry("AgentDefinitionController#getJsonataAgent()", STATIC),
            Map.entry("AgentDefinitionController#getSmartFunctionAgent()", STATIC),
            Map.entry("CacheController#getCacheSize(String)", OPEN_READ),
            Map.entry("ClientRelationController#getAllClientRelations()", OPEN_READ),
            Map.entry("ClientRelationController#getAllClients()", OPEN_READ),
            Map.entry("ClientRelationController#getClientForDevice(String)", OPEN_READ),
            Map.entry("ClientRelationController#getDevicesForClient(String)", OPEN_READ),
            Map.entry("ConfigurationController#getCodeTemplate(String)", OPEN_READ),
            Map.entry("ConfigurationController#getCodeTemplates()", OPEN_READ),
            Map.entry("ConfigurationController#getConnectionConfiguration(String)", OPEN_READ),
            Map.entry("ConfigurationController#getConnectionConfigurations(String)", OPEN_READ),
            Map.entry("ConfigurationController#getConnectorSpecifications()", OPEN_READ),
            Map.entry("ConfigurationController#getFeatures()", OPEN_READ),
            Map.entry("ConfigurationController#getServiceConfiguration()", OPEN_READ),
            Map.entry("DeploymentController#getDeploymentMap(boolean)", OPEN_READ),
            Map.entry("DeploymentController#getDeploymentMapEntry(String)", OPEN_READ),
            Map.entry("DeploymentController#getMappingsDeployed(boolean)", OPEN_READ),
            Map.entry("MappingController#getMapping(String)", OPEN_READ),
            Map.entry("MappingController#getMappings(Direction)", OPEN_READ),
            Map.entry("MonitoringController#getActiveSubscriptions(String)", OPEN_READ),
            Map.entry("MonitoringController#getConnectorStatus(String)", OPEN_READ),
            Map.entry("MonitoringController#getConnectorsStatus()", OPEN_READ),
            Map.entry("MonitoringController#getInboundMappingTree()", OPEN_READ),
            Map.entry("MonitoringController#getMappingStatus()", OPEN_READ),
            Map.entry("NotificationSubscriptionController#getGroupSubscriptions(Integer,Integer,boolean)", OPEN_READ),
            Map.entry("NotificationSubscriptionController#getSubscriptions(String,Integer,Integer,boolean,String,String,String)", OPEN_READ),
            Map.entry("NotificationSubscriptionController#getTypeSubscriptions()", OPEN_READ),
            Map.entry("OperationController#runOperation(ServiceOperation)", TABLE),
            Map.entry("ServiceLogsController#flush()", ADMIN_IN_CODE),
            Map.entry("ServiceLogsController#read(String,String,String)", ADMIN_IN_CODE),
            Map.entry("TestController#echoHealth(HttpServletRequest)", ECHO),
            Map.entry("TestController#echoInput(HttpServletRequest,String)", ECHO));

    private record Handler(Class<?> controller, Method method, String httpMethods, String path,
            String expression) {

        String id() {
            return controller.getSimpleName() + "#" + method.getName()
                    + Arrays.stream(method.getParameterTypes()).map(Class::getSimpleName)
                            .collect(Collectors.joining(",", "(", ")"));
        }
    }

    @Test
    void everyHandlerIsGuardedOrExplicitlyAllowed() {
        List<String> unguarded = discoverHandlers().stream()
                .filter(h -> h.expression() == null)
                .map(Handler::id)
                .filter(id -> !ALLOWED_UNGUARDED.containsKey(id))
                .toList();

        assertTrue(unguarded.isEmpty(),
                "Handlers without @PreAuthorize (add a guard, or list them in ALLOWED_UNGUARDED with a reason): "
                        + unguarded);
    }

    /**
     * Reads are open by policy (see OPEN_READ), so a GET that is guarded is the exception and has to
     * be listed here with the reason. This keeps the policy consistent: a new GET either follows the
     * rule or is a conscious exception, instead of one more inconsistent guard.
     */
    private static final Map<String, String> GUARDED_READS = Map.of(
            "ExplorerController#getMessages(String)",
            "message explorer: returns live broker messages of a session, which the editors started",
            "MappingController#suggestNextVersions(String)",
            "publish helper: only meaningful when publishing, which is an editor action");

    @Test
    void guardedReadsAreExplicitExceptionsToTheOpenReadPolicy() {
        List<String> unexpected = discoverHandlers().stream()
                .filter(h -> h.httpMethods().equals("GET") && h.expression() != null)
                .map(Handler::id)
                .filter(id -> !GUARDED_READS.containsKey(id))
                .toList();

        assertTrue(unexpected.isEmpty(),
                "Reads are open by policy; these GET handlers are guarded without being listed in GUARDED_READS: " + unexpected);
    }

    @Test
    void guardedReadsEntriesStillExist() {
        Set<String> guardedGetsNow = discoverHandlers().stream()
                .filter(h -> h.httpMethods().equals("GET") && h.expression() != null)
                .map(Handler::id).collect(Collectors.toSet());
        List<String> stale = GUARDED_READS.keySet().stream().filter(id -> !guardedGetsNow.contains(id)).toList();

        assertTrue(stale.isEmpty(), "GUARDED_READS lists handlers that no longer exist or are no longer guarded GETs: " + stale);
    }

    @Test
    void allowedUnguardedEntriesStillExist() {
        Set<String> unguardedNow = discoverHandlers().stream().filter(h -> h.expression() == null)
                .map(Handler::id).collect(Collectors.toSet());
        List<String> stale = ALLOWED_UNGUARDED.keySet().stream().filter(id -> !unguardedNow.contains(id)).toList();

        assertTrue(stale.isEmpty(), "ALLOWED_UNGUARDED lists handlers that no longer exist or are now guarded: " + stale);
    }

    @Test
    void aUserWithoutAnyMapperRoleIsNeverAllowedOnAGuardedHandler() {
        List<String> open = new ArrayList<>();
        for (Handler h : discoverHandlers()) {
            if (h.expression() != null && isAllowed(h, Set.of())) {
                open.add(h.id() + " [" + h.expression() + "]");
            }
        }
        assertTrue(open.isEmpty(), "These guards let a user with no mapper role through: " + open);
    }

    @Test
    void httpConnectorRoleIsIndependentOfAdminAndCreate() {
        // ADMIN does not imply HTTP_CONNECTOR_CREATE (see permissions model): the ingest endpoint
        // must accept exactly that role and nothing it should not, and no other endpoint may accept it.
        for (Handler h : discoverHandlers()) {
            if (h.expression() == null) {
                continue;
            }
            boolean ingest = h.controller() == HttpConnectorController.class;
            if (ingest && h.expression().contains(HTTP_CONNECTOR_CREATE)) {
                assertFalse(isAllowed(h, Set.of(ADMIN)), h.id() + ": ADMIN must not imply the HTTP connector role");
                assertFalse(isAllowed(h, Set.of(CREATE)), h.id() + ": CREATE must not imply the HTTP connector role");
            } else {
                assertFalse(isAllowed(h, Set.of(HTTP_CONNECTOR_CREATE)),
                        h.id() + ": the HTTP connector role must only open the ingest endpoint");
            }
        }
    }

    @Test
    void whoMayCallWhatMatchesTheReviewedSnapshot() throws IOException {
        List<String> actual = snapshot();

        if (Boolean.getBoolean("update.golden")) {
            Files.createDirectories(Path.of(GOLDEN).getParent());
            Files.write(Path.of(GOLDEN), actual);
            return;
        }

        List<String> expected = Files.readAllLines(Path.of(GOLDEN));
        assertEquals(String.join("\n", expected), String.join("\n", actual),
                "Who can call which endpoint changed. If this is intended, regenerate with "
                        + "-Dupdate.golden=true and review the diff of " + GOLDEN);
    }

    // ---------------------------------------------------------------------------------------------

    /** One line per handler: id, request mapping and, per role, whether it may call it. */
    private List<String> snapshot() {
        List<String> lines = new ArrayList<>();
        lines.add("# Generated by ControllerGuardAuditTest. Columns: handler | request | allowed roles");
        lines.add("# Regenerate: mvn test -Dtest=ControllerGuardAuditTest -Dupdate.golden=true");
        Map<String, String> rows = new TreeMap<>();
        for (Handler h : discoverHandlers()) {
            String allowed;
            if (h.expression() == null) {
                allowed = "UNGUARDED";
            } else {
                allowed = PRINCIPALS.entrySet().stream()
                        .filter(p -> isAllowed(h, p.getValue()))
                        .map(Map.Entry::getKey)
                        .collect(Collectors.joining(","));
                if (allowed.isEmpty()) {
                    allowed = "nobody";
                }
            }
            rows.put(h.id(), h.id() + " | " + h.httpMethods() + " " + h.path() + " | " + allowed);
        }
        lines.addAll(rows.values());
        return lines;
    }

    private static boolean isAllowed(Handler handler, Set<String> roles) {
        Authentication auth = new TestingAuthenticationToken("user", "n/a", roles.toArray(String[]::new));
        auth.setAuthenticated(true);
        DefaultMethodSecurityExpressionHandler expressionHandler = new DefaultMethodSecurityExpressionHandler();
        var context = expressionHandler.createEvaluationContext(auth,
                new SimpleMethodInvocation(null, handler.method(), new Object[handler.method().getParameterCount()]));
        return ExpressionUtils.evaluateAsBoolean(
                expressionHandler.getExpressionParser().parseExpression(handler.expression()), context);
    }

    private static List<Handler> discoverHandlers() {
        ClassPathScanningCandidateComponentProvider scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(RestController.class));

        List<Handler> handlers = new ArrayList<>();
        for (BeanDefinition candidate : scanner.findCandidateComponents("dynamic.mapper")) {
            Class<?> controller;
            try {
                controller = Class.forName(candidate.getBeanClassName());
            } catch (ClassNotFoundException e) {
                throw new IllegalStateException(e);
            }
            RequestMapping classMapping = AnnotatedElementUtils.findMergedAnnotation(controller, RequestMapping.class);
            String basePath = classMapping != null && classMapping.path().length > 0 ? classMapping.path()[0] : "";
            PreAuthorize classGuard = AnnotatedElementUtils.findMergedAnnotation(controller, PreAuthorize.class);

            Arrays.stream(controller.getDeclaredMethods())
                    .filter(m -> !m.isSynthetic())
                    .sorted(Comparator.comparing(Method::getName).thenComparing(m -> m.getParameterCount()))
                    .forEach(method -> {
                        RequestMapping mapping = AnnotatedElementUtils.findMergedAnnotation(method, RequestMapping.class);
                        if (mapping == null) {
                            return; // not a request handler
                        }
                        PreAuthorize guard = AnnotatedElementUtils.findMergedAnnotation(method, PreAuthorize.class);
                        if (guard == null) {
                            guard = classGuard;
                        }
                        String methods = mapping.method().length == 0 ? "ANY"
                                : Arrays.stream(mapping.method()).map(RequestMethod::name).sorted()
                                        .collect(Collectors.joining("|"));
                        String path = mapping.path().length == 0 ? basePath : basePath + mapping.path()[0];
                        handlers.add(new Handler(controller, method, methods, path.isEmpty() ? "/" : path,
                                guard == null ? null : guard.value()));
                    });
        }
        assertFalse(handlers.isEmpty(), "no controllers found: the classpath scan is broken");
        // Sanity: the audit must see the controllers it is meant to cover.
        Set<String> seen = handlers.stream().map(h -> h.controller().getSimpleName()).collect(Collectors.toCollection(TreeSet::new));
        for (String expected : List.of("MappingController", "ConfigurationController", "OperationController",
                "HttpConnectorController", "TestController", "ExplorerController")) {
            assertTrue(seen.contains(expected), expected + " not discovered, found " + seen);
        }
        return handlers;
    }
}
