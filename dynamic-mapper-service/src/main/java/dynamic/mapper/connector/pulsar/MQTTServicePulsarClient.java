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

package dynamic.mapper.connector.pulsar;

import dynamic.mapper.connector.core.client.ConnectionTestResult;
import com.cumulocity.microservice.context.credentials.MicroserviceCredentials;

import dynamic.mapper.configuration.ConnectorConfiguration;
import dynamic.mapper.connector.core.ConnectorProperty;
import dynamic.mapper.connector.core.ConnectorPropertyBuilder;
import dynamic.mapper.connector.core.ConnectorPropertyGroup;
import dynamic.mapper.connector.core.ConnectorPropertyType;
import dynamic.mapper.connector.core.ConnectorSpecification;
import dynamic.mapper.connector.core.ConnectorSpecificationBuilder;
import dynamic.mapper.connector.core.client.ConnectorException;
import dynamic.mapper.connector.core.client.ConnectorType;
import dynamic.mapper.connector.core.registry.ConnectorRegistry;
import dynamic.mapper.core.ConnectorClientServices;
import dynamic.mapper.core.ServiceRegistry;
import dynamic.mapper.model.status.ConnectorStatus;
import dynamic.mapper.model.Qos;
import dynamic.mapper.model.Direction;
import dynamic.mapper.processor.inbound.InboundMessageDispatcher;
import dynamic.mapper.connector.mqtt.SparkplugCertificateManager;
import dynamic.mapper.model.DynamicMapperRequest;
import dynamic.mapper.processor.runtime.ProcessingContext;
import dynamic.mapper.util.TenantLogContext;
import lombok.extern.slf4j.Slf4j;

import org.apache.commons.lang3.StringUtils;
import org.apache.pulsar.client.api.AuthenticationFactory;
import org.apache.pulsar.client.api.ClientBuilder;
import org.apache.pulsar.client.api.Consumer;
import org.apache.pulsar.client.api.ConsumerEventListener;
import org.apache.pulsar.client.api.Producer;
import org.apache.pulsar.client.api.PulsarClient;
import org.apache.pulsar.client.api.PulsarClientException;
import org.apache.pulsar.client.api.SubscriptionType;
import org.apache.pulsar.client.api.PulsarClientException.UnsupportedAuthenticationException;
import org.apache.pulsar.client.impl.MultiplierRedeliveryBackoff;

import java.nio.charset.StandardCharsets;
import java.text.MessageFormat;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;

import org.slf4j.LoggerFactory;

import dynamic.mapper.processor.ConnectorNotConnectedException;

/**
 * Cumulocity MQTT Service Pulsar Connector.
 * Connects to Cumulocity MQTT Service using Pulsar protocol with device
 * isolation.
 * Uses two topics: to-device (outbound) and from-device (inbound).
 */
@Slf4j
public class MQTTServicePulsarClient extends PulsarConnectorClient {

    // Pulsar message properties
    public static final String PULSAR_PROPERTY_TOPIC = "topic";
    public static final String PULSAR_PROPERTY_CHANNEL = "channel";
    public static final String PULSAR_PROPERTY_CLIENT_ID = "clientID";
    /**
     * Set by the MQTT Service on the message it publishes when a device that connected with a will message
     * disconnects unexpectedly. Absent on every other message.
     */
    public static final String PULSAR_PROPERTY_LAST_WILL_MESSAGE = "tx.lastWillMessage";

    // Topic names
    public static final String PULSAR_TOWARDS_DEVICE_TOPIC = "to-device";
    public static final String PULSAR_TOWARDS_PLATFORM_TOPIC = "from-device";
    public static final String PULSAR_NAMESPACE = "mqtt";

    private static final int DEFAULT_CONNECTION_TIMEOUT = 30;
    private static final int DEFAULT_OPERATION_TIMEOUT = 30;
    private static final int DEFAULT_KEEP_ALIVE = 30;
    private static final int DEFAULT_NEGATIVE_ACK_DELAY = 60;

    // Cumulocity-specific consumer and producer
    private Consumer<byte[]> platformConsumer;
    /** Set when housekeeping saw the platform consumer disconnected; cleared (and logged) when it is connected again. */
    private volatile boolean platformConsumerLost;
    private Producer<byte[]> deviceProducer;
    /** Housekeeping cycles in a row in which {@link #deviceProducer} was not connected. Housekeeping thread only. */
    private int deviceProducerDownCycles;
    private static final int DEVICE_PRODUCER_RECREATE_AFTER_CYCLES = 3;
    // Guards all check-then-recreate sequences on platformConsumer/deviceProducer: without it,
    // concurrent callers (e.g. two publishMEAO() calls racing to recreate a disconnected
    // deviceProducer, or a housekeeping-triggered resubscribe racing a connect-triggered one)
    // could each independently decide to recreate the resource, leaking the loser's instance.
    // A ReentrantLock (not `synchronized`) since it's held across blocking Pulsar client calls.
    private final ReentrantLock pulsarChannelLock = new ReentrantLock();

    private String towardsDeviceTopic;
    private String towardsPlatformTopic;

    private MQTTServicePulsarCallback mqttServiceCallback;

    /**
     * Default constructor
     */
    public MQTTServicePulsarClient() {
        super();
        this.connectorType = ConnectorType.CUMULOCITY_MQTT_SERVICE_PULSAR;
        this.singleton = true;
        // Cumulocity MQTT Service implements MQTT QoS 0 and 1 only — QoS 2 is not supported by
        // the service (https://cumulocity.com/docs/device-integration/mqtt-service/), so
        // EXACTLY_ONCE is clamped to AT_LEAST_ONCE.
        this.supportedQos = Arrays.asList(Qos.AT_MOST_ONCE, Qos.AT_LEAST_ONCE);
        this.connectorSpecification = createConnectorSpecification();
    }

    /**
     * Full constructor with dependencies
     */
    public MQTTServicePulsarClient(ServiceRegistry serviceRegistry,
            ConnectorClientServices services,
            ConnectorRegistry connectorRegistry,
            ConnectorConfiguration connectorConfiguration,
            InboundMessageDispatcher dispatcher,
            String additionalSubscriptionIdTest,
            String tenant) {
        this();
        wireFromRegistry(serviceRegistry, services, connectorRegistry, connectorConfiguration,
                dispatcher, additionalSubscriptionIdTest, tenant);

        // Configure for Cumulocity internal
        configureCumulocityMqttService();

        // Initialize managers
        initializeManagers();
    }

    /**
     * The platform's /etc/&lt;service&gt;-logging.xml pins org.apache.pulsar.client to ERROR after Spring
     * has applied logging.level.*, so neither logback-spring.xml nor application properties can
     * raise it. WARN keeps connection problems visible without the INFO client/consumer/producer
     * config dumps.
     */
    private static void enablePulsarClientWarnLogging() {
        if (LoggerFactory.getLogger("org.apache.pulsar.client") instanceof ch.qos.logback.classic.Logger pulsarLogger) {
            pulsarLogger.setLevel(ch.qos.logback.classic.Level.WARN);
        }
    }

    /**
     * Configure for Cumulocity internal MQTT Service
     */
    private void configureCumulocityMqttService() {
        Map<String, ConnectorProperty> props = connectorSpecification.getProperties();

        // Set service URL
        String serviceUrl = serviceRegistry.getMqttServicePulsarUrl();
        props.put("serviceUrl",
                new ConnectorProperty(null, true, 0, ConnectorPropertyType.STRING_PROPERTY,
                        true, true, serviceUrl, null, null));

        // Set authentication
        props.put("authenticationMethod",
                new ConnectorProperty(null, true, 5, ConnectorPropertyType.SENSITIVE_STRING_PROPERTY,
                        true, true, "basic", null, null));

        MicroserviceCredentials credentials = serviceRegistry.getMicroserviceCredential(tenant);
        String authParams = MessageFormat.format(
                "'{'\"userId\":\"{0}/{1}\",\"password\":\"{2}\"'}'",
                tenant, credentials.getUsername(), credentials.getPassword());

        props.put("authenticationParams",
                new ConnectorProperty(null, true, 6, ConnectorPropertyType.SENSITIVE_STRING_PROPERTY,
                        true, true, authParams, null, null));

        // Set tenant and namespace
        props.put("pulsarTenant",
                new ConnectorProperty(null, true, 13, ConnectorPropertyType.STRING_PROPERTY,
                        true, true, tenant, null, null));

        props.put("pulsarNamespace",
                new ConnectorProperty(null, true, 14, ConnectorPropertyType.STRING_PROPERTY,
                        true, true, PULSAR_NAMESPACE, null, null));

        log.info("{} - Configured MQTT Service Pulsar connector for Cumulocity internal use", tenant);
    }

    private ClientBuilder newClientBuilder() throws PulsarClientException {
        String serviceUrl = (String) connectorConfiguration.getProperties().get("serviceUrl");
        Boolean enableTls = (Boolean) connectorConfiguration.getProperties().getOrDefault("enableTls", false);
        String authMethod = (String) connectorConfiguration.getProperties()
                .getOrDefault("authenticationMethod", "basic");
        String authParams = (String) connectorConfiguration.getProperties().get("authenticationParams");
        Integer connectionTimeout = (Integer) connectorConfiguration.getProperties()
                .getOrDefault("connectionTimeoutSeconds", DEFAULT_CONNECTION_TIMEOUT);
        Integer operationTimeout = (Integer) connectorConfiguration.getProperties()
                .getOrDefault("operationTimeoutSeconds", DEFAULT_OPERATION_TIMEOUT);
        Integer keepAlive = (Integer) connectorConfiguration.getProperties()
                .getOrDefault("keepAliveIntervalSeconds", DEFAULT_KEEP_ALIVE);

        String finalServiceUrl = adjustServiceUrlForTls(serviceUrl, enableTls);

        ClientBuilder clientBuilder = PulsarClient.builder()
                .serviceUrl(finalServiceUrl)
                .connectionTimeout(connectionTimeout, TimeUnit.SECONDS)
                .operationTimeout(operationTimeout, TimeUnit.SECONDS)
                .keepAliveInterval(keepAlive, TimeUnit.SECONDS)
                .enableBusyWait(false)
                .maxNumberOfRejectedRequestPerConnection(0);

        configureAuthentication(clientBuilder, authMethod, authParams);
        return clientBuilder;
    }

    @Override
    public boolean supportsConnectionTest() {
        return true;
    }

    /**
     * Builds a throwaway client and does a topic lookup, which forces the connection and
     * authentication without subscribing or producing (no effect on the live consumer's subscription).
     * An authorization error on the probe topic still proves the credentials were accepted.
     */
    @Override
    public ConnectionTestResult testConnection() {
        // This client's own specification holds the real URL and the tenant's credentials; the configuration it was
        // given may still carry the registry's generic defaults. Apply them as loadConfiguration() does.
        connectorConfiguration.copyPredefinedValues(getConnectorSpecification());
        try (PulsarClient probe = newClientBuilder().build()) {
            probe.getPartitionsForTopic(String.format("persistent://%s/%s/%s", tenant,
                    connectorConfiguration.getProperties().getOrDefault("pulsarNamespace", PULSAR_NAMESPACE), PULSAR_TOWARDS_PLATFORM_TOPIC)).get(15, TimeUnit.SECONDS);
            return ConnectionTestResult.ok("Connected to Pulsar", null);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            if (cause instanceof PulsarClientException.AuthenticationException) {
                return ConnectionTestResult.failed("Authentication failed: " + cause.getMessage(), null);
            }
            if (cause instanceof PulsarClientException.AuthorizationException) {
                return ConnectionTestResult.ok(
                        "Connected and authenticated (not authorized for the probe topic, which is expected)", null);
            }
            return ConnectionTestResult.failed("Connection failed: " + cause.getMessage(), null);
        } catch (TimeoutException e) {
            return ConnectionTestResult.failed("Connection timed out", null);
        } catch (Exception e) {
            return ConnectionTestResult.failed("Connection failed: " + e.getMessage(), null);
        }
    }

    @Override
    public boolean initialize() {
        loadConfiguration();
        enablePulsarClientWarnLogging();

        try {
            // Build Pulsar client
            ClientBuilder clientBuilder = newClientBuilder();

            try {
                pulsarClient = clientBuilder.build();
                log.info("{} - MQTT Service Pulsar client created successfully", tenant);
                if (isConfigValid(connectorConfiguration)) {
                    connectionStateManager.updateStatus(ConnectorStatus.CONFIGURED, true, true);
                }
            } catch (Exception e) {
                Throwable current = e;
                while (current != null) {
                    if (current instanceof PulsarClientException.FeatureNotSupportedException &&
                            current.getMessage() != null &&
                            current.getMessage().contains("PIP-344")) {
                        log.error("{} - Broker doesn't support PIP-344. Please upgrade Pulsar broker to 2.11.0+", tenant);
                        return false;
                    }
                    current = current.getCause();
                }
                throw e;
            }

            // Create callback
            mqttServiceCallback = new MQTTServicePulsarCallback(
                    tenant,
                    serviceRegistry,
                    dispatcher,
                    connectorIdentifier,
                    connectorName);

            // Build topic names
            String namespace = (String) connectorConfiguration.getProperties()
                    .getOrDefault("pulsarNamespace", PULSAR_NAMESPACE);
            towardsPlatformTopic = String.format("persistent://%s/%s/%s",
                    tenant, namespace, PULSAR_TOWARDS_PLATFORM_TOPIC);
            towardsDeviceTopic = String.format("persistent://%s/%s/%s",
                    tenant, namespace, PULSAR_TOWARDS_DEVICE_TOPIC);

            log.info("{} - MQTT Service Pulsar connector initialized", tenant);
            log.info("{} - Platform topic: {}", tenant, towardsPlatformTopic);
            log.info("{} - Device topic: {}", tenant, towardsDeviceTopic);

            return true;

        } catch (Exception e) {
            log.error("{} - Error initializing MQTT Service Pulsar connector: {}", tenant, e.getMessage(), e);
            connectionStateManager.updateStatusWithError(e);
            return false;
        }
    }


    @SuppressWarnings("BusyWait")
    private void connectWithRetry() {
        int maxAttempts = 10;
        int attempt = 0;
        int delay = 0;
        int delayStep = 10000;

        while (attempt < maxAttempts && !isConnected() && shouldConnect()) {
            // Do not have a delay on first start, then for each attempt +10s
            if (attempt > 0) {
                delay = delay + delayStep;
                log.info("{} - Pulsar Connection Attempt {} with delay {}", tenant, attempt, delay);
                try {
                    Thread.sleep(delay);  // Intentional sleep for retry backoff
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException(e);
                }
            }
            if (Thread.currentThread().isInterrupted()) {
                return;
            }

            try {
                connectionStateManager.updateStatus(ConnectorStatus.CONNECTING, true, true);

                // Subscribe to platform topic (inbound)
                subscribeToTowardsPlatformTopic();

                // Create producer for device topic (outbound)
                createTowardsDeviceProducer();

                // Verify connection
                boolean consumerConnected = platformConsumer != null && platformConsumer.isConnected();
                boolean producerConnected = deviceProducer != null && deviceProducer.isConnected();

                if (!consumerConnected || !producerConnected) {
                    throw new ConnectorException(
                            String.format("Connection incomplete - consumer: %s, producer: %s",
                                    consumerConnected, producerConnected));
                }

                // Now set connected state
                connectionStateManager.setConnected(true);
                connectionStateManager.updateStatus(ConnectorStatus.CONNECTED, true, true);

                log.info("{} - MQTT Service Pulsar connector connected successfully (consumer: {}, producer: {})",
                        tenant, consumerConnected, producerConnected);

                // Initialize subscriptions after successful connection
                if (isConnected()) {
                    initializeSubscriptionsAfterConnect();
                }
                attempt++;
            } catch (Exception e) {
                if (serviceConfiguration.getLogConnectorErrorInBackend())
                    log.error("{} - Error connecting MQTT Service Pulsar connector: {}", tenant, e.getMessage(), e);
                else
                    log.error("{} - Error connecting MQTT Service Pulsar connector: {}", tenant, e.getMessage(), e);
                // setConnected() before updateStatusWithError(): the reverse order let a
                // blank DISCONNECTED event (fired by setConnected's own transition detection)
                // immediately supersede the FAILED event carrying the actual error message.
                connectionStateManager.setConnected(false);
                connectionStateManager.updateStatusWithError(e);
                attempt++;
                // Cleanup on failure
                cleanupOnConnectionFailure();
            }
        }
    }

    private void cleanupOnConnectionFailure() {
        pulsarChannelLock.lock();
        try {
            if (platformConsumer != null) {
                try {
                    platformConsumer.close();
                } catch (Exception e) {
                    log.debug("{} - Error closing consumer during cleanup", tenant);
                }
                platformConsumer = null;
            }

            if (deviceProducer != null) {
                try {
                    deviceProducer.close();
                } catch (Exception e) {
                    log.debug("{} - Error closing producer during cleanup", tenant);
                }
                deviceProducer = null;
            }
        } finally {
            pulsarChannelLock.unlock();
        }
    }

    /**
     * Subscribe to platform topic for inbound messages
     */
    private void subscribeToTowardsPlatformTopic() throws PulsarClientException {
        pulsarChannelLock.lock();
        try {
            if (platformConsumer != null) {
                log.warn("{} - Platform consumer already exists, closing existing", tenant);
                platformConsumer.close();
            }

            String subscriptionName = getSubscriptionName(connectorIdentifier, additionalSubscriptionIdTest);
            int negativeAckRedeliveryDelay = (Integer) connectorConfiguration.getProperties()
                    .getOrDefault("negativeAckRedeliveryDelay", DEFAULT_NEGATIVE_ACK_DELAY)*1000;

            // Try multiple subscription strategies

            // Strategy 1: Standard subscription
            try {
                platformConsumer = pulsarClient.newConsumer()
                        .topic(towardsPlatformTopic)
                        .subscriptionName(subscriptionName)
                        .autoUpdatePartitions(false)
                        // Prevents a default exclusive consumer blocking other instances during restart
                        .subscriptionType(SubscriptionType.Failover)
                        .negativeAckRedeliveryBackoff(MultiplierRedeliveryBackoff.builder()
                                .minDelayMs(negativeAckRedeliveryDelay)
                                .maxDelayMs(negativeAckRedeliveryDelay * 10L)
                                .multiplier(2)
                                .build())
                        .messageListener(mqttServiceCallback)
                        .consumerEventListener(platformConsumerEvents())
                        .subscribe();

                log.info("{} - Subscribed to platform topic: [{}], subscription: [{}]",
                        tenant, towardsPlatformTopic, subscriptionName);
                return;

            } catch (PulsarClientException e) {
                log.warn("{} - Standard subscription failed (PIP-344), trying async", tenant);
            }

            // Strategy 2: Async subscription
            try {
                platformConsumer = pulsarClient.newConsumer()
                        .topic(towardsPlatformTopic)
                        .subscriptionName(subscriptionName)
                        .autoUpdatePartitions(false)
                        .messageListener(mqttServiceCallback)
                        .consumerEventListener(platformConsumerEvents())
                        .subscriptionType(SubscriptionType.Failover)
                        .negativeAckRedeliveryBackoff(MultiplierRedeliveryBackoff.builder()
                                .minDelayMs(negativeAckRedeliveryDelay)
                                .maxDelayMs(negativeAckRedeliveryDelay * 10L)
                                .multiplier(2)
                                .build())
                        .subscribeAsync()
                        .get(30, TimeUnit.SECONDS);

                log.info("{} - Subscribed to platform topic via async: [{}], subscription: [{}]",
                        tenant, towardsPlatformTopic, subscriptionName);
                return;

            } catch (Exception e) {
                log.warn("{} - Async subscription failed, trying basic", tenant);
            }

            // Strategy 3: Basic subscription
            try {
                platformConsumer = pulsarClient.newConsumer()
                        .topic(towardsPlatformTopic)
                        .subscriptionName(subscriptionName)
                        .messageListener(mqttServiceCallback)
                        .consumerEventListener(platformConsumerEvents())
                        .subscriptionType(SubscriptionType.Failover)
                        .negativeAckRedeliveryBackoff(MultiplierRedeliveryBackoff.builder()
                                .minDelayMs(negativeAckRedeliveryDelay)
                                .maxDelayMs(negativeAckRedeliveryDelay * 10L)
                                .multiplier(2)
                                .build())
                        .subscribeAsync()
                        .get(30, TimeUnit.SECONDS);

                log.info("{} - Subscribed to platform topic via basic async: [{}], subscription: [{}]",
                        tenant, towardsPlatformTopic, subscriptionName);

            } catch (Exception e) {
                log.error("{} - All subscription strategies failed for platform topic", tenant);
                throw new PulsarClientException(
                        "Failed to subscribe after trying multiple strategies. Last error: " + e.getMessage(), e);
            }
        } finally {
            pulsarChannelLock.unlock();
        }
    }

    /**
     * Reports which instance of the failover subscription is the active consumer. Pulsar calls it on its own threads,
     * which carry no tenant, so the lines are logged inside the tenant's log context: that is what puts them into the
     * tenant's service log (the client library's own lines on those threads are unattributed and never reach a tenant).
     */
    private ConsumerEventListener platformConsumerEvents() {
        return new ConsumerEventListener() {
            @Override
            public void becameActive(Consumer<?> consumer, int partitionId) {
                TenantLogContext.run(tenant, () -> log.info(
                        "{} - MQTT Service consumer is now the active consumer of [{}] (partition {}), connector: {}",
                        tenant, towardsPlatformTopic, partitionId, connectorName));
            }

            @Override
            public void becameInactive(Consumer<?> consumer, int partitionId) {
                TenantLogContext.run(tenant, () -> log.info(
                        "{} - MQTT Service consumer is no longer the active consumer of [{}] (partition {}): another instance took over, connector: {}",
                        tenant, towardsPlatformTopic, partitionId, connectorName));
            }
        };
    }

    /**
     * Create producer for device topic
     */
    private void createTowardsDeviceProducer() throws PulsarClientException {
        pulsarChannelLock.lock();
        try {
            if (deviceProducer != null) {
                log.warn("{} - Device producer already exists, closing existing", tenant);
                deviceProducer.close();
            }

            deviceProducer = pulsarClient.newProducer()
                    .topic(towardsDeviceTopic)
                    // Same as the consumer: the periodic partition lookup uses PIP-344, which this
                    // broker rejects (FeatureNotSupportedException logged every interval).
                    .autoUpdatePartitions(false)
                    .create();

            log.info("{} - Created producer for device topic: [{}]", tenant, towardsDeviceTopic);
        } finally {
            pulsarChannelLock.unlock();
        }
    }

    @Override
    protected void subscribe(String topic, Qos qos) throws ConnectorException {
        // MQTT Service handles subscriptions via platform topic
        log.debug("{} - MQTT Service subscription for topic: [{}], QoS: {} - handled by platform topic",
                tenant, topic, qos);
        sendSubscriptionEvents(topic, "Subscribed");

        log.info("{} - Subscription registered for topic: [{}] - messages via platform topic",
                tenant, topic);
    }

    @Override
    protected void unsubscribe(String topic) throws ConnectorException {
        // MQTT Service handles unsubscriptions via platform topic
        log.debug("{} - MQTT Service unsubscription for topic: [{}] - handled by platform topic", tenant, topic);
        sendSubscriptionEvents(topic, "Unsubscribed");

        log.info("{} - Unsubscription registered for topic: [{}]", tenant, topic);
    }


    /**
     * Adjust service URL for TLS
     */
    private String adjustServiceUrlForTls(String originalUrl, Boolean enableTls) {
        if (enableTls != null && enableTls) {
            if (originalUrl.startsWith("pulsar://")) {
                return originalUrl.replace("pulsar://", "pulsar+ssl://");
            }
        } else {
            if (originalUrl.startsWith("pulsar+ssl://")) {
                return originalUrl.replace("pulsar+ssl://", "pulsar://");
            }
        }
        return originalUrl;
    }

    /**
     * Configures authentication based on method
     *
     * @param clientBuilder the Pulsar client builder
     * @param authMethod the authentication method (token, oauth2, tls, basic, none)
     * @param authParams the authentication parameters
     * @throws UnsupportedAuthenticationException if authentication method is not supported
     */
    protected void configureAuthentication(ClientBuilder clientBuilder, String authMethod, String authParams)
            throws UnsupportedAuthenticationException {
        if (!"none".equals(authMethod) && !StringUtils.isEmpty(authParams)) {
            switch (authMethod) {
                case "token":
                    clientBuilder.authentication(AuthenticationFactory.token(authParams));
                    log.debug("{} - Using token authentication", tenant);
                    break;
                case "oauth2":
                    clientBuilder.authentication(
                            AuthenticationFactory.create(
                                    "org.apache.pulsar.client.impl.auth.oauth2.AuthenticationOAuth2",
                                    authParams));
                    log.debug("{} - Using OAuth2 authentication", tenant);
                    break;
                case "tls":
                    clientBuilder.authentication(
                            AuthenticationFactory.create(
                                    "org.apache.pulsar.client.impl.auth.AuthenticationTls",
                                    authParams));
                    log.debug("{} - Using TLS authentication", tenant);
                    break;
                case "basic":
                    clientBuilder.authentication(
                            AuthenticationFactory.create(
                                    "org.apache.pulsar.client.impl.auth.AuthenticationBasic",
                                    authParams));
                    log.debug("{} - Using basic authentication", tenant);
                    break;
                default:
                    log.warn("{} - Unknown authentication method: {}", tenant, authMethod);
                    break;
            }
        }
    }

    /**
     * Delete resources permanently - called only when connector is being deleted,
     * not just disconnected
     * This removes the subscription from the broker by calling unsubscribe()
     * If the consumer is already closed, it will temporarily reconnect to perform
     * the unsubscribe
     */
    @Override
    public void deleteResources() {
        if (towardsPlatformTopic == null) {
            log.debug("{} - No platform topic configured, skipping subscription deletion", tenant);
            return;
        }

        String subscriptionName = getSubscriptionName(connectorIdentifier, additionalSubscriptionIdTest);
        Consumer<byte[]> tempConsumer = null;
        boolean createdTempConsumer = false;

        try {
            // Check if we can use the existing consumer
            if (platformConsumer != null && platformConsumer.isConnected()) {
                tempConsumer = platformConsumer;
                log.debug("{} - Using existing connected consumer to unsubscribe", tenant);
            } else {
                // Consumer is closed, need to create a temporary one just for unsubscribing
                log.info("{} - Consumer not connected, creating temporary consumer to unsubscribe from [{}]",
                        tenant, subscriptionName);

                try {
                    // Check if we have a valid Pulsar client
                    if (pulsarClient == null || pulsarClient.isClosed()) {
                        log.warn("{} - Pulsar client not available, cannot unsubscribe from [{}]",
                                tenant, subscriptionName);
                        return;
                    }

                    // Create temporary consumer with the same subscription name
                    tempConsumer = pulsarClient.newConsumer()
                            .topic(towardsPlatformTopic)
                            .subscriptionName(subscriptionName)
                            .subscribe();
                    createdTempConsumer = true;
                    log.debug("{} - Created temporary consumer for unsubscribe", tenant);
                } catch (Exception e) {
                    log.warn("{} - Could not create temporary consumer to unsubscribe [{}]: {}",
                            tenant, subscriptionName, e.getMessage());
                    return; // Can't unsubscribe without a consumer
                }
            }

            // Now unsubscribe using the consumer (either existing or temporary)
            if (tempConsumer != null) {
                try {
                    tempConsumer.unsubscribe();
                    log.info("{} - Successfully unsubscribed from Pulsar subscription [{}] on topic [{}]",
                            tenant, subscriptionName, towardsPlatformTopic);
                } catch (PulsarClientException e) {
                    log.warn("{} - Could not unsubscribe from Pulsar subscription [{}]: {}",
                            tenant, subscriptionName, e.getMessage());
                }
            }
        } catch (Exception e) {
            log.error("{} - Exception deleting Pulsar subscription [{}]", tenant, subscriptionName, e);
        } finally {
            // Clean up temporary consumer if we created one
            if (createdTempConsumer && tempConsumer != null) {
                try {
                    tempConsumer.close();
                    log.debug("{} - Closed temporary consumer", tenant);
                } catch (Exception e) {
                    log.debug("{} - Error closing temporary consumer: {}", tenant, e.getMessage());
                }
            }
        }
    }

    @Override
    protected boolean isPhysicallyConnected() {
        boolean clientConnected = pulsarClient != null && !pulsarClient.isClosed();
        boolean consumerConnected = platformConsumer != null && platformConsumer.isConnected();
        boolean producerConnected = deviceProducer != null && deviceProducer.isConnected();

        boolean fullyConnected = clientConnected && consumerConnected && producerConnected;

        // Sync connection state with manager
        if (fullyConnected != connectionStateManager.isConnected()) {
            connectionStateManager.setConnected(fullyConnected);
        }

        return fullyConnected;
    }

    @Override
    public void publishMEAO(ProcessingContext<?> context) {
        if (pulsarClient == null || pulsarClient.isClosed()) {
            log.warn("{} - Pulsar client is closed, attempting reconnect", tenant);
            reconnect();
            // Retry the message instead of acknowledging it unpublished
            failAllRequestsUnavailable(context, new ConnectorNotConnectedException(connectorName));
            return;
        }

        // NOTE on layering: this connector does not perform an MQTT PUBLISH — it produces to
        // the Pulsar topic persistent://<tenant>/mqtt/to-device, and MQTT Service relays from
        // there to the device. So this QoS selects the *Pulsar producer* send mode
        // (AT_MOST_ONCE -> fire-and-forget sendAsync, higher -> awaited send); the MQTT QoS the
        // device finally sees is decided by MQTT Service and capped by the device's own
        // SUBSCRIBE QoS. Honour the mapping's setting rather than hard-coding AT_LEAST_ONCE, so
        // a mapping that opted into at-most-once does not pay for a synchronous, acknowledged
        // send. EXACTLY_ONCE is clamped to AT_LEAST_ONCE by supportedQos.
        Qos qos = effectivePublishQos(context);

        // Every request of the context is produced. This used to produce only the last one
        // (context.getCurrentRequest()), so a mapping that generated several requests had all but one acknowledged
        // and lost, with no error. A request's own topic wins over the context's, as on the other connectors.
        forEachPublishable(context, item -> {
            // Check/recreate producer if needed. The whole decision is made under
            // pulsarChannelLock (createTowardsDeviceProducer() already does its own
            // check-close-create under the same lock) so that two concurrent publishMEAO()
            // calls racing on a disconnected producer can't each independently recreate it,
            // leaking the loser's instance. The producer reference is captured while still
            // holding the lock so the actual send below always uses the instance that was just
            // verified/created, not a possibly-stale re-read of the field.
            Producer<byte[]> producerToUse;
            pulsarChannelLock.lock();
            try {
                if (deviceProducer == null || !deviceProducer.isConnected()) {
                    log.warn("{} - Device producer disconnected, recreating", tenant);
                    createTowardsDeviceProducer();
                }
                producerToUse = deviceProducer;
            } finally {
                pulsarChannelLock.unlock();
            }

            sendMessageToDevice(producerToUse, item.payload(), item.topic(), qos, context);
        });
    }

    /**
     * This connector keeps its own connection state (see {@link #isPhysicallyConnected()}, which sets it from the
     * client, the consumer and the producer), so a failed publish must not flip it: the next check would flip it back.
     */
    @Override
    protected void onBrokerUnavailable(Throwable error) {
    }

    /**
     * Send message to device with topic as property
     */
    private void sendMessageToDevice(Producer<byte[]> producer, byte[] payloadBytes, String mqttTopic,
            Qos qos, ProcessingContext<?> context) throws PulsarClientException {

        if (qos == Qos.AT_MOST_ONCE) {
            producer.newMessage()
                    .value(payloadBytes)
                    .property(PULSAR_PROPERTY_TOPIC, mqttTopic)
                    .key(mqttTopic)
                    .sendAsync()
                    .exceptionally(throwable -> {
                        log.debug("{} - AT_MOST_ONCE send failed (expected): {}",
                                tenant, throwable.getMessage());
                        return null;
                    });
        } else {
            producer.newMessage()
                    .value(payloadBytes)
                    .property(PULSAR_PROPERTY_TOPIC, mqttTopic)
                    .key(mqttTopic)
                    .send();
        }

        if (context.getMapping().getDebug() || serviceConfiguration.getLogPayload()) {
            log.info("{} - OUTBOUND SEND: connector={}, topic={}, qos={}, payload={}",
                    tenant, getConnectorName(), mqttTopic, qos, new String(payloadBytes, StandardCharsets.UTF_8));
        }
    }

    @Override
    protected void connectorSpecificHousekeeping(String tenant) {
        // Check consumer and producer health. deviceProducer is self-healing (publishMEAO()
        // recreates it lazily on the next publish), but platformConsumer has no equivalent
        // lazy-recreate path — without this, a dropped subscription (e.g. broker-side fencing)
        // would otherwise silently stop all inbound device->platform traffic forever, since
        // nothing else ever calls subscribeToTowardsPlatformTopic() again outside of connect().
        // Pulsar reconnects a dropped connection by itself and reports it only in its own (unattributed) log lines, so
        // the tenant is told here, on the transition.
        if (platformConsumer != null && platformConsumer.isConnected() && platformConsumerLost) {
            platformConsumerLost = false;
            log.info("{} - Platform consumer connection restored, connector: {}", tenant, connectorName);
        }
        if (platformConsumer != null && !platformConsumer.isConnected()
                && pulsarClient != null && !pulsarClient.isClosed() && shouldConnect()) {
            platformConsumerLost = true;
            log.warn("{} - Platform consumer disconnected, attempting to resubscribe", tenant);
            try {
                subscribeToTowardsPlatformTopic();
                platformConsumerLost = false;
                log.info("{} - Platform consumer resubscribed successfully", tenant);
            } catch (Exception e) {
                log.error("{} - Failed to resubscribe platform consumer, will retry next housekeeping cycle: {}",
                        tenant, e.getMessage(), e);
            }
        }

        // Outbound notifications are held while this connector is disconnected (see
        // holdsOutboundWhileDisconnected()), so nothing publishes and the lazy recreate in publishMEAO() would
        // never run. The Pulsar client reconnects a producer that merely lost its connection by itself, so
        // only a producer that stays disconnected for several cycles is replaced.
        if (deviceProducer != null && !deviceProducer.isConnected()) {
            deviceProducerDownCycles++;
            if (deviceProducerDownCycles >= DEVICE_PRODUCER_RECREATE_AFTER_CYCLES
                    && pulsarClient != null && !pulsarClient.isClosed() && shouldConnect()) {
                log.warn("{} - Device producer disconnected for {} housekeeping cycles, recreating", tenant,
                        deviceProducerDownCycles);
                pulsarChannelLock.lock();
                try {
                    if (deviceProducer == null || !deviceProducer.isConnected()) {
                        createTowardsDeviceProducer();
                    }
                } catch (Exception e) {
                    log.warn("{} - Failed to recreate device producer, will retry next housekeeping cycle: {}",
                            tenant, e.getMessage());
                } finally {
                    pulsarChannelLock.unlock();
                }
            } else {
                log.warn("{} - Device producer disconnected, will reconnect on next publish", tenant);
            }
        } else {
            deviceProducerDownCycles = 0;
        }

        // isConnected() only calls isPhysicallyConnected() while the state is connected, so once the state is
        // disconnected nothing marks it connected again. Let it sync the state when consumer and producer are
        // back, otherwise the held outbound notifications are never released.
        if (shouldConnect() && !connectionStateManager.isConnected()) {
            isPhysicallyConnected();
        }
    }

    @Override
    public boolean holdsOutboundWhileDisconnected() {
        return true;
    }

    /**
     * Generate subscription name
     */
    private static String getSubscriptionName(String identifier, String suffix) {
        return "CUMULOCITY_MQTT_SERVICE_PULSAR_" + identifier +
                (suffix != null ? suffix : "");
    }

    @Override
    public Boolean supportsWildcardInTopic(Direction direction) {
        // Fallback defaults must match the spec's declared .defaultValue(true) for both
        // directions — consistent with the rest of the framework's "declare a property, read
        // it via readWildcardFlag" pattern (e.g. PulsarConnectorClient), rather than hardcoding.
        return readWildcardFlag(direction, true, true);
    }


    @Override
    protected SparkplugCertificateManager.SparkplugPublisher createSparkplugPublisher() {
        return new SparkplugCertificateManager.SparkplugPublisher() {
            @Override
            public void publishCertificate(String topic, byte[] payload) throws Exception {
                if (pulsarClient == null || pulsarClient.isClosed() || deviceProducer == null) {
                    throw new ConnectorException("Cannot publish Sparkplug certificate: Pulsar producer not available");
                }

                try {
                    // Convert MQTT topic to Pulsar topic property
                    deviceProducer.newMessage()
                            .value(payload)
                            .property(PULSAR_PROPERTY_TOPIC, topic)
                            .key(topic)
                            .send();

                    log.debug("{} - Published Sparkplug certificate to Pulsar for MQTT topic: [{}]", tenant, topic);
                } catch (Exception e) {
                    log.error("{} - Error publishing Sparkplug certificate for topic [{}]", tenant, topic, e);
                    throw new ConnectorException("Failed to publish Sparkplug certificate via Pulsar", e);
                }
            }

            @Override
            public void subscribeTopic(String topicPattern) {
                // Sparkplug topics are automatically subscribed via platform topic
                // Just log for tracking
                log.debug("{} - Sparkplug topic pattern [{}] will be received via platform topic", tenant, topicPattern);
            }
        };
    }

     @Override
    public void connect() {
        log.info("{} - Connecting MQTT Service Pulsar connector: {}", tenant, connectorName);

        if (isConnected()) {
            log.debug("{} - Already connected", tenant);
            return;
        }

        if (!shouldConnect()) {
            log.info("{} - Connector disabled or invalid configuration", tenant);
            return;
        }

        if (pulsarClient == null || pulsarClient.isClosed()) {
            log.error("{} - Pulsar client not available - initialization may have failed", tenant);
            connectionStateManager.updateStatusWithError(new Exception("Pulsar client not initialized"));
            return;
        }

        // Initialize Sparkplug support if enabled
        initializeSparkplugSupport();

        // Connect with retry logic for consumer and producer
        connectWithRetry();

         // Publish Birth Certificate if Sparkplug Host mode is enabled
         if (isSparkplugHost && sparkplugCertificateManager != null) {
             sparkplugCertificateManager.subscribeToSparkplugTopics();
             sparkplugCertificateManager.publishBirthCertificate();
         }

        // Schedule periodic Birth Certificate publishing if connected and Sparkplug Host enabled
        if (isConnected() && isSparkplugHost && sparkplugCertificateManager != null) {
            // Use a scheduled executor for periodic Birth certificates
            ScheduledExecutorService scheduler =
                Executors.newScheduledThreadPool(1, r -> {
                    Thread t = new Thread(r, "sparkplug-periodic-birth-" + tenant);
                    t.setDaemon(true);
                    return t;
                });
            sparkplugCertificateManager.schedulePeriodicBirthCertificates(scheduler);
        }
    }

    @Override
    public void disconnect() {
        // Stop periodic Birth Certificate publishing before disconnect
        if (isSparkplugHost && sparkplugCertificateManager != null) {
            sparkplugCertificateManager.stopPeriodicPublishing();
        }
        // Call parent disconnect (closes pulsarClient, which implicitly invalidates any
        // consumer/producer created from it)
        super.disconnect();
        // Null out platformConsumer/deviceProducer: leaving a stale reference here means the next
        // connect() -> subscribeToTowardsPlatformTopic()/createTowardsDeviceProducer() would call
        // .close() on an already-closed object, throwing AlreadyClosedException and wasting the
        // first reconnect attempt before cleanupOnConnectionFailure() finally clears it.
        pulsarChannelLock.lock();
        try {
            platformConsumer = null;
            deviceProducer = null;
            platformConsumerLost = false;
        } finally {
            pulsarChannelLock.unlock();
        }
    }

    /**
     * Create MQTT Service Pulsar specification
     */
    private ConnectorSpecification createConnectorSpecification() {
        return ConnectorSpecificationBuilder
                .create("Cumulocity MQTT-Service", ConnectorType.CUMULOCITY_MQTT_SERVICE_PULSAR)
                .description("Connector for connecting to Cumulocity MQTT Service using Pulsar protocol. " +
                        "MQTT Service supports the QoS levels 'at most once' and 'at least once'; " +
                        "'exactly once' is reduced to 'at least once'. Inbound messages are always " +
                        "processed at least once, independent of the QoS configured on the mapping.")
                .singleton(true)
                .supportedDirections(supportedDirections())

                // Connection settings (pre-configured, read-only)
                .property("serviceUrl", ConnectorPropertyBuilder.requiredString()
                        .group(ConnectorPropertyGroup.CONNECTION)
                        .order(0)
                        .description("Pulsar service URL for Cumulocity MQTT Service")
                        .readonly(true)
                        .hidden(true)
                        .defaultValue("pulsar://cumulocity:6650"))

                // TLS configuration (read-only)
                .property("enableTls", ConnectorPropertyBuilder.optionalBoolean()
                        .group(ConnectorPropertyGroup.TLS)
                        .order(1)
                        .readonly(true)
                        .hidden(true)
                        .defaultValue(false))

                .property("trustCustomCertificate", ConnectorPropertyBuilder.optionalBoolean()
                        .group(ConnectorPropertyGroup.TLS)
                        .label("Trust custom server certificate")
                        .description("Trust a broker certificate that is self-signed or issued by a private CA. The certificate must be uploaded to Device Management > Trusted certificates.")
                        .order(2)
                        .readonly(true)
                        .hidden(true)
                        .defaultValue(false)
                        .condition("enableTls", "true"))

                .property("trustedCertificateFingerprint", ConnectorPropertyBuilder.optionalString()
                        .group(ConnectorPropertyGroup.TLS)
                        .label("Trusted certificate fingerprint")
                        .description("SHA-1 fingerprint of the certificate in the Cumulocity trusted-certificate store.")
                        .order(3)
                        .readonly(true)
                        .hidden(true))

                .property("nameCertificate", ConnectorPropertyBuilder.optionalString()
                        .group(ConnectorPropertyGroup.TLS)
                        .label("Trusted certificate name")
                        .description("Name of the certificate in the Cumulocity trusted-certificate store.")
                        .order(4)
                        .readonly(true)
                        .hidden(true))

                // Authentication (pre-configured, read-only)
                .property("authenticationMethod", ConnectorPropertyBuilder.optionalOption()
                        .group(ConnectorPropertyGroup.AUTHENTICATION)
                        .order(5)
                        .readonly(true)
                        .hidden(true)
                        .defaultValue("basic")
                        .optionsWithLabels("none", "None", "token", "Token", "oauth2", "OAuth2",
                                "tls", "TLS", "basic", "Basic"))

                .property("authenticationParams", ConnectorPropertyBuilder.optionalSensitive()
                        .group(ConnectorPropertyGroup.AUTHENTICATION)
                        .order(6)
                        .readonly(true)
                        .hidden(true)
                        .condition("authenticationMethod", "token", "oauth2", "tls", "basic"))

                // Timeouts (read-only)
                .property("connectionTimeoutSeconds", ConnectorPropertyBuilder.requiredNumeric()
                        .group(ConnectorPropertyGroup.TIMEOUTS)
                        .order(7)
                        .readonly(true)
                        .hidden(true)
                        .defaultValue(DEFAULT_CONNECTION_TIMEOUT))

                .property("operationTimeoutSeconds", ConnectorPropertyBuilder.requiredNumeric()
                        .group(ConnectorPropertyGroup.TIMEOUTS)
                        .order(8)
                        .readonly(true)
                        .hidden(true)
                        .defaultValue(DEFAULT_OPERATION_TIMEOUT))

                .property("keepAliveIntervalSeconds", ConnectorPropertyBuilder.requiredNumeric()
                        .group(ConnectorPropertyGroup.TIMEOUTS)
                        .order(9)
                        .readonly(true)
                        .hidden(true)
                        .defaultValue(DEFAULT_KEEP_ALIVE))

                // Subscription settings (read-only)
                .property("subscriptionType", ConnectorPropertyBuilder.optionalOption()
                        .group(ConnectorPropertyGroup.SUBSCRIPTION)
                        .order(10)
                        .readonly(true)
                        .hidden(true)
                        .defaultValue("Shared")
                        .optionsWithLabels("Exclusive", "Exclusive", "Shared", "Shared",
                                "Failover", "Failover", "Key_Shared", "Key Shared"))

                .property("subscriptionName", ConnectorPropertyBuilder.optionalString()
                        .group(ConnectorPropertyGroup.SUBSCRIPTION)
                        .order(11)
                        .description("Pulsar subscription name")
                        .readonly(true)
                        .hidden(true))

                // Wildcard support (read-only)
                .property("supportsWildcardInTopicInbound", ConnectorPropertyBuilder.optionalBoolean()
                        .group(ConnectorPropertyGroup.ADVANCED)
                        .label("Wildcards in inbound topics")
                        .description("Allow wildcards (+ and #) in the topic of inbound mappings.")
                        .order(12)
                        .readonly(true)
                        .defaultValue(true))

                .property("supportsWildcardInTopicOutbound", ConnectorPropertyBuilder.optionalBoolean()
                        .group(ConnectorPropertyGroup.ADVANCED)
                        .label("Wildcards in outbound topics")
                        .description("Allow wildcards (+ and #) in the publish topic of outbound mappings.")
                        .order(13)
                        .readonly(true)
                        .defaultValue(true))

                // Pulsar-specific settings (read-only, hidden)
                .property("pulsarTenant", ConnectorPropertyBuilder.optionalString()
                        .group(ConnectorPropertyGroup.TOPICS)
                        .order(14)
                        .readonly(true)
                        .hidden(true)
                        .defaultValue("public"))

                .property("pulsarNamespace", ConnectorPropertyBuilder.optionalString()
                        .group(ConnectorPropertyGroup.TOPICS)
                        .order(15)
                        .readonly(true)
                        .hidden(true)
                        .defaultValue(PULSAR_NAMESPACE))

                .property("negativeAckRedeliveryDelay", ConnectorPropertyBuilder.requiredNumeric()
                        .group(ConnectorPropertyGroup.SUBSCRIPTION)
                        .label("Redelivery delay (s)")
                        .order(16)
                        .description("Delay in seconds before negatively acknowledged messages are redelivered. The default is 60.")
                        .defaultValue(60))

                // Sparkplug Host support
                .property("isSparkplugHost", ConnectorPropertyBuilder.optionalBoolean()
                        .group(ConnectorPropertyGroup.SPARKPLUG)
                        .label("Sparkplug host")
                        .order(17)
                        .defaultValue(false)
                        .description("Enable Sparkplug Host mode to publish Birth/Death certificates on connection/disconnection"))

                .property("sparkplugHostId", ConnectorPropertyBuilder.optionalString()
                        .group(ConnectorPropertyGroup.SPARKPLUG)
                        .label("Sparkplug host ID")
                        .order(18)
                        .description("Sparkplug Host ID (used for Birth/Death certificates)")
                        .defaultValue(tenant)
                        .condition("isSparkplugHost", "true"))


                .build();
    }
}



