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

package dynamic.mapper.connector.googlepubsub;

import dynamic.mapper.util.TenantLogContext;
import com.google.api.core.ApiFuture;
import com.google.api.gax.core.FixedCredentialsProvider;
import com.google.auth.oauth2.GoogleCredentials;
import com.google.cloud.pubsub.v1.AckReplyConsumer;
import com.google.cloud.pubsub.v1.MessageReceiver;
import com.google.cloud.pubsub.v1.Publisher;
import com.google.cloud.pubsub.v1.Subscriber;
import com.google.protobuf.ByteString;
import com.google.pubsub.v1.ProjectSubscriptionName;
import com.google.pubsub.v1.PubsubMessage;
import com.google.pubsub.v1.TopicName;
import dynamic.mapper.configuration.ConnectorConfiguration;
import dynamic.mapper.connector.core.ConnectorPropertyBuilder;
import dynamic.mapper.connector.core.ConnectorPropertyGroup;
import dynamic.mapper.connector.core.ConnectorPropertyType;
import dynamic.mapper.connector.core.ConnectorSpecification;
import dynamic.mapper.connector.core.ConnectorSpecificationBuilder;
import dynamic.mapper.connector.core.callback.ConnectorMessage;
import dynamic.mapper.connector.core.callback.MessageFailureTracker;
import dynamic.mapper.connector.core.client.AConnectorClient;
import dynamic.mapper.connector.core.client.ConnectorException;
import dynamic.mapper.connector.core.client.ConnectorType;
import dynamic.mapper.connector.core.registry.ConnectorRegistry;
import dynamic.mapper.core.ConnectorClientServices;
import dynamic.mapper.core.ServiceRegistry;
import dynamic.mapper.model.status.ConnectorStatus;
import dynamic.mapper.model.Direction;
import dynamic.mapper.model.Qos;
import dynamic.mapper.processor.ProcessingException;
import dynamic.mapper.processor.inbound.InboundMessageDispatcher;
import dynamic.mapper.model.DynamicMapperRequest;
import dynamic.mapper.processor.runtime.ProcessingContext;
import dynamic.mapper.processor.runtime.ProcessingResultWrapper;
import dynamic.mapper.processor.util.ProcessingResultHelper;
import dynamic.mapper.processor.util.ProcessingResultHelper.AckOutcome;
import lombok.extern.slf4j.Slf4j;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.ConnectException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import com.google.api.gax.rpc.ApiException;
import com.google.api.gax.rpc.StatusCode;

import dynamic.mapper.connector.core.callback.TransportMetadata;

/**
 * Google Cloud Pub/Sub Connector Client.
 * <p>
 * Bidirectional connector that publishes Cumulocity Measurements, Alarms, Events (and, generically,
 * any other API type) to a Google Cloud Pub/Sub topic — e.g. for ingestion into Google's Manufacturing
 * Data Engine (MDE) — and subscribes to an existing Pub/Sub subscription to receive inbound messages.
 * <p>
 * Every published message carries the fixed attributes {@code sourceSystem=cumulocity} and
 * {@code messageType=<measurement|alarm|event|...>} (derived from {@link dynamic.mapper.model.API#toC8yObjectType()})
 * in addition to the mapping-defined JSON body, which is published unchanged as the message data.
 * <p>
 * Inbound consumption requires a pre-created Pub/Sub subscription. The subscription name is
 * configured via the {@code subscriptionId} property. The service account must have
 * {@code roles/pubsub.subscriber} in addition to {@code roles/pubsub.publisher}.
 */
@Slf4j
public class GooglePubSubClient extends AConnectorClient {

    private static final String ATTRIBUTE_SOURCE_SYSTEM = "sourceSystem";
    private static final String ATTRIBUTE_SOURCE_SYSTEM_VALUE = "cumulocity";
    private static final String ATTRIBUTE_MESSAGE_TYPE = "messageType";
    private static final int DEFAULT_PUBLISH_TIMEOUT_SECONDS = 30;
    private static final int MAX_PUBLISHER_CREATE_RETRIES = 3;
    private static final int PUBLISHER_CREATE_RETRY_DELAY_MS = 1000;
    /**
     * The Publisher library defaults to a 600-second total retry timeout, which means a stuck
     * gRPC call silently retries for up to 10 minutes. We cap it at publishTimeoutSeconds + a
     * small buffer so the library gives up around the same time our future.get() times out,
     * allowing publisher.awaitTermination() during disconnect to return quickly.
     */
    private static final int PUBLISHER_RETRY_OVERHEAD_SECONDS = 5;

    protected final Map<String, Publisher> publishers = new ConcurrentHashMap<>();
    protected final Map<String, Subscriber> subscribers = new ConcurrentHashMap<>();
    protected FixedCredentialsProvider credentialsProvider;
    protected String projectId;

    /**
     * Default constructor
     */
    public GooglePubSubClient() {
        this.connectorType = ConnectorType.GOOGLE_PUBSUB;
        this.singleton = false;
        // Pub/Sub gives ack/nack semantics only: ack-before-processing (at-most-once) or
        // ack-after-processing with redelivery on nack (at-least-once). No exactly-once.
        this.supportedQos = Arrays.asList(Qos.AT_MOST_ONCE, Qos.AT_LEAST_ONCE);
        this.connectorSpecification = createConnectorSpecification();
    }

    /**
     * Full constructor with dependencies
     */
    public GooglePubSubClient(ServiceRegistry serviceRegistry,
            ConnectorClientServices services,
            ConnectorRegistry connectorRegistry,
            ConnectorConfiguration connectorConfiguration,
            InboundMessageDispatcher dispatcher,
            String additionalSubscriptionIdTest,
            String tenant) {
        this();
        wireFromRegistry(serviceRegistry, services, connectorRegistry, connectorConfiguration,
                dispatcher, additionalSubscriptionIdTest, tenant);
        initializeManagers();
    }

    @Override
    public boolean initialize() {
        loadConfiguration();

        try {
            projectId = (String) connectorConfiguration.getProperties().get("projectId");
            credentialsProvider = buildCredentialsProvider();

            log.info("{} - Google Pub/Sub connector initialized successfully", tenant);
            if (isConfigValid(connectorConfiguration)) {
                connectionStateManager.updateStatus(ConnectorStatus.CONFIGURED, true, true);
            }
            return true;

        } catch (Exception e) {
            log.error("{} - Error initializing Google Pub/Sub connector: {}", tenant, e.getMessage(), e);
            connectionStateManager.updateStatusWithError(e);
            return false;
        }
    }

    /**
     * Parse credentials for the Pub/Sub client based on the configured auth mode.
     * <ul>
     *   <li>{@code serviceAccountKey} – parse the pasted Service Account JSON key directly.</li>
     *   <li>{@code applicationDefaultCredentials} – parse the pasted ADC JSON (e.g. the file
     *       produced by {@code gcloud auth application-default login}).</li>
     * </ul>
     */
    private FixedCredentialsProvider buildCredentialsProvider() throws IOException {
        String authMode = (String) connectorConfiguration.getProperties()
                .getOrDefault("authMode", "serviceAccountKey");

        String credentialsJson;
        if ("applicationDefaultCredentials".equals(authMode)) {
            credentialsJson = (String) connectorConfiguration.getProperties().get("adcCredentialsJson");
        } else {
            credentialsJson = (String) connectorConfiguration.getProperties().get("serviceAccountKey");
        }

        GoogleCredentials credentials = GoogleCredentials.fromStream(
                new ByteArrayInputStream(credentialsJson.getBytes(StandardCharsets.UTF_8)));
        return FixedCredentialsProvider.create(credentials);
    }

    @Override
    public void connect() {
        if (!beginConnection()) {
            return;
        }

        try {
            log.info("{} - Connecting Google Pub/Sub connector: {}", tenant, connectorName);

            if (!shouldConnect()) {
                log.info("{} - Connector disabled or invalid configuration", tenant);
                return;
            }

            connectionStateManager.updateStatus(ConnectorStatus.CONNECTING, true, true);

            // No persistent connection to open: the Pub/Sub client manages gRPC channels per topic,
            // lazily, on first publish (see getOrCreatePublisher). Just (re-)validate credentials here.
            projectId = (String) connectorConfiguration.getProperties().get("projectId");
            credentialsProvider = buildCredentialsProvider();

            connectionStateManager.setConnected(true);
            connectionStateManager.updateStatus(ConnectorStatus.CONNECTED, true, true);

            if (isConnected()) {
                initializeSubscriptionsAfterConnect();
            }

            log.info("{} - Google Pub/Sub connector connected successfully", tenant);

        } catch (Exception e) {
            log.error("{} - Error connecting Google Pub/Sub connector: {}", tenant, e.getMessage(), e);
            connectionStateManager.updateStatusWithError(e);
            connectionStateManager.setConnected(false);
        } finally {
            endConnection();
        }
    }

    @Override
    public void disconnect() {
        if (!beginDisconnection()) {
            return;
        }

        try {
            log.info("{} - Disconnecting Google Pub/Sub connector", tenant);
            connectionStateManager.updateStatus(ConnectorStatus.DISCONNECTING, true, true);

            publishers.values().forEach(publisher -> {
                try {
                    publisher.shutdown();
                    // Keep well within the 5-second budget that ConnectorRegistry.unregisterClient()
                    // allows for the whole disconnect() call (submitDisconnect().get(5s)).
                    publisher.awaitTermination(3, TimeUnit.SECONDS);
                } catch (Exception e) {
                    log.warn("{} - Error shutting down Pub/Sub publisher: {}", tenant, e.getMessage());
                }
            });
            publishers.clear();

            subscribers.forEach((topic, subscriber) -> stopSubscriberQuietly(subscriber, topic));
            subscribers.clear();

            credentialsProvider = null;
            downByPublish = false;

            connectionStateManager.setConnected(false);
            connectionStateManager.updateStatus(ConnectorStatus.DISCONNECTED, true, true);

            log.info("{} - Google Pub/Sub connector disconnected", tenant);

        } catch (Exception e) {
            log.error("{} - Error during disconnect: {}", tenant, e.getMessage(), e);
        } finally {
            endDisconnection();
        }
    }

    @Override
    protected boolean isPhysicallyConnected() {
        // The Pub/Sub client library manages its own gRPC channels lazily, per topic - there is no
        // single persistent socket to probe, so readiness is approximated by credential state and
        // whether all running subscribers are still in a running/healthy state.
        if (credentialsProvider == null) {
            return false;
        }
        for (Subscriber subscriber : subscribers.values()) {
            if (!subscriber.isRunning()) {
                return false;
            }
        }
        return true;
    }

    @Override
    protected void subscribe(String topic, Qos qos) throws ConnectorException {
        if (!isConnected()) {
            throw new ConnectorException("Google Pub/Sub connector is not connected");
        }

        String subscriptionId = (String) connectorConfiguration.getProperties().get("subscriptionId");
        if (subscriptionId == null || subscriptionId.isEmpty()) {
            throw new ConnectorException(
                    "Google Pub/Sub connector requires 'subscriptionId' configuration for inbound mappings");
        }

        log.debug("{} - Subscribing to Pub/Sub subscription: [{}] for topic: [{}]", tenant, subscriptionId, topic);

        try {
            ProjectSubscriptionName subscriptionName = ProjectSubscriptionName.of(projectId, subscriptionId);

            MessageReceiver receiver = (PubsubMessage message, AckReplyConsumer consumer) ->
                    processPubSubMessage(message, consumer, topic, qos);

            Subscriber subscriber = Subscriber.newBuilder(subscriptionName, receiver)
                    .setCredentialsProvider(credentialsProvider)
                    .build();

            subscriber.startAsync().awaitRunning();

            Subscriber existing = subscribers.put(topic, subscriber);
            if (existing != null) {
                stopSubscriberQuietly(existing, topic);
            }

            log.info("{} - Successfully subscribed to Pub/Sub subscription: [{}] for topic: [{}]",
                    tenant, subscriptionId, topic);
            sendSubscriptionEvents(topic, "Subscribed");

        } catch (Exception e) {
            throw new ConnectorException("Failed to subscribe to Pub/Sub subscription: " + subscriptionId, e);
        }
    }

    @Override
    protected void unsubscribe(String topic) throws ConnectorException {
        log.debug("{} - Unsubscribing from Pub/Sub topic: [{}]", tenant, topic);

        Subscriber subscriber = subscribers.remove(topic);
        if (subscriber != null) {
            stopSubscriberQuietly(subscriber, topic);
        }

        log.info("{} - Successfully unsubscribed from Pub/Sub topic: [{}]", tenant, topic);
        sendSubscriptionEvents(topic, "Unsubscribed");
    }

    /** Pub/Sub message attributes as {@code attribute.<name>} transport metadata, plus the ordering key. */
    static Map<String, String> pubSubMetadata(PubsubMessage message) {
        TransportMetadata metadata =
                new TransportMetadata();
        message.getAttributesMap().forEach((name, value) ->
                metadata.put(TransportMetadata.ATTRIBUTE, name, value));
        if (!message.getOrderingKey().isEmpty()) {
            metadata.put("", "orderingKey", message.getOrderingKey());
        }
        return metadata.build();
    }

    /**
     * Process an inbound Pub/Sub message: build a {@link ConnectorMessage}, dispatch it through the
     * inbound pipeline, and ack or nack based on the result and configured QoS.
     * <ul>
     *   <li>QoS 0 (at-most-once): ack immediately before processing.</li>
     *   <li>QoS &gt; 0 (at-least-once): ack once the pipeline settled the message; nack on a retry-worthy
     *       failure so the message is redelivered, and drop it after {@code maxProcessingAttempts}
     *       failures.</li>
     * </ul>
     * Package-private to allow unit testing without a live Pub/Sub client.
     */
    void processPubSubMessage(PubsubMessage message, AckReplyConsumer consumer,
            String topic, Qos qos) {
        try (TenantLogContext ignored = TenantLogContext.open(tenant)) {
            byte[] payload = message.getData().toByteArray();
            String messageId = message.getMessageId();

            ConnectorMessage connectorMessage = ConnectorMessage.builder()
                    .tenant(tenant)
                    .topic(topic)
                    .sendPayload(true)
                    .connectorIdentifier(connectorIdentifier)
                    .payload(payload)
                    .metadata(pubSubMetadata(message))
                    .build();

            if (serviceConfiguration.getLogPayload()) {
                log.info("{} - INITIAL: Pub/Sub message on topic: [{}], messageId: {}, connector: {}",
                        tenant, topic, messageId, connectorName);
            }

            if (qos == Qos.AT_MOST_ONCE) {
                // Ack immediately — at-most-once delivery
                consumer.ack();
                dispatcher.onMessage(connectorMessage);
                return;
            }

            // At-least-once: ack only after the pipeline settled the message. A retry-worthy failure
            // (server error, timeout, cancellation, exception) nacks so Pub/Sub redelivers; after
            // maxProcessingAttempts failures the message is dropped. Errors a retry would only repeat
            // (client errors, mapping errors without an HTTP status) are acked, as on every other connector.
            MessageFailureTracker tracker = failureTracker();
            AckOutcome outcome;
            try {
                ProcessingResultWrapper<?> result = dispatcher.onMessage(connectorMessage);
                outcome = ProcessingResultHelper.awaitOutcome(result, tenant, topic, log, null);
            } catch (Exception e) {
                log.error("{} - Processing failed for Pub/Sub message: topic=[{}], messageId={}",
                        tenant, topic, messageId, e);
                outcome = AckOutcome.RETRY;
            }
            switch (tracker.settle(messageId, outcome)) {
                case ACK:
                    consumer.ack();
                    break;
                case DROP:
                    log.error("{} - Dropping Pub/Sub message after {} failed attempts: topic=[{}], messageId={}, "
                            + "connector: {}", tenant, tracker.limit(), topic, messageId, connectorIdentifier);
                    consumer.ack();
                    break;
                default:
                    log.warn("{} - Processing did not succeed for Pub/Sub message: topic=[{}], messageId={}, "
                            + "nacking for redelivery", tenant, topic, messageId);
                    // Pub/Sub redelivers a nacked message at once: wait first, or a Cumulocity outage of a few
                    // seconds used up all attempts of the message
                    tracker.awaitRetryDelay(messageId);
                    consumer.nack();
            }
        }
    }

    private volatile MessageFailureTracker failureTracker;

    /** Created on first use: the service configuration is only known once the client is wired. */
    private MessageFailureTracker failureTracker() {
        MessageFailureTracker tracker = failureTracker;
        if (tracker == null) {
            synchronized (this) {
                if (failureTracker == null) {
                    failureTracker = MessageFailureTracker.forConfiguration(this::currentServiceConfiguration);
                }
                tracker = failureTracker;
            }
        }
        return tracker;
    }

    private void stopSubscriberQuietly(Subscriber subscriber, String topic) {
        try {
            subscriber.stopAsync().awaitTerminated(3, TimeUnit.SECONDS);
        } catch (Exception e) {
            log.warn("{} - Error stopping Pub/Sub subscriber for topic: [{}]: {}", tenant, topic, e.getMessage());
        }
    }

    /**
     * Set when a publish found Pub/Sub unreachable and the connector was marked disconnected for it. There is no
     * probe, so the housekeeping tries again after one cycle: the next publish finds out whether it is back.
     */
    private volatile boolean downByPublish;

    /** An unreachable Pub/Sub holds the outbound messages in Cumulocity instead of dropping them. */
    @Override
    public boolean holdsOutboundWhileDisconnected() {
        return true;
    }

    @Override
    protected boolean isReadyToPublish() {
        return credentialsProvider != null && isConnected();
    }

    /**
     * Whether a publish failed because Pub/Sub could not be reached (UNAVAILABLE, DEADLINE_EXCEEDED, a timeout
     * waiting for the result, a refused connection), as opposed to a problem of the message or of the credentials.
     */
    static boolean isPublishUnavailable(Throwable error) {
        Throwable current = error;
        for (int depth = 0; current != null && depth < 10; depth++) {
            if (current instanceof ApiException api) {
                StatusCode.Code code = api.getStatusCode().getCode();
                if (code == StatusCode.Code.UNAVAILABLE
                        || code == StatusCode.Code.DEADLINE_EXCEEDED) {
                    return true;
                }
            }
            if (current instanceof TimeoutException
                    || current instanceof ConnectException
                    || current instanceof UnknownHostException) {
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
        // Not connected: retry the message instead of acknowledging it unpublished
        if (failPublishIfNotConnected(context)) {
            return;
        }

        var requests = context.getRequests();
        if (requests == null || requests.isEmpty()) {
            log.warn("{} - No requests to publish for mapping: {}", tenant, context.getMapping().getName());
            return;
        }

        String defaultTopic = (String) connectorConfiguration.getProperties().get("topicId");
        int publishTimeoutSeconds = ((Number) connectorConfiguration.getProperties()
                .getOrDefault("publishTimeoutSeconds", DEFAULT_PUBLISH_TIMEOUT_SECONDS)).intValue();

        for (int i = 0; i < requests.size(); i++) {
            // Honour pipeline cancellation: if the processing thread was interrupted (e.g. by a
            // pipeline timeout in CustomWebSocketClient), stop publishing remaining messages.
            if (Thread.currentThread().isInterrupted()) {
                log.warn("{} - Thread interrupted, aborting publish loop at message ({}/{}), connector: {}",
                        tenant, i + 1, requests.size(), connectorName);
                Thread.currentThread().interrupt(); // restore interrupt flag
                break;
            }

            DynamicMapperRequest request = requests.get(i);

            if (request == null || (request.getRequest() == null && request.getBinaryPayload() == null)) {
                log.warn("{} - Skipping null request or payload ({}/{})", tenant, i + 1, requests.size());
                continue;
            }

            String topic = resolveTopic(request, context, defaultTopic);

            if (topic == null || topic.isEmpty()) {
                log.warn("{} - No topic specified for request ({}/{}), skipping", tenant, i + 1, requests.size());
                request.setError(new Exception("No publish topic specified"));
                continue;
            }

            String messageType = request.getApi() != null ? request.getApi().toC8yObjectType() : null;

            try {
                Publisher publisher = getOrCreatePublisher(topic);

                byte[] payloadBytes = request.getBinaryPayload() != null
                        ? request.getBinaryPayload()
                        : request.getRequest().getBytes(StandardCharsets.UTF_8);

                PubsubMessage.Builder messageBuilder = PubsubMessage.newBuilder()
                        .setData(ByteString.copyFrom(payloadBytes))
                        .putAttributes(ATTRIBUTE_SOURCE_SYSTEM, ATTRIBUTE_SOURCE_SYSTEM_VALUE);
                if (messageType != null) {
                    messageBuilder.putAttributes(ATTRIBUTE_MESSAGE_TYPE, messageType);
                }

                ApiFuture<String> future = publisher.publish(messageBuilder.build());
                String messageId = future.get(publishTimeoutSeconds, TimeUnit.SECONDS);

                log.debug("{} - Published message ({}/{}): topic={}, messageId={}, messageType={}",
                        tenant, i + 1, requests.size(), topic, messageId, messageType);

                if (context.getMapping().getDebug() || context.getServiceConfiguration().getLogPayload()) {
                    log.info("{} - Published message ({}/{}): topic={}, messageType={}, payload={}",
                            tenant, i + 1, requests.size(), topic, messageType, request.getRequest());
                }

            } catch (InterruptedException e) {
                Thread.currentThread().interrupt(); // restore interrupt flag
                log.warn("{} - Publish interrupted at message ({}/{}), connector: {}", tenant, i + 1, requests.size(), connectorName);
                request.setError(e);
                context.addError(new ProcessingException(
                        "Publish interrupted at message " + (i + 1) + "/" + requests.size(), e));
                break;
            } catch (Exception e) {
                if (isPublishUnavailable(e)) {
                    // Not a problem of the message: retry it, do not count it, and do not acknowledge it. The
                    // connector is not available for now, which pauses the device WebSockets instead of letting
                    // every message wait for its publish timeout. The requests not attempted yet get the same
                    // error, so none of them looks published.
                    log.warn("{} - Pub/Sub not reachable publishing to topic: {} ({}/{}): {}", tenant, topic, i + 1,
                            requests.size(), e.getMessage());
                    downByPublish = true;
                    markUnavailable(e);
                    failPublishUnavailable(context, request, e);
                    for (int rest = i + 1; rest < requests.size(); rest++) {
                        if (requests.get(rest) != null) {
                            failPublishUnavailable(context, requests.get(rest), e);
                        }
                    }
                    break;
                }
                log.error("{} - Error publishing to topic: {} ({}/{})", tenant, topic, i + 1, requests.size(), e);
                request.setError(e);
                context.addError(new ProcessingException(
                        "Failed to publish message " + (i + 1) + "/" + requests.size(), e));
            }
        }
    }

    /**
     * Resolve the Pub/Sub topic for a single request: a mapping's own publish topic takes
     * precedence over the connector's configured default topic.
     * Package-private (not private) so it can be unit tested without a live Pub/Sub client.
     */
    static String resolveTopic(DynamicMapperRequest request, ProcessingContext<?> context, String defaultTopic) {
        String topic = request.getPublishTopic() != null ? request.getPublishTopic() : context.getResolvedPublishTopic();
        return (topic == null || topic.isEmpty()) ? defaultTopic : topic;
    }

    /**
     * Get or create a cached publisher for the given topic, retrying transient creation failures.
     */
    private Publisher getOrCreatePublisher(String topic) throws ConnectorException {
        Publisher publisher = publishers.get(topic);
        if (publisher != null) {
            return publisher;
        }

        Publisher created = retryOperation("Create Pub/Sub publisher for topic: " + topic,
                MAX_PUBLISHER_CREATE_RETRIES, PUBLISHER_CREATE_RETRY_DELAY_MS,
                () -> Publisher.newBuilder(TopicName.of(projectId, topic))
                        .setCredentialsProvider(credentialsProvider)
                        .build());

        Publisher existing = publishers.putIfAbsent(topic, created);
        if (existing != null) {
            created.shutdown();
            return existing;
        }

        return created;
    }

    @Override
    public boolean isConfigValid(ConnectorConfiguration configuration) {
        if (configuration == null) {
            return false;
        }
        return validateSpecifiedProperties(configuration);
    }

    @Override
    public Boolean supportsWildcardInTopic(Direction direction) {
        // Pub/Sub topic names are plain identifiers; there is no MQTT-style wildcard concept.
        return false;
    }

    @Override
    protected void connectorSpecificHousekeeping(String tenant) {
        // No per-publisher health signal is exposed by the Pub/Sub client library to prune on;
        // publishers are recreated on demand in getOrCreatePublisher() if a publish call fails.

        // A publish found Pub/Sub unreachable and marked the connector disconnected. There is nothing to probe, so
        // report it connected again after one cycle: the device WebSockets resume, and the next publish either
        // succeeds or finds it down again and pauses once more.
        if (downByPublish && shouldConnect() && !isConnectInProgress()) {
            downByPublish = false;
            log.info("{} - Retrying Pub/Sub after an unreachable publish, connector: {}", tenant, connectorName);
            connectionStateManager.setConnected(true);
        }
    }

    @Override
    public List<Direction> supportedDirections() {
        return Arrays.asList(Direction.INBOUND, Direction.OUTBOUND);
    }

    /**
     * Create Google Pub/Sub connector specification
     */
    private ConnectorSpecification createConnectorSpecification() {
        return ConnectorSpecificationBuilder
                .create("Google Cloud Pub/Sub", ConnectorType.GOOGLE_PUBSUB)
                .description("Bidirectional connector for Google Cloud Pub/Sub. Publishes outbound Cumulocity data " +
                        "(Measurements, Alarms, Events, ...) to a Pub/Sub topic and subscribes to a Pub/Sub " +
                        "subscription to receive inbound messages. Inbound messages are dispatched through the " +
                        "configured inbound mappings. The service account must have roles/pubsub.publisher for " +
                        "outbound and roles/pubsub.subscriber for inbound usage.")
                .supportedDirections(supportedDirections())

                .property("projectId", ConnectorPropertyBuilder.requiredString()
                        .group(ConnectorPropertyGroup.CONNECTION)
                        .label("Project ID")
                        .order(0)
                        .description("Google Cloud project ID that owns the Pub/Sub topic and subscription"))

                .property("topicId", ConnectorPropertyBuilder.requiredString()
                        .group(ConnectorPropertyGroup.TOPICS)
                        .label("Topic ID")
                        .order(1)
                        .defaultValue("input-messages")
                        .description("Default Pub/Sub topic to publish to (outbound). A mapping's own publish topic, " +
                                "if set, overrides this per request."))

                .property("subscriptionId", ConnectorPropertyBuilder.create(ConnectorPropertyType.STRING_PROPERTY)
                        .group(ConnectorPropertyGroup.SUBSCRIPTION)
                        .label("Subscription ID")
                        .required(false)
                        .order(2)
                        .description("Name of the pre-existing Pub/Sub subscription to consume from (inbound). " +
                                "Required when inbound mappings are configured. The subscription must be created " +
                                "in advance and bound to the inbound topic. " +
                                "The service account needs the roles/pubsub.subscriber role."))

                .property("authMode", ConnectorPropertyBuilder.create(ConnectorPropertyType.OPTION_PROPERTY)
                        .group(ConnectorPropertyGroup.AUTHENTICATION)
                        .label("Authentication mode")
                        .required(true)
                        .order(3)
                        .defaultValue("serviceAccountKey")
                        .optionsWithLabels(
                                "serviceAccountKey", "Service Account Key",
                                "applicationDefaultCredentials", "Application Default Credentials (ADC)")
                        .description("Authentication method used to connect to Google Cloud Pub/Sub."))

                .property("serviceAccountKey", ConnectorPropertyBuilder.create(ConnectorPropertyType.SENSITIVE_STRING_LARGE_PROPERTY)
                        .group(ConnectorPropertyGroup.AUTHENTICATION)
                        .label("Service account key")
                        .required(true)
                        .order(4)
                        .condition("authMode", "serviceAccountKey")
                        .description("Full JSON key of the Google Cloud Service Account used to authenticate " +
                                "against Pub/Sub (requires roles/pubsub.publisher and/or roles/pubsub.subscriber)."))

                .property("adcCredentialsJson", ConnectorPropertyBuilder.create(ConnectorPropertyType.SENSITIVE_STRING_LARGE_PROPERTY)
                        .group(ConnectorPropertyGroup.AUTHENTICATION)
                        .label("ADC credentials JSON")
                        .required(true)
                        .order(5)
                        .condition("authMode", "applicationDefaultCredentials")
                        .description("Contents of the Application Default Credentials JSON file generated by " +
                                "'gcloud auth application-default login' (typically ~/.config/gcloud/application_default_credentials.json)."))

                .property("publishTimeoutSeconds", ConnectorPropertyBuilder.requiredNumeric()
                        .group(ConnectorPropertyGroup.TIMEOUTS)
                        .label("Publish timeout (s)")
                        .order(6)
                        .defaultValue(DEFAULT_PUBLISH_TIMEOUT_SECONDS)
                        .description("How long to wait for a publish acknowledgement before treating the request as failed."))

                .build();
    }
}
