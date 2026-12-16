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
package dynamic.mapper.processor.outbound.processor;

import org.joda.time.DateTime;
import org.springframework.stereotype.Component;

import com.cumulocity.model.JSONBase;
import com.cumulocity.model.idtype.GId;
import com.cumulocity.model.operation.OperationStatus;
import com.cumulocity.rest.representation.inventory.ManagedObjectRepresentation;
import com.cumulocity.rest.representation.operation.OperationRepresentation;
import dynamic.mapper.connector.core.client.AConnectorClient;
import dynamic.mapper.connector.core.client.ConnectorType;
import dynamic.mapper.connector.core.registry.ConnectorRegistry;
import dynamic.mapper.core.C8YAgent;
import dynamic.mapper.model.API;
import dynamic.mapper.model.Mapping;
import dynamic.mapper.model.status.MappingStatus;
import dynamic.mapper.processor.ConnectorNotConnectedException;
import dynamic.mapper.processor.ProcessingException;
import dynamic.mapper.processor.runtime.ProcessingContext;
import dynamic.mapper.processor.runtime.ProcessingResultWrapper;
import dynamic.mapper.processor.util.CustomRoute;
import dynamic.mapper.mapping.MappingService;
import dynamic.mapper.util.Utils;
import lombok.extern.slf4j.Slf4j;

import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;
import java.util.stream.Collectors;

@Slf4j
@Component
public class SendOutboundProcessor extends BaseProcessor {

    private final C8YAgent c8yAgent;

    private final ConnectorRegistry connectorRegistry;

    private final MappingService mappingService;

    public SendOutboundProcessor(C8YAgent c8yAgent, ConnectorRegistry connectorRegistry,
            MappingService mappingService) {
        this.c8yAgent = c8yAgent;
        this.connectorRegistry = connectorRegistry;
        this.mappingService = mappingService;
    }

    public void process(ProcessingContext<Object> context, String connectorIdentifier) throws Exception {
        String tenant = context.getTenant();
        Mapping mapping = context.getMapping();
        Boolean testing = context.isTesting();

        // Check if processing was cancelled due to timeout
        ProcessingResultWrapper<?> wrapper = context.getProcessingResultWrapper();
        if (wrapper != null && wrapper.getCancellationRequested().get()) {
            log.warn("{} - Processing was cancelled (timeout), skipping SendOutboundProcessor for mapping: {}",
                    tenant, mapping.getName());
            return;
        }

        // The operation is parsed from the raw notification at most once per message: it is needed for the
        // EXECUTING and again for the final status update, and not at all for a mapping without auto-ack.
        Supplier<OperationRepresentation> operation = memoizedOperation(context);
        try {
            // Auto-acknowledge operation before sending
            autoAckOperation(context, operation, tenant, mapping, OperationStatus.EXECUTING);

            // Process all C8Y requests that were created by SubstitutionProcessor
            boolean delivered = processAndPrepareRequests(context, connectorIdentifier);


            // Create alarms for any processing issues
            createProcessingAlarms(context);

            //FIXME Is context.getErrors() sufficient or do we need to check also context.currentRequests.getErrors()?
            if(context.hasError()) {
                context.runDeferredStateRollback();
                autoAckOperation(context, operation, tenant, mapping, OperationStatus.FAILED);
            } else {
                // Commit extension state only for a fully published message; on failure the message
                // is redelivered and must not look like a duplicate. An empty error list does not prove
                // it: a connector can break off on interruption or record a failure only on the request.
                if (delivered && publishedCompletely(context, wrapper)) {
                    context.runDeferredStateCommit();
                } else {
                    context.runDeferredStateRollback();
                }
                autoAckOperation(context, operation, tenant, mapping, OperationStatus.SUCCESSFUL);
            }
        } catch (Exception e) {
            String errorMessage = String.format(
                    "Tenant %s - Error in SendOutboundProcessor: %s for mapping: %s",
                    tenant, mapping.getName(), e.getMessage());
            log.error(errorMessage, e);
            context.addError(new ProcessingException(errorMessage, e));
            context.runDeferredStateRollback();

            // Ensure the operation isn't left stuck in EXECUTING when send/alarm processing
            // itself throws before the normal FAILED/SUCCESSFUL ack above is reached.
            autoAckOperation(context, operation, tenant, mapping, OperationStatus.FAILED);

            if (context.affectsMappingStatus()) {
                MappingStatus mappingStatus = mappingService.getMappingStatus(tenant, mapping);
                mappingStatus.incrementErrors();
                mappingService.increaseAndHandleFailureCount(tenant, mapping, mappingStatus);
            }
        }

    }

    private static boolean publishedCompletely(ProcessingContext<Object> context, ProcessingResultWrapper<?> wrapper) {
        return (wrapper == null || !wrapper.getCancellationRequested().get())
                && !Thread.currentThread().isInterrupted()
                && context.getRequests().stream().noneMatch(request -> request.hasError());
    }

    /**
     * Update the operation status (EXECUTING, FAILED, or SUCCESSFUL) around sending the outbound message.
     */
    private static Supplier<OperationRepresentation> memoizedOperation(
            ProcessingContext<Object> context) {
        return new Supplier<>() {
            private OperationRepresentation parsed;

            @Override
            public OperationRepresentation get() {
                if (parsed == null) {
                    parsed = JSONBase.getJSONParser().parse(
                            OperationRepresentation.class, (String) context.getRawPayload());
                }
                return parsed;
            }
        };
    }

    private void autoAckOperation(ProcessingContext<Object> context,
            Supplier<OperationRepresentation> operation, String tenant, Mapping mapping,
            OperationStatus operationStatus) {
        if (!API.OPERATION.equals(context.getApi()) || !Boolean.TRUE.equals(mapping.getAutoAckOperation())
                || Boolean.TRUE.equals(context.isTesting())) {
            return;
        }
        try {
            OperationRepresentation op = operation.get();
            // Join error messages for the status update
            if(context.hasError()) {
                String errorMessage = context.getErrors().stream()
                        .map(Exception::getMessage)
                        .filter(Objects::nonNull)
                        .collect(Collectors.joining("; "));
                c8yAgent.updateOperationStatus(tenant, op, operationStatus, errorMessage);
            } else {
                c8yAgent.updateOperationStatus(tenant, op, operationStatus, null);
            }

        } catch (Exception e) {
            log.warn("{} - Failed to update operation status to {}: {}", tenant, operationStatus, e.getMessage());
        }
    }

    /**
     * Process and send all C8Y requests created during substitution
     *
     * @return false when the connector was not connected, so the requests were never published
     */
    private boolean processAndPrepareRequests(ProcessingContext<Object> context, String connectorIdentifier) {
        String tenant = context.getTenant();
        Mapping mapping = context.getMapping();

        // Get all requests from the context
        var requests = context.getRequests();

        if (requests == null || requests.isEmpty()) {
            log.debug("{} - No requests to process, skipping send", tenant);
            return true;
        }

        if (!context.isSendPayload()) {
            log.warn("{} - Not sending messages: sendPayload is false{}", tenant,
                    customRouteNotCalled(requests));
            return true;
        }

        try {
            // Outbound testing with send=true: publish via all real (non-TEST) connectors
            // that have the mapping deployed, mirroring how inbound send=true uses real C8Y.
            // Identity enrichment still uses mocks (testing=true) since the source payload
            // is always synthetic for outbound tests.
            if (Boolean.TRUE.equals(context.isTesting())) {
                publishToRealConnectors(context, tenant);
                return true;
            }

            AConnectorClient connectorClient = connectorRegistry.getClientForTenant(tenant, connectorIdentifier);

            // The cheap check, as in the dispatcher: isConnected() can probe the broker (Kafka), once per message
            if (!connectorClient.isReadyForOutbound()) {
                log.warn("{} - Not sending messages: connector not connected", tenant);
                if (connectorClient.holdsOutboundWhileDisconnected()) {
                    // Returning without an error left nothing to say the message was not delivered: the
                    // notification was acknowledged and the operation reported SUCCESSFUL, so the message was lost.
                    // With the error it is not acknowledged and Cumulocity delivers it again when the connector is
                    // back (see AConnectorClient.failPublishIfNotConnected).
                    ConnectorNotConnectedException notConnected =
                            new ConnectorNotConnectedException(connectorClient.getConnectorName());
                    requests.forEach(request -> {
                        if (request != null) {
                            request.setError(notConnected);
                        }
                    });
                    context.addError(notConnected);
                }
                return false;
            }

            // Route API.CUSTOM requests via C8YAgent (HTTP POST to Cumulocity microservice endpoint).
            // Broker connectors cannot publish to REST endpoints — CUSTOM requests carry a
            // pathCumulocity (/service/…) but no broker topic.
            for (int i = 0; i < requests.size(); i++) {
                var req = requests.get(i);
                if (req != null && API.CUSTOM.equals(req.getApi())) {
                    try {
                        c8yAgent.createMEAO(context, i);
                        log.info("{} - Custom route called ({}/{}): {}",
                                tenant, i + 1, requests.size(), CustomRoute.describe(req));
                    } catch (Exception e) {
                        log.error("{} - Failed to execute CUSTOM request ({}/{}): {}",
                                tenant, i + 1, requests.size(), e.getMessage(), e);
                        req.setError(e);
                        // Also record on the shared context — process()'s hasError() check
                        // (which drives the FAILED/SUCCESSFUL operation auto-ack) only looks at
                        // context.getErrors(), not per-request errors, so without this a failed
                        // CUSTOM request would be silently acked as SUCCESSFUL.
                        context.addError(e instanceof ProcessingException ? (ProcessingException) e
                                : new ProcessingException(
                                        String.format("%s - Error executing CUSTOM request: %s", tenant,
                                                e.getMessage()),
                                        e));
                    }
                }
            }

            // Publish all remaining (broker-type) requests via the connector.
            // Connector implementations skip API.CUSTOM via supportsRequestAPI().
            connectorClient.publishMEAO(context);

            // Log if debug is enabled
            if (mapping.getDebug() || context.getServiceConfiguration().getLogPayload()) {
                log.info("{} - Published {} outbound message(s)", tenant, requests.size());
            }

        } catch (Exception e) {
            log.error("{} - Failed to process outbound requests: {}", tenant, e.getMessage(), e);
            if (context.getCurrentRequest() != null) {
                context.getCurrentRequest().setError(e);
            }
            // Also record on the shared context — see the comment above for why this is
            // required for the FAILED/SUCCESSFUL auto-ack to reflect a publish failure
            // (e.g. connectorClient.publishMEAO(context) throwing) instead of silently
            // acking SUCCESSFUL.
            context.addError(e instanceof ProcessingException ? (ProcessingException) e
                    : new ProcessingException(
                            String.format("%s - Error processing outbound requests: %s", tenant, e.getMessage()),
                            e));
        }
        return true;
    }

    /**
     * Publish to all real (non-TEST) connectors that have the mapping deployed and are connected.
     * Used for an outbound live test so the payload reaches the actual broker.
     */
    /** What a custom route would have called, for the "not sending" line; empty when there is none. */
    private static String customRouteNotCalled(java.util.List<dynamic.mapper.model.DynamicMapperRequest> requests) {
        var calls = CustomRoute.describeAll(requests);
        return calls.isEmpty() ? "" : " (custom route not called: " + String.join(", ", calls) + ")";
    }

    private void publishToRealConnectors(ProcessingContext<Object> context, String tenant) {
        Mapping mapping = context.getMapping();
        Map<String, AConnectorClient> allClients;
        try {
            allClients = connectorRegistry.getClientsForTenant(tenant);
        } catch (Exception e) {
            log.error("{} - Failed to look up connectors for outbound test send: {}", tenant, e.getMessage(), e);
            // Reported on the context: a Live Test that only logged this came back as successful.
            context.addError(new ProcessingException(
                    "The connectors could not be looked up, so nothing was published: " + e.getMessage(), e));
            return;
        }

        // A test send publishes through the connectors only. A custom route is a call to a microservice, which a test
        // never makes, so the run would look successful while the microservice got nothing. Say so.
        for (String call : CustomRoute.describeAll(context.getRequests())) {
            log.warn("{} - Custom route not called in an outbound test: {}", tenant, call);
            context.getWarnings().add(String.format(
                    "Custom route %s was not called: an outbound test publishes to connectors and never calls a microservice.",
                    call));
        }

        int publishCount = 0;
        for (AConnectorClient client : allClients.values()) {
            if (client.getConnectorType() == ConnectorType.TEST) {
                continue;
            }
            if (!client.isConnected()) {
                log.warn("{} - Skipping connector '{}': not connected", tenant, client.getConnectorName());
                context.getWarnings().add(String.format("Connector '%s' was skipped: it is not connected.",
                        client.getConnectorName()));
                continue;
            }
            // Deployment only: a Live Test must also work for a mapping that is still inactive.
            if (!client.isMappingAssignedToConnector(mapping)) {
                log.debug("{} - Mapping '{}' not deployed on connector '{}', skipping",
                        tenant, mapping.getName(), client.getConnectorName());
                context.getWarnings().add(String.format(
                        "Connector '%s' was skipped: this mapping is not deployed on it.", client.getConnectorName()));
                continue;
            }
            try {
                client.publishMEAO(context);
                publishCount++;
                context.getPublishedConnectors().add(client.getConnectorName());
                log.info("{} - Published outbound test message via connector: {}", tenant, client.getConnectorName());
            } catch (Exception e) {
                log.error("{} - Failed to publish via connector '{}': {}", tenant, client.getConnectorName(), e.getMessage(), e);
                context.addError(new ProcessingException(String.format("Failed to publish via connector '%s': %s",
                        client.getConnectorName(), e.getMessage()), e));
            }
        }

        if (publishCount == 0) {
            log.warn("{} - No connected real connector found to publish outbound test message for mapping: {}",
                    tenant, mapping.getName());
            context.addError(new ProcessingException(
                    "Nothing was published: no connected connector has this mapping deployed. "
                            + "Connect a connector and deploy the mapping to it, or use a Dry Run."));
        }
    }

    /**
     * Create alarms for any processing issues
     */
    private void createProcessingAlarms(ProcessingContext<Object> context) {
        String tenant = context.getTenant();

        // A test run raises no processing alarms: the problem is in the test result already, and the
        // source may be a real device (an outbound test's source id comes from the test payload).
        if (context.affectsMappingStatus() && context.getSourceId() != null && !context.getAlarms().isEmpty()) {
            ManagedObjectRepresentation sourceMor = new ManagedObjectRepresentation();
            sourceMor.setId(new GId(context.getSourceId()));

            context.getAlarms().forEach(alarm -> {
                try {
                    c8yAgent.createAlarm("WARNING", alarm, Utils.MAPPER_PROCESSING_ALARM,
                            new DateTime(), sourceMor, tenant);
                } catch (Exception e) {
                    log.warn("{} - Failed to create processing alarm: {}", tenant, e.getMessage());
                }
            });
        }
    }

}