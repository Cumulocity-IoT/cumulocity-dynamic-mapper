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

package dynamic.mapper.processor;

import dynamic.mapper.core.GraalHostAccessPolicy;
import static com.dashjoin.jsonata.Jsonata.jsonata;
import static dynamic.mapper.model.Substitution.toPrettyJsonString;

import java.util.HashMap;
import java.util.Map;
import java.util.function.BiPredicate;

import dynamic.mapper.model.TransformationType;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Engine;
import org.graalvm.polyglot.Source;

import dynamic.mapper.configuration.CodeTemplate;
import dynamic.mapper.configuration.ServiceConfiguration;
import dynamic.mapper.configuration.TemplateType;
import dynamic.mapper.core.ServiceRegistry;
import dynamic.mapper.core.InventoryEnrichmentClient;
import dynamic.mapper.model.Mapping;
import dynamic.mapper.model.status.MappingStatus;
import dynamic.mapper.processor.runtime.ProcessingContext;
import dynamic.mapper.processor.util.MappingCodeFingerprint;
import dynamic.mapper.processor.runtime.PooledGraalContext;
import dynamic.mapper.processor.runtime.RoutingContext;
import dynamic.mapper.processor.runtime.SmartFunctionContext;
import dynamic.mapper.mapping.MappingService;
import dynamic.mapper.processor.flow.FlowStateStore;
import dynamic.mapper.processor.inbound.MessageDeduplicationService;
import dynamic.mapper.processor.util.PayloadClassifier;
import lombok.extern.slf4j.Slf4j;

/**
 * Abstract base class for Enrichment processors that provides common
 * functionality for setting up GraalVM contexts and enriching payloads with
 * metadata. Handles SMART_FUNCTION and EXTENSION_JAVA transformation types.
 */
@Slf4j
public abstract class AbstractEnrichmentProcessor extends CommonProcessor {

    protected final ServiceRegistry serviceRegistry;
    protected final MappingService mappingService;
    protected final FlowStateStore flowStateStore;

    protected AbstractEnrichmentProcessor(
            ServiceRegistry serviceRegistry,
            MappingService mappingService,
            FlowStateStore flowStateStore) {
        this.serviceRegistry = serviceRegistry;
        this.mappingService = mappingService;
        this.flowStateStore = flowStateStore;
    }

    public void process(ProcessingContext<?> context, String connectorIdentifier) throws Exception {
        if (context == null) {
            log.warn("processingContext is null - deserialization likely failed upstream, skipping enrichment");
            return;
        }

        // Extract focused contexts
        RoutingContext routing = context.getRoutingContext();

        String tenant = routing.getTenant();
        Mapping mapping = context.getMapping();

        ServiceConfiguration serviceConfiguration = context.getServiceConfiguration();
        // Only a real run has a status to update; looking it up creates the entry, which a test of a
        // new or edited mapping must not do.
        MappingStatus mappingStatus = context.affectsMappingStatus()
                ? mappingService.getMappingStatus(tenant, mapping) : null;

        // Hook for subclass-specific setup (e.g., QoS determination)
        performPreEnrichmentSetup(context, connectorIdentifier);

        // Prepare GraalVM context if code exists (SMART_FUNCTION only)
        boolean supportESM = Boolean.TRUE.equals(serviceConfiguration.getSupportESM());
        if (mapping.getCode() != null
                && TransformationType.SMART_FUNCTION.equals(mapping.getTransformationType())) {
            try {
                if (!supportESM) {
                    // Cached per distinct code: decoding and scanning the code on every message was
                    // pure repeat work, see MappingCodeFingerprint.
                    if (MappingCodeFingerprint.containsExport(tenant, mapping.getIdentifier(), mapping.getCode())) {
                        context.getWarnings().add(String.format(
                            "Mapping code for '%s' uses ES module 'export' syntax, which is being stripped " +
                                "because 'Support ESM modules' is disabled in the service configuration. " +
                                "Enable it to run this code natively without stripping.",
                            mapping.getName()));
                    }
                }
                var graalVMContextService = serviceRegistry.getGraalVMContextService();
                // peekGraalEngine does rotation checks without incrementing the engine counter;
                // borrowOrCreateContext handles the counter at borrow time.
                var graalEngine = graalVMContextService.peekGraalEngine(tenant);

                // Set cached Source objects for performance
                Source sharedSource = graalVMContextService.getGraalsSourceShared(tenant);
                Source systemSource = graalVMContextService.getGraalsSourceSystem(tenant);
                context.setSharedSource(sharedSource);
                context.setSystemSource(systemSource);

                // Keep Base64 strings for backward compatibility if needed
                CodeTemplate sharedTemplate = serviceConfiguration.getCodeTemplates().get(TemplateType.SHARED.name());
                CodeTemplate systemTemplate = serviceConfiguration.getCodeTemplates().get(TemplateType.SYSTEM.name());
                if (systemTemplate == null) {
                    log.error(
                            "{} - SYSTEM code template missing for mapping [{}] — re-initialize code templates",
                            tenant, mapping.getIdentifier());
                    handleGraalVMError(tenant, mapping,
                            new IllegalStateException("SYSTEM code template not found"), context);
                    return;
                }
                // SHARED is optional: engine creation treats a missing one as empty code.
                context.setSharedCode(sharedTemplate == null ? "" : sharedTemplate.getCode());
                context.setSystemCode(systemTemplate.getCode());

                // Build the pool key: tenant:mappingId:codeHash (use a stable hash to avoid collisions)
                String codeHash = MappingCodeFingerprint.sha256Hex(tenant, mapping.getIdentifier(), mapping.getCode());
                String poolKey = tenant + ":" + mapping.getIdentifier() + ":" + codeHash;

                // Borrow a pre-warmed context from the pool (or create one on first use)
                PooledGraalContext pooledCtx = graalVMContextService.borrowOrCreateContext(
                        poolKey, tenant, graalEngine, supportESM,
                        sharedSource, systemSource,
                        mapping.getCode(), mapping.getIdentifier(), mapping.displayLabel());

                context.setPooledGraalContext(pooledCtx);
                context.setGraalContext(pooledCtx.getGraalContext());
                context.setFlowState(new HashMap<String, Object>());
                // A test run must neither read nor overwrite the state production traffic keeps under
                // this mapping's key (counters, dedup windows, ...): it gets a throw-away state and no
                // store to write back to.
                boolean isolateState = !context.affectsMappingStatus();
                Map<String, Object> initialState = isolateState
                        ? new HashMap<String, Object>()
                        : flowStateStore.loadState(tenant, mapping.getIdentifier());
                // Same store as the $isDuplicate filter function. A test run gets no check, so it records nothing.
                MessageDeduplicationService deduplication = serviceRegistry.getMessageDeduplicationService();
                BiPredicate<String, Integer> duplicateCheck = isolateState || deduplication == null
                        ? null
                        : (fingerprint, window) -> {
                            var checked = deduplication.check(tenant, mapping.getIdentifier(),
                                    fingerprint, window);
                            boolean duplicate = checked.duplicate();
                            context.addDeduplicationClaim(checked.claim());
                            if (duplicate) {
                                context.setDroppedAsDuplicate(true);
                            }
                            return duplicate;
                        };
                context.setFlowContext(new SmartFunctionContext(pooledCtx.getGraalContext(), tenant,
                        (InventoryEnrichmentClient) serviceRegistry.getC8yAgent(),
                        context.isTesting(), context.isReadRealInventory(), isolateState ? null : flowStateStore,
                        mapping.getIdentifier(), initialState, duplicateCheck));

                // engineReleaseAction returns the borrowed context to the pool (or closes it if
                // killed) AND decrements the engine's in-flight counter.
                context.setEngineReleaseAction(
                        () -> graalVMContextService.returnContext(poolKey, pooledCtx, graalEngine));
            } catch (Exception e) {
                handleGraalVMError(tenant, mapping, e, context);
                return;
            }
        }

        if (context.affectsMappingStatus()) {
            mappingStatus.incrementMessagesReceived();
        }
        logMessageReceived(tenant, mapping, connectorIdentifier, context, serviceConfiguration);

        // Now call the enrichment logic
        try {
            enrichPayload(context);
        } catch (Exception e) {
            handleEnrichmentError(tenant, mapping, e, context, mappingStatus);
        }
    }

    /**
     * Create GraalVM context with appropriate security settings.
     *
     * @param graalEngine the shared GraalVM engine for the tenant
     * @param supportESM  when {@code true}, enables ESM module evaluation
     *                    ({@code js.esm-eval-returns-exports}) and full IO access
     *                    so that mapping code may use {@code export function}
     *                    syntax
     */
    protected Context createGraalContext(Engine graalEngine, boolean supportESM) throws Exception {
        Context.Builder builder = Context.newBuilder("js")
                .engine(graalEngine)
                .option("js.text-encoding", "true")
                .allowHostAccess(serviceRegistry.getGraalVMContextService().getHostAccess())
                .allowHostClassLookup(GraalHostAccessPolicy::isAllowedHostClass);

        if (supportESM) {
            builder.allowExperimentalOptions(true)
                    .option("js.esm-eval-returns-exports", "true");
        }

        return builder.build();
    }

    /**
     * Log message received with appropriate detail level based on configuration.
     */
    protected void logMessageReceived(String tenant, Mapping mapping, String connectorIdentifier,
            ProcessingContext<?> context,
            ServiceConfiguration serviceConfiguration) {
        if (serviceConfiguration.getLogPayload() || mapping.getDebug()) {
            Object pp = context.getPayload();
            String ppLog = null;

            if (pp instanceof byte[]) {
                ppLog = PayloadClassifier.describeForLog((byte[]) pp);
            } else if (pp != null) {
                ppLog = pp.toString();
            }
            log.info(
                    "{} - PROCESSING message on topic: [{}], on  connector: {}, for Mapping {} [{}] with QoS: {}, wrapped message: {}",
                    tenant, context.getTopic(), connectorIdentifier, mapping.getName(), mapping.getId(),
                    mapping.getQos().ordinal(), ppLog);
        } else {
            log.debug(
                    "{} - PROCESSING message on topic: [{}], on  connector: {}, for Mapping {} [{}] with QoS: {}",
                    tenant, context.getTopic(), connectorIdentifier, mapping.getName(), mapping.getId(),
                    mapping.getQos().ordinal());
        }
    }

    /**
     * Handle GraalVM setup errors.
     */
    protected void handleGraalVMError(String tenant, Mapping mapping, Exception e,
            ProcessingContext<?> context) {
        // e is usually a generic "Failed to create pooled GraalVM context" wrapper; the useful part
        // (a syntax error in the mapping code and where, a missing onMessage function) is its cause.
        String errorMessage = String.format("Tenant %s - Smart Function of mapping %s could not be loaded: %s",
                tenant, mapping.getName(), describeCause(e));
        log.error(errorMessage, e);
        context.addError(new ProcessingException(errorMessage, e));
        if (context.affectsMappingStatus()) {
            MappingStatus mappingStatus = mappingService.getMappingStatus(tenant, mapping);
            mappingStatus.incrementErrors();
            mappingService.increaseAndHandleFailureCount(tenant, mapping, mappingStatus);
        }
    }

    /**
     * Normalizes an outbound test payload to look like a real C8Y notification.
     * The UI injects _IDENTITY_.c8ySourceId but the enrichment processor expects
     * the API-specific identifier field (e.g. source.id for
     * EVENT/ALARM/MEASUREMENT,
     * id for INVENTORY, deviceId for OPERATION). Mutates the map in-place.
     */
    @SuppressWarnings("unchecked")
    protected void normalizeTestPayload(String tenant, Map<String, Object> payloadMap, String identifier) {
        Object identityToken = payloadMap.get(Mapping.TOKEN_IDENTITY);
        if (!(identityToken instanceof Map)) {
            return;
        }
        Object c8ySourceId = ((Map<String, Object>) identityToken).get("c8ySourceId");
        if (c8ySourceId == null) {
            return;
        }
        if (identifier.contains(".")) {
            String[] parts = identifier.split("\\.", 2);
            Map<String, Object> nested = new HashMap<>();
            nested.put(parts[1], c8ySourceId.toString());
            payloadMap.put(parts[0], nested);
        } else {
            payloadMap.put(identifier, c8ySourceId.toString());
        }
        log.debug("{} - Normalized test payload: injected '{}' = '{}'", tenant, identifier, c8ySourceId);
    }

    /**
     * Extract content from payload using JSONata expression.
     * Used by outbound enrichment to extract device identifiers.
     */
    protected Object extractContent(ProcessingContext<?> context, Object payloadJsonNode,
            String payloadAsString, String pathExpression) {
        Object extractedSourceContent = null;
        try {
            var expr = jsonata(pathExpression);
            extractedSourceContent = expr.evaluate(payloadJsonNode);
        } catch (Exception e) {
            log.error("{} - EvaluateRuntimeException for: {}, {}: ", context.getTenant(),
                    pathExpression, payloadAsString != null ? payloadAsString : toPrettyJsonString(payloadJsonNode), e);
        }
        return extractedSourceContent;
    }

    /**
     * Builds the base config map shared by inbound and outbound Smart Function
     * contexts: {@code tenant}, {@code topic}, {@code clientId},
     * {@code mappingName}, {@code mappingId}, {@code version}, {@code targetAPI},
     * {@code debug}.
     * Subclasses add their own keys on top.
     */
    protected Map<String, Object> buildBaseSmartFunctionConfig(ProcessingContext<?> context) {
        Mapping mapping = context.getMapping();
        Map<String, Object> config = new HashMap<>();
        config.put("tenant", context.getTenant());
        config.put("topic", context.getTopic());
        config.put("clientId", context.getClientId());
        config.put("mappingName", mapping.getName());
        config.put("mappingId", mapping.getId());
        config.put("version", mapping.getVersion());
        config.put("targetAPI", mapping.getTargetAPI().toString());
        config.put(ProcessingContext.DEBUG, mapping.getDebug());
        return config;
    }

    /**
     * Hook for subclass-specific pre-enrichment setup.
     * Default implementation does nothing.
     *
     * @param context             The processing context
     * @param connectorIdentifier The connector identifier
     */
    protected void performPreEnrichmentSetup(ProcessingContext<?> context, String connectorIdentifier) {
        // Default: no-op, subclasses can override
    }

    /**
     * Enrich the payload with metadata and context information.
     * Subclasses must implement their specific enrichment logic.
     *
     * @param context The processing context containing payload and mapping
     *                information
     */
    protected abstract void enrichPayload(ProcessingContext<?> context) throws ProcessingException;

    /**
     * Handle errors during enrichment phase.
     * Subclasses must implement their specific error handling strategy.
     *
     * @param tenant        The tenant identifier
     * @param mapping       The mapping being processed
     * @param e             The exception that occurred
     * @param context       The processing context
     * @param mappingStatus The mapping status for error tracking
     */
    protected abstract void handleEnrichmentError(String tenant, Mapping mapping, Exception e,
            ProcessingContext<?> context, MappingStatus mappingStatus);
}
