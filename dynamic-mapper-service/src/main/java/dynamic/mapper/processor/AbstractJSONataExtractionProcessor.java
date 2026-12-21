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

import static com.dashjoin.jsonata.Jsonata.jsonata;

import com.dashjoin.jsonata.JException;
import static dynamic.mapper.model.Substitution.toPrettyJsonString;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

import dynamic.mapper.configuration.ServiceConfiguration;
import dynamic.mapper.model.Mapping;
import dynamic.mapper.model.status.MappingStatus;
import dynamic.mapper.model.Substitution;
import dynamic.mapper.processor.runtime.ProcessingContext;
import dynamic.mapper.model.RepairStrategy;
import dynamic.mapper.processor.runtime.RoutingContext;
import dynamic.mapper.processor.model.SubstituteValue;
import dynamic.mapper.processor.util.SubstitutionEvaluation;
import dynamic.mapper.mapping.MappingService;
import lombok.extern.slf4j.Slf4j;

/**
 * Abstract base class for JSONata extraction processors that provides common functionality
 * for extracting and processing substitutions from payloads.
 *
 * Uses the Template Method pattern to define the overall extraction flow while
 * allowing subclasses to customize specific steps.
 */
@Slf4j
public abstract class AbstractJSONataExtractionProcessor extends CommonProcessor {

    protected final MappingService mappingService;

    protected AbstractJSONataExtractionProcessor(MappingService mappingService) {
        this.mappingService = mappingService;
    }

    /**
     * Template method that defines the overall processing flow.
     * Subclasses should not override this method.
     */
    public void process(ProcessingContext<?> context) throws Exception {
        String tenant = context.getTenant();
        Mapping mapping = context.getMapping();

        try {
            extractFromSource(context);
        } catch (Exception e) {
            handleProcessingError(e, context, tenant, mapping);
        }
    }

    /**
     * Extract and process substitutions from the source payload.
     * Common logic for both inbound and outbound processing.
     *
     * Made public to allow for unit testing of extraction logic independently.
     *
     * @param context The processing context containing payload and mapping information
     * @throws ProcessingException if extraction or processing fails
     */
    public void extractFromSource(ProcessingContext<?> context) throws ProcessingException {
        RoutingContext routing = context.getRoutingContext();

        extractFromSource(routing, context);
    }

    /**
     * Extract using the immutable {@link RoutingContext} projection internally.
     */
    private void extractFromSource(
            RoutingContext routing,
            ProcessingContext<?> context) throws ProcessingException {
        try {
            Mapping mapping = context.getMapping();
            String tenant = routing.getTenant();
            ServiceConfiguration serviceConfiguration = context.getServiceConfiguration();

            Object payloadObject = context.getPayload();
            // Pretty-printing serializes the whole payload twice; it is only wanted for the log below
            // and for an error message, which formats it itself (see extractContentFromPayload).
            String payloadAsString = null;

            // Log payload if configured
            if (serviceConfiguration.getLogPayload() || mapping.getDebug()) {
                payloadAsString = toPrettyJsonString(payloadObject);
                log.info("{} - Incoming payload (patched): {} {} {} {}", tenant,
                        payloadAsString,
                        serviceConfiguration.getLogPayload(), mapping.getDebug(),
                        serviceConfiguration.getLogPayload() || mapping.getDebug());
            }

            // Process all substitutions
            for (Substitution substitution : mapping.getSubstitutions()) {
                processSubstitution(routing, substitution, payloadObject, payloadAsString, mapping, serviceConfiguration, context);
            }

            // Hook for subclass-specific post-processing
            postProcessSubstitutions(context);

        } catch (Exception e) {
            throw new ProcessingException(e.getMessage() != null ? e.getMessage() : e.getClass().getName(), e);
        }
    }

    /**
     * Process a single substitution: extract content and add to cache.
     */
    private void processSubstitution(
            RoutingContext routing,
            Substitution substitution,
            Object payloadObject,
            String payloadAsString,
            Mapping mapping,
            ServiceConfiguration serviceConfiguration,
            ProcessingContext<?> context) {

        String tenant = routing.getTenant();

        // Step 1: Extract content from payload
        Object extractedSourceContent = SubstitutionEvaluation
                .normalizeArray(extractContentFromPayload(context, substitution, payloadObject, payloadAsString));

        // Step 2: Analyze and process extracted content
        // Get existing substitutions and create a mutable copy
        List<SubstituteValue> existingValues = context.getFromProcessingCache(substitution.getPathTarget());
        List<SubstituteValue> processingCacheEntry = existingValues != null && !existingValues.isEmpty()
            ? new ArrayList<>(existingValues)
            : new ArrayList<>();

        if (extractedSourceContent != null && SubstitutionEvaluation.isArray(extractedSourceContent)
                && substitution.getExpandArray()) {
            // Extracted result is an array, iterate over elements
            var extractedSourceContentCollection = (Collection<?>) extractedSourceContent;
            if (extractedSourceContentCollection.isEmpty()) {
                // Nothing to fan out. Treat it like a missing source value, so the repair
                // strategy decides, instead of leaving the target with zero cached values
                // (which would surface as a "NOT_DEFINED" marker in the request).
                context.getWarnings().add(String.format(
                        "Expand as array: expression '%s' (for target '%s') returned an empty array;"
                                + " handling it like a missing value",
                        substitution.getPathSource(), substitution.getPathTarget()));
                SubstitutionEvaluation.processSubstitute(tenant, processingCacheEntry, null,
                        substitution, mapping);
            }
            for (Object element : extractedSourceContentCollection) {
                SubstitutionEvaluation.processSubstitute(tenant, processingCacheEntry, element,
                        substitution, mapping);
            }
        } else {
            // Single value, or an array not being expanded into multiple substitutions.
            // USE_FIRST_VALUE_OF_ARRAY/USE_LAST_VALUE_OF_ARRAY reduce that array to a single
            // scalar element here; any other repair strategy keeps the array as-is (e.g. the
            // target field itself expects an array value).
            Object valueToProcess = extractedSourceContent;
            if (extractedSourceContent != null && SubstitutionEvaluation.isArray(extractedSourceContent)) {
                List<?> elements = new ArrayList<>((Collection<?>) extractedSourceContent);
                if (RepairStrategy.USE_FIRST_VALUE_OF_ARRAY.equals(substitution.getRepairStrategy())) {
                    valueToProcess = elements.isEmpty() ? null : elements.get(0);
                } else if (RepairStrategy.USE_LAST_VALUE_OF_ARRAY.equals(substitution.getRepairStrategy())) {
                    valueToProcess = elements.isEmpty() ? null : elements.get(elements.size() - 1);
                }
            }
            SubstitutionEvaluation.processSubstitute(tenant, processingCacheEntry, valueToProcess,
                    substitution, mapping);
        }

        context.getProcessingCache().put(substitution.getPathTarget(), processingCacheEntry);

        // Log substitution if configured
        if (serviceConfiguration.getLogSubstitution() || mapping.getDebug()) {
            String contentAsString = extractedSourceContent != null ? extractedSourceContent.toString() : "null";
            log.debug("{} - Evaluated substitution (pathSource:substitute)/({}: {}), (pathTarget)/({})",
                    tenant, substitution.getPathSource(), contentAsString, substitution.getPathTarget());
        }
    }

    /**
     * Extract content from payload for a specific substitution by evaluating the
     * substitution's JSONata path expression against the payload. Identical for
     * inbound and outbound — both evaluate the same expression language against
     * whatever object (device payload or Cumulocity payload) was deserialized.
     *
     * @param context The processing context
     * @param substitution The substitution containing the path to extract
     * @param payloadObject The payload object
     * @param payloadAsString The payload as a string for error logging; may be null, then it is formatted on demand
     * @return The extracted content, or null if extraction fails
     */
    protected Object extractContentFromPayload(ProcessingContext<?> context,
                                              Substitution substitution,
                                              Object payloadObject,
                                              String payloadAsString) {
        try {
            var expr = jsonata(substitution.getPathSource());
            return expr.evaluate(payloadObject);
        } catch (JException e) {
            // JSONata error codes: S = syntax, T = type, D = dynamic/runtime. A syntax error is a
            // bug in the mapping that fails for EVERY message, so fail loudly with the offending
            // expression. It used to be logged and swallowed as "no value", and the user then saw
            // a misleading downstream complaint (missing source, "not in message payload").
            String description = String.format("JSONata expression '%s' (for target '%s') %s: %s",
                    substitution.getPathSource(), substitution.getPathTarget(),
                    isSyntaxError(e) ? "has a syntax error at position " + e.getLocation() : "failed",
                    e.getMessage());
            log.error("{} - {}, payload: {}", context.getTenant(), description,
                    payloadAsString != null ? payloadAsString : toPrettyJsonString(payloadObject), e);
            if (isSyntaxError(e)) {
                throw new ExpressionException(description, e);
            }
            // A runtime error (e.g. $number("abc")) depends on the data of this one message: keep
            // going as before — the substitution gets no value — but say so on the context, so it
            // shows up in test results and the warning counter instead of only in the log.
            context.getWarnings().add(description);
            return null;
        } catch (Exception e) {
            String description = String.format("JSONata expression '%s' (for target '%s') failed: %s",
                    substitution.getPathSource(), substitution.getPathTarget(), e.getMessage());
            log.error("{} - {}, payload: {}", context.getTenant(), description,
                    payloadAsString != null ? payloadAsString : toPrettyJsonString(payloadObject), e);
            context.getWarnings().add(description);
            return null;
        }
    }

    private static boolean isSyntaxError(JException e) {
        String code = e.getError();
        return code != null && code.startsWith("S");
    }

    /** Unchecked carrier so a syntax error can leave the substitution loop; wrapped into a ProcessingException by the caller. */
    private static final class ExpressionException extends RuntimeException {
        ExpressionException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * Hook for subclass-specific post-processing. Default implementation does nothing.
     *
     * @param context The processing context
     * @throws ProcessingException if post-processing fails
     */
    protected void postProcessSubstitutions(ProcessingContext<?> context)
            throws ProcessingException {
        // Default: no post-processing
    }

    /**
     * Handle errors during JSONata extraction. Identical for inbound and outbound:
     * logs, records the error on the context (without double-wrapping an existing
     * ProcessingException), and — unless this is a test run — increments the mapping's
     * failure count.
     *
     * @param e The exception that occurred
     * @param context The processing context
     * @param tenant The tenant identifier
     * @param mapping The mapping being processed
     */
    protected void handleProcessingError(Exception e, ProcessingContext<?> context,
                                        String tenant, Mapping mapping) {
        String errorMessage = String.format(
                "%s - Error in %s for mapping: %s: %s",
                tenant, getClass().getSimpleName(), mapping.getName(), e.getMessage());
        log.error(errorMessage, e);

        if (e instanceof ProcessingException) {
            context.addError((ProcessingException) e);
        } else {
            context.addError(new ProcessingException(errorMessage, e));
        }

        if (context.affectsMappingStatus()) {
            MappingStatus mappingStatus = mappingService.getMappingStatus(tenant, mapping);
            mappingStatus.incrementErrors();
            mappingService.increaseAndHandleFailureCount(tenant, mapping, mappingStatus);
        }
    }
}
