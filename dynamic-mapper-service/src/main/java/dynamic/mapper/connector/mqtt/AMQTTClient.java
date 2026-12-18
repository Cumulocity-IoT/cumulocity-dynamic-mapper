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

package dynamic.mapper.connector.mqtt;

import com.hivemq.client.mqtt.MqttClientSslConfig;
import dynamic.mapper.configuration.ConnectorConfiguration;
import dynamic.mapper.connector.core.ConnectorProperty;
import dynamic.mapper.connector.core.ConnectorPropertyBuilder;
import dynamic.mapper.connector.core.ConnectorPropertyGroup;
import dynamic.mapper.connector.core.ConnectorSpecification;
import dynamic.mapper.connector.core.client.AConnectorClient;
import dynamic.mapper.connector.core.client.ReconnectBackoff;
import dynamic.mapper.connector.core.client.ConnectorException;
import dynamic.mapper.connector.core.client.ConnectorType;
import dynamic.mapper.connector.core.registry.ConnectorRegistry;
import dynamic.mapper.core.ConnectorClientServices;
import dynamic.mapper.core.ServiceRegistry;
import dynamic.mapper.model.status.ConnectorStatus;
import dynamic.mapper.model.Direction;
import dynamic.mapper.model.Qos;
import dynamic.mapper.processor.inbound.InboundMessageDispatcher;
import lombok.extern.slf4j.Slf4j;

import javax.net.ssl.TrustManagerFactory;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import com.hivemq.client.mqtt.exceptions.ConnectionClosedException;
import com.hivemq.client.mqtt.exceptions.ConnectionFailedException;
import com.hivemq.client.mqtt.exceptions.MqttClientStateException;
import com.hivemq.client.mqtt.exceptions.MqttSessionExpiredException;

import dynamic.mapper.model.API;

/**
 * Abstract base class for MQTT connector clients.
 * Extracts common functionality shared between MQTT 3.1.1 and MQTT 5.0 clients.
 */
@Slf4j
public abstract class AMQTTClient extends AConnectorClient {

    // MQTT-specific fields - note: parent class already has sslContext
    protected MqttClientSslConfig mqttSslConfig; // MQTT-specific SSL config
    protected Boolean cleanSession = true; // MQTT 3.x uses cleanSession, MQTT 5 uses cleanStart
    // The housekeeping's reconnect backoff: advanced on the housekeeping-executor thread, reset from a
    // HiveMQ/Netty callback thread (addConnectedListener), see ReconnectBackoff
    protected final ReconnectBackoff reconnectBackoff = new ReconnectBackoff();
    // Bumped once per connect() attempt; captured by buildMqttClient()'s disconnected-listener
    // closure so a listener belonging to a superseded (already-replaced) mqttClient instance can
    // recognize itself as stale and skip scheduling a reconnect — see buildMqttClient() in
    // MQTT3Client/MQTT5Client for how this closes a race with the disconnect()->connect()
    // reconnect-trigger in createMqttCallback().
    protected final AtomicLong connectGeneration = new AtomicLong(0);

     // supportedQos is inherited from AConnectorClient and already lists all three levels:
     // MQTT is the protocol the Qos model is derived from, so nothing has to be narrowed here.

     // Sparkplug Host support
     protected SparkplugCertificateManager sparkplugCertificateManager;
     protected boolean isSparkplugHost = false;
     protected String sparkplugHostId;

     // Error handling and reconnection control
     protected boolean reconnectOnProcessingError = true;

    /**
     * Default constructor - initializes connector specification
     * Subclasses should call this and set their specific connectorSpecification
     */
    protected AMQTTClient() {
        this.connectorType = ConnectorType.MQTT;
        this.singleton = false;
    }

    /**
     * Full constructor with dependencies
     * Subclasses should call this from their constructor
     */
    protected AMQTTClient(ServiceRegistry serviceRegistry,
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
            Boolean trustCustomCertificate = (Boolean) connectorConfiguration.getProperties()
                    .getOrDefault("trustCustomCertificate", false);

            if (trustCustomCertificate) {
                initializeMqttSslConfiguration();
            }

            // Load error handling configuration
            reconnectOnProcessingError = (Boolean) connectorConfiguration.getProperties()
                    .getOrDefault("reconnectOnProcessingError", true);

            // Create MQTT callback ONCE during initialization.
            // The callback maintains reconnection attempt counters that must survive
            // across multiple connect()/disconnect() cycles. Creating a new callback
            // on every connect() would reset these counters and cause an infinite
            // reconnect loop where each reconnect is treated as "attempt 1".
            createMqttCallback();

            log.info("{} - MQTT Connector {} initialized successfully", tenant, connectorName);
            if (isConfigValid(connectorConfiguration)) {
                connectionStateManager.updateStatus(ConnectorStatus.CONFIGURED, true, true);
            }
            return true;

        } catch (Exception e) {
            log.error("{} - Error initializing MQTT connector: {}", tenant, connectorName, e);
            connectionStateManager.updateStatusWithError(e);
            return false;
        }
    }

    /**
     * Initialize MQTT-specific SSL configuration
     * Creates MqttClientSslConfig for HiveMQ client
     */
    protected void initializeMqttSslConfiguration() throws Exception {
        try {
            // Load certificate using base class method
            cert = loadCertificateFromConfiguration();

            // Log certificate information
            logCertificateInfo(cert);

            // Get X509 certificates
            List<X509Certificate> customCertificates = cert.getX509Certificates();
            if (customCertificates.isEmpty()) {
                throw new ConnectorException("No valid X.509 certificates found in PEM");
            }

            log.info("{} - Successfully parsed {} X.509 certificate(s)", tenant, customCertificates.size());

            // Create truststore with custom certificates
            KeyStore trustStore = createTrustStore(true, customCertificates, cert);

            // Create TrustManagerFactory
            TrustManagerFactory tmf = createTrustManagerFactory(trustStore);

            // Build MQTT-specific SSL configuration
            mqttSslConfig = MqttClientSslConfig.builder()
                    .trustManagerFactory(tmf)
                    .protocols(DEFAULT_TLS_PROTOCOLS)
                    .handshakeTimeout(30, TimeUnit.SECONDS)
                    .hostnameVerifier(createHostnameVerifier())
                    .build();

            log.info("{} - MQTT SSL configuration initialized successfully", tenant);
            log.info("{} - Custom CAs: {}", tenant, customCertificates.size());
            log.info("{} - Protocols: {}", tenant, DEFAULT_TLS_PROTOCOLS);

            // Log chain structure
            logChainStructure(cert);

            // Optional: Print full summary at debug level
            if (log.isDebugEnabled()) {
                log.debug("{} - Full certificate chain summary:\n{}", tenant, cert.getSummary());
            }

        } catch (Exception e) {
            log.error("{} - Error creating MQTT SSL configuration", tenant, e);
            throw new ConnectorException("Failed to initialize SSL configuration: " + e.getMessage(), e);
        }
    }

    @Override
    public void connect() {
        // Use base class synchronization helpers
        if (!beginConnection()) {
            log.info("{} - Connection attempt already in progress for connector: {}", tenant, connectorName);
            return;
        }
        connectGeneration.incrementAndGet();

        try {
            log.info("{} - Connecting MQTT client: {}", tenant, connectorName);

            if (!shouldConnect()) {
                log.info("{} - Connector disabled or invalid configuration", tenant);
                return;
            }

            // Initialize Sparkplug support if enabled
            initializeSparkplugSupport();

            // Build MQTT client (version-specific)
            buildMqttClient();


            if (!cleanSession) {
                // With cleanSession=false the broker persists the session and immediately
                // delivers queued messages as soon as the TCP connection is established —
                // BEFORE the application has registered any per-topic callbacks.
                // To avoid "No publish flow registered" errors we must:
                //   1. Pre-build mapping caches so messages can be resolved and processed
                //   2. Register a global publish handler that routes messages to mqttCallback
                log.info("{} - cleanSession=false: pre-building caches and registering global publish handler before connect for connector: {}",
                        tenant, connectorName);
                prepareForPersistentSessionReconnect();
                registerPreConnectPublishHandler();
            }

            // Connect with retry logic
            connectMqttWithRetry();

        } catch (Exception e) {
            log.error("{} - Error connecting MQTT client: {}", tenant, e.getMessage(), e);
            connectionStateManager.updateStatusWithError(e);
        } finally {
            // *** IMPORTANT: release isConnecting BEFORE initializeSubscriptionsAfterConnect() ***
            //
            // initializeSubscriptionsAfterConnect() calls rebuildMappingCaches() which can take
            // several hundred milliseconds (DB round-trips). The MQTT connection is already live
            // at this point, so the broker may deliver messages immediately. If one of those
            // messages hits its processing timeout (e.g. 50 ms), its reconnect trigger calls
            // connect() → beginConnection(). With the old code, beginConnection() saw
            // isConnecting=true (set earlier in this method) and returned false, silently
            // aborting the reconnect. By calling endConnection() here – inside finally, right
            // after the physical connection phase is done – we allow a legitimate reconnect to
            // proceed concurrently. subscribe() calls inside a maybe-concurrent
            // initializeSubscriptionsAfterConnect() check isConnected() first and skip
            // gracefully if the client has been disconnected in the meantime.
            endConnection();
        }

        // Initialize subscriptions OUTSIDE the isConnecting guard (see comment above).
        if (isConnected()) {
            try {
                initializeSubscriptionsAfterConnect();

                // Publish Birth Certificate if Sparkplug Host mode is enabled
                if (isSparkplugHost && sparkplugCertificateManager != null) {
                    sparkplugCertificateManager.subscribeToSparkplugTopics();
                    sparkplugCertificateManager.publishBirthCertificate();
                }
            } catch (Exception e) {
                log.error("{} - Error initializing subscriptions after connect: {}", tenant, e.getMessage(), e);
                connectionStateManager.updateStatusWithError(e);
            }
        }
    }

    /**
     * Build MQTT client - version-specific implementation
     * Subclasses must implement this to create MQTT3 or MQTT5 client
     */
    protected abstract void buildMqttClient();

    /**
     * Create MQTT callback - version-specific implementation
     * Subclasses must implement this to create MQTT3 or MQTT5 callback
     */
    protected abstract void createMqttCallback();

    /**
     * Connect to MQTT broker with retry logic - version-specific
     * Subclasses must implement the actual connection call
     */
    protected abstract void connectMqttWithRetry();

    /**
     * Disconnect from MQTT broker - version-specific
     * Subclasses must implement the actual disconnection
     */
    protected abstract void disconnectMqttClient();

    /**
     * Check if MQTT client is physically connected - version-specific
     * Subclasses must implement the actual connectivity check
     */
    protected abstract boolean isMqttClientConnected();

    /**
     * Close MQTT client resources - version-specific
     * Subclasses must implement resource cleanup
     */
    protected abstract void closeMqttResources();

    /**
     * Register a global publish handler BEFORE connecting to the broker.
     * <p>
     * Required for {@code cleanSession=false} (persistent sessions): the broker starts
     * delivering queued messages immediately upon connection — before per-topic callbacks
     * are registered via {@link #subscribe(String, Qos)}.  Subclasses must register
     * {@code mqttCallback} as the global fallback listener (using
     * {@code MqttGlobalPublishFilter.ALL}) so those messages are not dropped with
     * "No publish flow registered".
     * <p>
     * After {@link #initializeSubscriptionsAfterConnect()} completes, per-topic callbacks
     * take over and the global handler serves only as a fallback.
     */
    protected abstract void registerPreConnectPublishHandler();

    @Override
    public void disconnect() {
        // Use base class synchronization helpers
        if (!beginDisconnection()) {
            return;
        }

        try {
            log.info("{} - Disconnecting MQTT client", tenant);
            connectionStateManager.updateStatus(ConnectorStatus.DISCONNECTING, true, true);

             // Unsubscribe from all topics (if client is connected)
             if (mappingSubscriptionManager != null && isMqttClientConnected()) {
                 try {
                     mappingSubscriptionManager.getSubscriptionCountsView().keySet().forEach(topic -> {
                         try {
                             unsubscribeMqttTopic(topic);
                             log.debug("{} - Unsubscribed from topic: [{}]", tenant, topic);
                         } catch (Exception e) {
                             log.debug("{} - Error unsubscribing from topic: [{}] (may already be unsubscribed)",
                                     tenant, topic);
                         }
                     });
                 } catch (Exception e) {
                     log.debug("{} - Error during unsubscribe phase: {}", tenant, e.getMessage());
                 }
             }

             // Publish Sparkplug Death Certificate before disconnecting (if configured)
             if (isSparkplugHost && sparkplugCertificateManager != null && isMqttClientConnected()) {
                 try {
                     sparkplugCertificateManager.publishDeathCertificate();
                     log.info("{} - Published Sparkplug Death Certificate before disconnect", tenant);
                 } catch (Exception e) {
                     log.error("{} - Error publishing Sparkplug Death Certificate: {}", tenant, e.getMessage(), e);
                 }
             }

             // Disconnect client (version-specific)
             disconnectMqttClient();

            // setConnected(false) already transitions to DISCONNECTED internally (see
            // ConnectionStateManager.setConnected) — no need to also call updateStatus explicitly.
            connectionStateManager.setConnected(false);

            // Clear subscriptions
            if (mappingSubscriptionManager != null) {
                mappingSubscriptionManager.clear();
            }

            log.info("{} - MQTT client disconnect completed", tenant);

        } catch (Exception e) {
            log.error("{} - Error during disconnect: {}", tenant, e.getMessage(), e);
            // Still mark as disconnected even if there was an error
            connectionStateManager.setConnected(false);
        } finally {
            endDisconnection();
        }
    }

    /**
     * Unsubscribe from MQTT topic - version-specific
     * Subclasses must implement the actual unsubscribe call
     */
    protected abstract void unsubscribeMqttTopic(String topic);

    @Override
    public void close() {
        log.info("{} - Closing MQTT client", tenant);
        disconnect();
        closeMqttResources();
        log.info("{} - MQTT client closed", tenant);
    }

    @Override
    public boolean isConfigValid(ConnectorConfiguration configuration) {
        if (configuration == null) {
            return false;
        }

        // Use base class certificate validation
        Boolean trustCustomCertificate = (Boolean) configuration.getProperties()
                .getOrDefault("trustCustomCertificate", false);

        if (trustCustomCertificate) {
            if (!validateCertificateConfig(configuration)) {
                return false;
            }
        }

        // Check required properties
        if (!validateSpecifiedProperties(configuration)) {
            return false;
        }

        return true;
    }

    /**
     * The HiveMQ client says the connection is down with a state exception (publishing while not connected) or a
     * closed or failed connection. The connection can drop between the readiness check and the publish: that is
     * not a problem of the message, so it is retried and not counted, where it used to be acknowledged and lost.
     */
    @Override
    protected boolean isBrokerUnavailable(Throwable error) {
        Throwable current = error;
        for (int depth = 0; current != null && depth < 10; depth++) {
            if (current instanceof MqttClientStateException
                    || current instanceof ConnectionClosedException
                    || current instanceof ConnectionFailedException
                    || current instanceof MqttSessionExpiredException) {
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
    public boolean supportsRequestAPI(API api) {
        // MQTT brokers publish to topics — they cannot route to Cumulocity REST microservice
        // endpoints. CUSTOM requests must be sent via C8YAgent.createMEAO instead.
        return !API.CUSTOM.equals(api);
    }

    @Override
    public Boolean supportsWildcardInTopic(Direction direction) {
        // Fallback defaults must match the spec's declared .defaultValue(true) for both
        // directions (below) — used only if a legacy stored config predates this property.
        return readWildcardFlag(direction, true, true);
    }

    @Override
    public List<Direction> supportedDirections() {
        return Arrays.asList(Direction.INBOUND, Direction.OUTBOUND);
    }

    /**
     * Create common MQTT connector specification properties using builder pattern
     * Returns base properties that are common to MQTT 3.x and 5.0
     *
     * @param defaultVersion The default MQTT version (3.1.1 or 5.0)
     * @return Map of property names to ConnectorProperty instances
     */
    protected Map<String, ConnectorProperty> buildCommonMqttProperties(String defaultVersion) {
        Map<String, ConnectorProperty> configProps = new LinkedHashMap<>();

        // MQTT Version selection
        configProps.put("version", ConnectorPropertyBuilder.requiredOption()
                .group(ConnectorPropertyGroup.CONNECTION)
                .label("MQTT version")
                .description("MQTT protocol version used for the connection.")
                .order(0)
                .defaultValue(defaultVersion)
                .options(MQTT_VERSION_3_1_1, MQTT_VERSION_5_0)
                .build());

        // Protocol selection (mqtt://, mqtts://, ws://, wss://)
        configProps.put("protocol", ConnectorPropertyBuilder.requiredOption()
                .group(ConnectorPropertyGroup.CONNECTION)
                .description("mqtt:// is plain TCP, mqtts:// is TCP with TLS, ws:// is WebSocket, wss:// is WebSocket with TLS.")
                .order(1)
                .defaultValue(MQTT_PROTOCOL_MQTT)
                .options(MQTT_PROTOCOL_MQTT, MQTT_PROTOCOL_MQTTS, MQTT_PROTOCOL_WS, MQTT_PROTOCOL_WSS)
                .build());

        // Basic connection properties
        configProps.put("mqttHost", ConnectorPropertyBuilder.requiredString()
                .group(ConnectorPropertyGroup.CONNECTION)
                .label("Host")
                .description("Host name or IP address of the MQTT broker.")
                .order(2)
                .build());

        configProps.put("mqttPort", ConnectorPropertyBuilder.requiredNumeric()
                .group(ConnectorPropertyGroup.CONNECTION)
                .label("Port")
                .description("Port of the MQTT broker, for example 1883 for mqtt:// or 8883 for mqtts://.")
                .order(3)
                .build());

        // Optional authentication
        configProps.put("user", ConnectorPropertyBuilder.optionalString()
                .group(ConnectorPropertyGroup.AUTHENTICATION)
                .description("User name for the broker. Leave empty for anonymous access.")
                .order(4)
                .build());

        configProps.put("password", ConnectorPropertyBuilder.optionalSensitive()
                .group(ConnectorPropertyGroup.AUTHENTICATION)
                .description("Password of the broker user.")
                .order(5)
                .build());

        configProps.put("clientId", ConnectorPropertyBuilder.requiredString()
                .group(ConnectorPropertyGroup.SESSION)
                .label("Client ID")
                .description("Client ID the connector uses at the broker. A broker allows one connection per client ID, so use a unique value.")
                .order(6)
                .build());

        // TLS/SSL Certificate configuration (only visible for secure protocols)
        configProps.put("trustCustomCertificate", ConnectorPropertyBuilder.optionalBoolean()
                .group(ConnectorPropertyGroup.TLS)
                .label("Trust custom server certificate")
                .description("Trust a broker certificate that is self-signed or issued by a private CA. The certificate must be uploaded to Device Management > Trusted certificates.")
                .order(7)
                .defaultValue(false)
                .condition("protocol", MQTT_PROTOCOL_MQTTS, MQTT_PROTOCOL_WSS)
                .build());

        configProps.put("trustedCertificateFingerprint", ConnectorPropertyBuilder.largeText()
                .group(ConnectorPropertyGroup.TLS)
                .label("Trusted certificate fingerprint")
                .order(8)
                .description("SHA-1 fingerprint of the certificate in the Cumulocity trusted-certificate store.")
                .condition("trustCustomCertificate", "true")
                .build());

        configProps.put("nameCertificate", ConnectorPropertyBuilder.optionalString()
                .group(ConnectorPropertyGroup.TLS)
                .label("Trusted certificate name")
                .description("Name of the certificate in the Cumulocity trusted-certificate store.")
                .order(9)
                .condition("trustCustomCertificate", "true")
                .build());

        configProps.put("certificateChainInPemFormat", ConnectorPropertyBuilder.largeText()
                .group(ConnectorPropertyGroup.TLS)
                .label("Certificate chain (PEM)")
                .order(10)
                .description("Certificate chain in PEM format. Alternatively, identify the certificate by name and fingerprint; it must be uploaded to Device Management > Trusted certificates.")
                .condition("trustCustomCertificate", "true")
                .build());

        configProps.put("disableHostnameValidation", ConnectorPropertyBuilder.optionalBoolean()
                .group(ConnectorPropertyGroup.TLS)
                .label("Disable hostname validation")
                .description("Skip the check that the broker certificate matches the host name. Insecure, use for development and testing only.")
                .order(11)
                .defaultValue(false)
                .condition("trustCustomCertificate", "true")
                .build());

        // Wildcard support flags
        configProps.put("supportsWildcardInTopicInbound", ConnectorPropertyBuilder.optionalBoolean()
                .group(ConnectorPropertyGroup.ADVANCED)
                .label("Wildcards in inbound topics")
                .description("Allow wildcards (+ and #) in the topic of inbound mappings.")
                .order(12)
                .defaultValue(true)
                .build());

        configProps.put("supportsWildcardInTopicOutbound", ConnectorPropertyBuilder.optionalBoolean()
                .group(ConnectorPropertyGroup.ADVANCED)
                .label("Wildcards in outbound topics")
                .description("Allow wildcards (+ and #) in the publish topic of outbound mappings.")
                .order(13)
                .defaultValue(true)
                .build());

        // WebSocket specific configuration (only visible for WS/WSS protocols)
        configProps.put("serverPath", ConnectorPropertyBuilder.optionalString()
                .group(ConnectorPropertyGroup.CONNECTION)
                .label("Server path")
                .description("Path of the WebSocket endpoint on the broker, for example /mqtt.")
                .order(14)
                .condition("protocol", MQTT_PROTOCOL_WS, MQTT_PROTOCOL_WSS)
                .build());

        // MQTT session behavior
        configProps.put("cleanSession", ConnectorPropertyBuilder.optionalBoolean()
                 .group(ConnectorPropertyGroup.SESSION)
                 .label("Clean session")
                 .description("Start each connection without stored session state. Turn this off to keep subscriptions and queued QoS 1 and 2 messages while the connector is offline.")
                 .order(15)
                 .defaultValue(true)
                 .build());

        // Error handling and reconnection control
        configProps.put("reconnectOnProcessingError", ConnectorPropertyBuilder.optionalBoolean()
                .group(ConnectorPropertyGroup.RELIABILITY)
                .order(16)
                .defaultValue(false)
                .condition("cleanSession", "false")
                .label("Reconnect on processing error")
                .description("Reconnect to the broker on timeouts or internal processing errors. Use this for QoS 1 and 2 messages with brokers that do not retransmit unacknowledged messages automatically.")
                .build());

        // Sparkplug Host support
        configProps.put("isSparkplugHost", ConnectorPropertyBuilder.optionalBoolean()
                .group(ConnectorPropertyGroup.SPARKPLUG)
                .label("Sparkplug host")
                .order(17)
                .defaultValue(false)
                .description("Enable Sparkplug Host mode to publish Birth/Death certificates on connection/disconnection")
                .build());

        configProps.put("sparkplugHostId", ConnectorPropertyBuilder.optionalString()
                .group(ConnectorPropertyGroup.SPARKPLUG)
                .label("Sparkplug host ID")
                .order(18)
                .description("Sparkplug Host ID (used for Birth/Death certificates)")
                .condition("isSparkplugHost", "true")
                .build());



        return configProps;
     }

     /**
      * Create connector specification - subclasses should implement
      */
     protected abstract ConnectorSpecification createConnectorSpecification();

    /**
     * Initialize Sparkplug Host support if configured
     */
    protected void initializeSparkplugSupport() {
        isSparkplugHost = (Boolean) connectorConfiguration.getProperties().getOrDefault("isSparkplugHost", false);
        sparkplugHostId = (String) connectorConfiguration.getProperties().get("sparkplugHostId");

        if (isSparkplugHost) {
            if (sparkplugHostId == null || sparkplugHostId.trim().isEmpty()) {
                // Use tenant as fallback if sparkplugHostId is not provided
                sparkplugHostId = tenant;
            }

            if (sparkplugHostId != null && !sparkplugHostId.trim().isEmpty()) {
                sparkplugCertificateManager = new SparkplugCertificateManager(
                        tenant,
                        sparkplugHostId,
                        objectMapper,
                        createSparkplugPublisher());
                log.info("{} - Sparkplug Host support initialized with ID: {}", tenant, sparkplugHostId);
            } else {
                log.warn("{} - Sparkplug Host mode enabled but no Host ID provided", tenant);
                isSparkplugHost = false;
            }
        }
    }

    /**
     * Create a Sparkplug publisher for this MQTT client
     * Subclasses should override to provide protocol-specific implementation
     *
     * @return The SparkplugPublisher implementation
     */
    protected SparkplugCertificateManager.SparkplugPublisher createSparkplugPublisher() {
        return new SparkplugCertificateManager.SparkplugPublisher() {
            @Override
            public void publishCertificate(String topic, byte[] payload) throws Exception {
                // Default implementation - subclasses should override for specific MQTT versions
                if (!isConnected()) {
                    throw new ConnectorException("Cannot publish certificate: not connected");
                }
                // Will be overridden by subclasses with actual publishing logic
            }

            @Override
            public void subscribeTopic(String topicPattern) throws Exception {
                if (!isConnected()) {
                    throw new ConnectorException("Cannot subscribe to topic: not connected");
                }
                // Subscribe using the base connector's subscribe method
                try {
                    subscribe(topicPattern, Qos.AT_LEAST_ONCE);
                } catch (ConnectorException e) {
                    log.debug("{} - Failed to subscribe to {}: {}", tenant, topicPattern, e.getMessage());
                    throw e;
                }
            }
        };
    }
}
