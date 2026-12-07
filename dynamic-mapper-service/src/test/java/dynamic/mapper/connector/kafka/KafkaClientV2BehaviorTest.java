/*
 * Copyright (c) 2022-2026 Cumulocity GmbH.
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package dynamic.mapper.connector.kafka;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.ListTopicsResult;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.common.KafkaFuture;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.WakeupException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import dynamic.mapper.configuration.ConnectorConfiguration;
import dynamic.mapper.configuration.ServiceConfiguration;
import dynamic.mapper.connector.core.callback.GenericMessageCallback;
import dynamic.mapper.connector.core.client.ConnectionStateManager;
import dynamic.mapper.connector.core.client.ConnectionTestResult;
import dynamic.mapper.connector.core.client.ConnectorException;
import dynamic.mapper.connector.core.client.ConnectorSslSupport;
import dynamic.mapper.connector.core.callback.ConnectorMessage;
import dynamic.mapper.connector.kafka.KafkaClientV2.KafkaConsumerWrapper;
import dynamic.mapper.model.Direction;
import dynamic.mapper.model.Qos;
import dynamic.mapper.processor.runtime.ProcessingContext;
import dynamic.mapper.processor.runtime.ProcessingResultWrapper;
import dynamic.mapper.processor.util.ProcessingResultHelper;
import dynamic.mapper.util.TestWait;

/**
 * Behavior of {@link KafkaClientV2} without a broker: the client properties built from the connector configuration
 * (SASL, TLS, group id, overrides), the poll loop (what it commits, when it seeks back, how it ends), subscribe and
 * unsubscribe, housekeeping and disconnect. Kafka clients are mocks, or real but never connected (the bootstrap
 * address is closed), so no broker is started.
 */
class KafkaClientV2BehaviorTest {

    private KafkaClientV2 client;
    private ConnectionStateManager state;
    private GenericMessageCallback dispatcher;
    private ExecutorService pool;
    private final Map<String, Object> properties = new HashMap<>();
    private ConnectorConfiguration configuration;

    @BeforeEach
    void setUp() {
        client = spy(new KafkaClientV2());
        state = mock(ConnectionStateManager.class);
        dispatcher = mock(GenericMessageCallback.class);
        pool = Executors.newCachedThreadPool();
        configuration = mock(ConnectorConfiguration.class);
        when(configuration.getProperties()).thenReturn(properties);
        properties.put("bootstrapServers", "127.0.0.1:9");
        properties.put("groupId", "g1");
        ReflectionTestUtils.setField(client, "tenant", "t1");
        ReflectionTestUtils.setField(client, "connectorName", "kafka");
        ReflectionTestUtils.setField(client, "connectorIdentifier", "kafka-1");
        ReflectionTestUtils.setField(client, "connectionStateManager", state);
        ReflectionTestUtils.setField(client, "serviceConfiguration", new ServiceConfiguration());
        ReflectionTestUtils.setField(client, "connectorConfiguration", configuration);
        ReflectionTestUtils.setField(client, "virtualThreadPool", pool);
        ReflectionTestUtils.setField(client, "dispatcher", dispatcher);
        ReflectionTestUtils.setField(client, "sslSupport", new ConnectorSslSupport("t1", "kafka", null));
    }

    @AfterEach
    void tearDown() {
        pool.shutdownNow();
    }

    private Properties consumerProps() {
        return (Properties) ReflectionTestUtils.getField(client, "kafkaConsumerProperties");
    }

    private Properties producerProps() {
        return (Properties) ReflectionTestUtils.getField(client, "kafkaProducerProperties");
    }

    private void build() {
        ReflectionTestUtils.invokeMethod(client, "buildKafkaProperties");
    }

    // ---------------------------------------------------------------- client properties

    @Test
    void credentialsSelectSaslOverTlsForConsumerAndProducerWithTheScramModuleByDefault() {
        properties.put("username", "alice");
        properties.put("password", "s3cret");

        build();

        for (Properties props : List.of(consumerProps(), producerProps())) {
            assertEquals("SASL_SSL", props.get("security.protocol"));
            assertEquals("SCRAM-SHA-256", props.get("sasl.mechanism"));
            assertEquals("org.apache.kafka.common.security.scram.ScramLoginModule required username=\"alice\" "
                    + "password=\"s3cret\";", props.get("sasl.jaas.config"));
            assertEquals("127.0.0.1:9", props.get("bootstrap.servers"));
        }
    }

    @Test
    void thePlainMechanismUsesThePlainLoginModule() {
        properties.put("username", "alice");
        properties.put("password", "pw");
        properties.put("saslMechanism", "PLAIN");

        build();

        assertEquals("PLAIN", producerProps().get("sasl.mechanism"));
        assertTrue(producerProps().get("sasl.jaas.config").toString()
                .startsWith("org.apache.kafka.common.security.plain.PlainLoginModule required"));
    }

    @Test
    void scram512KeepsItsNameAndAnUnknownMechanismFallsBackToTheScramModule() {
        properties.put("username", "alice");
        properties.put("password", "pw");
        properties.put("saslMechanism", "SCRAM-SHA-512");
        build();
        assertEquals("SCRAM-SHA-512", consumerProps().get("sasl.mechanism"));
        assertTrue(consumerProps().get("sasl.jaas.config").toString().contains("ScramLoginModule"));

        properties.put("saslMechanism", "GSSAPI-ISH");
        build();
        assertEquals("GSSAPI-ISH", consumerProps().get("sasl.mechanism"), "the configured name is passed on");
        assertTrue(consumerProps().get("sasl.jaas.config").toString().contains("ScramLoginModule"));
    }

    @Test
    void withoutCredentialsTheConnectionIsPlaintext() {
        build();

        assertEquals("PLAINTEXT", consumerProps().get("security.protocol"));
        assertEquals("PLAINTEXT", producerProps().get("security.protocol"));
        assertFalse(consumerProps().containsKey("sasl.jaas.config"));
    }

    @Test
    void aUserWithoutPasswordCountsAsNoCredentials() {
        properties.put("username", "alice");
        properties.put("password", "  ");

        build();

        assertEquals("PLAINTEXT", producerProps().get("security.protocol"));
        assertFalse(producerProps().containsKey("sasl.mechanism"));
    }

    @Test
    void aCustomCertificateWithoutCredentialsGivesTlsWithAPemTruststore() throws Exception {
        properties.put("trustCustomCertificate", true);
        String pem = Files.readString(Path.of("src/test/resources/ssl/ca.crt"));
        properties.put("certificateChainInPemFormat", pem);

        build();

        for (Properties props : List.of(consumerProps(), producerProps())) {
            assertEquals("SSL", props.get("security.protocol"));
            assertEquals("PEM", props.get("ssl.truststore.type"));
            assertTrue(props.get("ssl.truststore.certificates").toString().contains("BEGIN CERTIFICATE"));
            assertFalse(props.containsKey("ssl.endpoint.identification.algorithm"));
        }
    }

    @Test
    void disablingTheHostnameValidationBlanksTheEndpointIdentification() throws Exception {
        properties.put("trustCustomCertificate", true);
        properties.put("disableHostnameValidation", true);
        properties.put("certificateChainInPemFormat", Files.readString(Path.of("src/test/resources/ssl/ca.crt")));

        build();

        assertEquals("", consumerProps().get("ssl.endpoint.identification.algorithm"));
        assertEquals("", producerProps().get("ssl.endpoint.identification.algorithm"));
    }

    @Test
    void credentialsTakePrecedenceOverTheTlsOnlyProtocolButStillTrustTheCustomCertificate() throws Exception {
        properties.put("trustCustomCertificate", true);
        properties.put("username", "alice");
        properties.put("password", "pw");
        properties.put("certificateChainInPemFormat", Files.readString(Path.of("src/test/resources/ssl/ca.crt")));

        build();

        assertEquals("SASL_SSL", producerProps().get("security.protocol"));
        assertEquals("PEM", producerProps().get("ssl.truststore.type"));
    }

    @Test
    void aCustomCertificateThatCannotBeLoadedFailsTheConfiguration() {
        properties.put("trustCustomCertificate", true);

        IllegalStateException failure = assertThrows(IllegalStateException.class, this::build);

        assertTrue(failure.getMessage().startsWith("Failed to load custom CA certificate for Kafka connector"),
                failure.getMessage());
    }

    @Test
    void theGroupIdDefaultsToTheConnectorIdentifierAndTheTestSuffix() {
        properties.remove("groupId");
        ReflectionTestUtils.setField(client, "additionalSubscriptionIdTest", "-dev");

        build();

        assertEquals("dynamic-mapper-kafka-1-dev", consumerProps().get("group.id"));

        properties.put("groupId", "  ");
        ReflectionTestUtils.setField(client, "additionalSubscriptionIdTest", null);
        build();

        assertEquals("dynamic-mapper-kafka-1", consumerProps().get("group.id"));

        properties.put("groupId", "my-group");
        build();

        assertEquals("my-group", consumerProps().get("group.id"));
    }

    @Test
    void customPropertiesOverrideTheDefaultsButNotTheProducerSerializers() {
        properties.put("defaultPropertiesConsumer", Map.of("max.poll.records", "7", "enable.auto.commit", "true"));
        properties.put("defaultPropertiesProducer", Map.of("linger.ms", "9",
                "value.serializer", "org.apache.kafka.common.serialization.StringSerializer"));

        build();

        assertEquals("7", consumerProps().get("max.poll.records"));
        assertEquals("true", consumerProps().get("enable.auto.commit"));
        assertEquals("9", producerProps().get("linger.ms"));
        assertEquals("org.apache.kafka.common.serialization.ByteArraySerializer",
                producerProps().get("value.serializer"));
        assertEquals("org.apache.kafka.common.serialization.StringSerializer",
                producerProps().get("key.serializer"));
        assertEquals("org.apache.kafka.common.serialization.StringDeserializer",
                consumerProps().get("value.deserializer"));
    }

    // ---------------------------------------------------------------- configuration checks

    @Test
    void aConfigurationIsValidOnlyWithTheRequiredPropertiesAndAUsableCertificate() {
        assertFalse(client.isConfigValid(null));
        assertTrue(client.isConfigValid(configuration));

        properties.remove("bootstrapServers");
        assertFalse(client.isConfigValid(configuration), "bootstrapServers is required");

        properties.put("bootstrapServers", "127.0.0.1:9");
        properties.put("trustCustomCertificate", true);
        assertFalse(client.isConfigValid(configuration), "trusting a custom certificate needs one");
    }

    @Test
    void aConfigurationWithoutAGroupIdIsValidAndGetsTheGeneratedDefault() {
        // groupId is optional in the connector specification: the connector falls back to
        // "dynamic-mapper-<connector identifier>", the default buildKafkaProperties generates.
        properties.remove("groupId");

        assertTrue(client.isConfigValid(configuration));
        build();
        assertEquals("dynamic-mapper-kafka-1", consumerProps().get("group.id"));
    }

    @Test
    void theGroupIdPropertyIsOptionalInTheSpecificationAndTheDefaultIsDocumented() {
        var groupId = ((dynamic.mapper.connector.core.ConnectorSpecification) ReflectionTestUtils
                .getField(client, "connectorSpecification")).getProperties().get("groupId");

        assertFalse(Boolean.TRUE.equals(groupId.required));
        assertTrue(groupId.description.contains("dynamic-mapper-<connector identifier>"), groupId.description);
    }

    @Test
    void theConnectionTestReportsAConfigurationThatCannotBeBuilt() {
        properties.put("trustCustomCertificate", true);

        ConnectionTestResult result = client.testConnection();

        assertFalse(result.success());
        assertTrue(result.message().startsWith("Connection failed: Failed to load custom CA certificate"),
                result.message());
        assertTrue(client.supportsConnectionTest());
    }

    @Test
    void theConnectorIsBidirectionalAndHasNoWildcardTopics() {
        assertEquals(List.of(Direction.INBOUND, Direction.OUTBOUND), client.supportedDirections());
        assertFalse(client.supportsWildcardInTopic(Direction.INBOUND));
        assertEquals("kafka", client.getConnectorName());
        assertEquals("kafka-1", client.getConnectorIdentifier());
    }

    // ---------------------------------------------------------------- topic filters and errors

    @Test
    void mqttStyleTopicFiltersBecomeRegularExpressions() {
        assertTrue(KafkaClientV2.isMqttWildcardTopic("a/+/c"));
        assertTrue(KafkaClientV2.isMqttWildcardTopic("#"));
        assertFalse(KafkaClientV2.isMqttWildcardTopic("plain.topic"));
        assertFalse(KafkaClientV2.isMqttWildcardTopic(null));

        Pattern single = KafkaClientV2.mqttWildcardToPattern("sensors/+/temp");
        assertTrue(single.matcher("sensors/one/temp").matches());
        assertFalse(single.matcher("sensors/one/two/temp").matches(), "+ is one level");
        assertFalse(single.matcher("sensors//temp").matches(), "+ is not empty");

        Pattern rest = KafkaClientV2.mqttWildcardToPattern("sensors/#");
        assertTrue(rest.matcher("sensors/a/b/c").matches());
        assertFalse(rest.matcher("other/a").matches());

        Pattern literal = KafkaClientV2.mqttWildcardToPattern("a.b/+");
        assertTrue(literal.matcher("a.b/x").matches());
        assertFalse(literal.matcher("aXb/x").matches(), "a dot in the topic is not a regex dot");
    }

    @Test
    void aBrokerThatCannotBeReachedIsRecognizedThroughTheCauseChain() {
        assertTrue(client.isBrokerUnavailable(new org.apache.kafka.common.errors.TimeoutException("t")));
        assertTrue(client.isBrokerUnavailable(new org.apache.kafka.common.errors.NetworkException("n")));
        assertTrue(client.isBrokerUnavailable(new java.net.ConnectException("refused")));
        assertTrue(client.isBrokerUnavailable(new RuntimeException("wrapped",
                new java.util.concurrent.ExecutionException(new org.apache.kafka.common.errors.TimeoutException("t")))));
        assertFalse(client.isBrokerUnavailable(new org.apache.kafka.common.errors.RecordTooLargeException("big")));
        assertFalse(client.isBrokerUnavailable(new IllegalStateException("no")));
    }

    @Test
    void theSendTimeoutFollowsTheConfiguredDeliveryTimeoutAndIgnoresGarbage() {
        build();
        producerProps().put("delivery.timeout.ms", "5000");
        assertEquals(6000, client.sendTimeoutMillis());

        producerProps().put("delivery.timeout.ms", "soon");
        assertEquals(121_000, client.sendTimeoutMillis());
    }

    // ---------------------------------------------------------------- consumer wrapper

    @Test
    @SuppressWarnings("unchecked")
    void theWrapperKeepsTheHighestQueuedOffsetPerPartitionAndDrainsOnce() {
        KafkaConsumer<String, String> consumer = mock(KafkaConsumer.class);
        KafkaConsumerWrapper wrapper = new KafkaConsumerWrapper(consumer, "t");
        TopicPartition p0 = new TopicPartition("t", 0);
        TopicPartition p1 = new TopicPartition("t", 1);

        wrapper.requestCommit(p0, new OffsetAndMetadata(10));
        wrapper.requestCommit(p0, new OffsetAndMetadata(7));
        wrapper.requestCommit(p1, new OffsetAndMetadata(3));

        Map<TopicPartition, OffsetAndMetadata> drained = wrapper.drainPendingCommits();

        assertEquals(10, drained.get(p0).offset());
        assertEquals(3, drained.get(p1).offset());
        assertTrue(wrapper.drainPendingCommits().isEmpty());
    }

    @Test
    @SuppressWarnings("unchecked")
    void requestingCloseWakesTheConsumerAndFlagsTheWrapper() {
        KafkaConsumer<String, String> consumer = mock(KafkaConsumer.class);
        KafkaConsumerWrapper wrapper = new KafkaConsumerWrapper(consumer, "t");
        assertFalse(wrapper.isCloseRequested());

        wrapper.requestClose();

        assertTrue(wrapper.isCloseRequested());
        verify(consumer).wakeup();
    }

    // ---------------------------------------------------------------- poll loop

    private static ConsumerRecords<String, String> recordsOf(ConsumerRecord<String, String> record) {
        TopicPartition partition = new TopicPartition(record.topic(), record.partition());
        return new ConsumerRecords<>(Map.of(partition, List.of(record)), Map.of());
    }

    private static ConsumerRecords<String, String> noRecords() {
        return new ConsumerRecords<>(Map.of(), Map.of());
    }

    private void manualCommit() {
        Properties props = new Properties();
        props.put("enable.auto.commit", "false");
        ReflectionTestUtils.setField(client, "kafkaConsumerProperties", props);
    }

    private ProcessingResultWrapper<Object> qosZero() {
        return ProcessingResultWrapper.<Object>builder().consolidatedQos(Qos.AT_MOST_ONCE).build();
    }

    private Thread runLoop(KafkaConsumerWrapper wrapper) {
        Thread thread = new Thread(() -> ReflectionTestUtils.invokeMethod(client, "consumeMessages", wrapper),
                "kafka-loop-test");
        thread.start();
        return thread;
    }

    @Test
    @SuppressWarnings("unchecked")
    void theLoopPassesTheRecordOnAndCommitsItsOffsetPlusOneThenClosesTheConsumer() throws Exception {
        manualCommit();
        KafkaConsumer<String, String> consumer = mock(KafkaConsumer.class);
        KafkaConsumerWrapper wrapper = new KafkaConsumerWrapper(consumer, "orders");
        ConsumerRecord<String, String> record = new ConsumerRecord<>("orders", 2, 10L, "k1", "{\"a\":1}");
        record.headers().add("trace", "abc".getBytes(StandardCharsets.UTF_8));
        when(dispatcher.onMessage(any(ConnectorMessage.class))).thenReturn((ProcessingResultWrapper) qosZero());
        AtomicInteger polls = new AtomicInteger();
        when(consumer.poll(any(Duration.class))).thenAnswer(inv -> {
            if (polls.incrementAndGet() == 1) {
                return recordsOf(record);
            }
            wrapper.requestClose();
            return noRecords();
        });
        Map<String, KafkaConsumerWrapper> registry = (Map<String, KafkaConsumerWrapper>) ReflectionTestUtils
                .getField(client, "topicConsumers");
        registry.put("orders", wrapper);

        Thread loop = runLoop(wrapper);
        loop.join(10_000);

        assertFalse(loop.isAlive());
        ArgumentCaptor<ConnectorMessage> message = ArgumentCaptor.forClass(ConnectorMessage.class);
        verify(dispatcher).onMessage(message.capture());
        assertEquals("orders", message.getValue().getTopic());
        assertEquals("k1", message.getValue().getKey());
        assertEquals("{\"a\":1}", new String(message.getValue().getPayload(), StandardCharsets.UTF_8));
        assertEquals("abc", message.getValue().getMetadata().get("header.trace"));
        ArgumentCaptor<Map<TopicPartition, OffsetAndMetadata>> committed = ArgumentCaptor.forClass(Map.class);
        verify(consumer).commitSync(committed.capture());
        assertEquals(11, committed.getValue().get(new TopicPartition("orders", 2)).offset());
        verify(consumer).close();
        assertTrue(registry.isEmpty(), "the finished loop removes its own wrapper");
    }

    @Test
    @SuppressWarnings("unchecked")
    void withAutoCommitTheLoopQueuesNoCommitItself() throws Exception {
        Properties props = new Properties();
        props.put("enable.auto.commit", "true");
        ReflectionTestUtils.setField(client, "kafkaConsumerProperties", props);
        KafkaConsumer<String, String> consumer = mock(KafkaConsumer.class);
        KafkaConsumerWrapper wrapper = new KafkaConsumerWrapper(consumer, "orders");
        when(dispatcher.onMessage(any(ConnectorMessage.class))).thenReturn((ProcessingResultWrapper) qosZero());
        AtomicInteger polls = new AtomicInteger();
        when(consumer.poll(any(Duration.class))).thenAnswer(inv -> {
            if (polls.incrementAndGet() == 1) {
                return recordsOf(new ConsumerRecord<>("orders", 0, 4L, "k", "v"));
            }
            wrapper.requestClose();
            return noRecords();
        });

        runLoop(wrapper).join(10_000);

        verify(dispatcher).onMessage(any(ConnectorMessage.class));
        verify(consumer, never()).commitSync(any(Map.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void aWakeupEndsTheLoopAndTheConsumerIsClosedByItsOwnThread() throws Exception {
        KafkaConsumer<String, String> consumer = mock(KafkaConsumer.class);
        KafkaConsumerWrapper wrapper = new KafkaConsumerWrapper(consumer, "orders");
        when(consumer.poll(any(Duration.class))).thenThrow(new WakeupException());

        runLoop(wrapper).join(10_000);

        verify(consumer).close();
        verify(dispatcher, never()).onMessage(any(ConnectorMessage.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void aRecordThatFailsUnexpectedlyIsNotCommittedAndThePartitionIsSoughtBackToIt() throws Exception {
        manualCommit();
        KafkaConsumer<String, String> consumer = mock(KafkaConsumer.class);
        KafkaConsumerWrapper wrapper = new KafkaConsumerWrapper(consumer, "orders");
        when(dispatcher.onMessage(any(ConnectorMessage.class))).thenThrow(new IllegalStateException("pipeline down"));
        when(consumer.poll(any(Duration.class))).thenReturn(recordsOf(new ConsumerRecord<>("orders", 1, 42L, "k", "v")));
        CountDownLatch sought = new CountDownLatch(1);
        Mockito_doCountDown(consumer, sought);

        Thread loop = runLoop(wrapper);
        assertTrue(sought.await(10, TimeUnit.SECONDS), "the loop must seek back to the failed record");
        loop.interrupt(); // it is in its redelivery pause: end it without waiting for the delay
        loop.join(10_000);

        assertFalse(loop.isAlive());
        verify(consumer).seek(new TopicPartition("orders", 1), 42L);
        verify(consumer, never()).commitSync(any(Map.class));
        verify(consumer).close();
    }

    private static void Mockito_doCountDown(KafkaConsumer<String, String> consumer, CountDownLatch latch) {
        org.mockito.Mockito.doAnswer(inv -> {
            latch.countDown();
            return null;
        }).when(consumer).seek(any(TopicPartition.class), org.mockito.ArgumentMatchers.anyLong());
    }

    @Test
    @SuppressWarnings("unchecked")
    void aPollErrorIsCountedPerTopicAndTheLoopStillClosesTheConsumer() throws Exception {
        KafkaConsumer<String, String> consumer = mock(KafkaConsumer.class);
        KafkaConsumerWrapper wrapper = new KafkaConsumerWrapper(consumer, "orders");
        when(consumer.poll(any(Duration.class))).thenThrow(new org.apache.kafka.common.KafkaException("broker gone"));
        Map<String, ?> failures = (Map<String, ?>) ReflectionTestUtils.getField(client, "pollFailureCounts");

        Thread loop = runLoop(wrapper);
        TestWait.until(() -> failures.containsKey("orders"), "the poll failure is counted");
        loop.interrupt(); // in the pause before the next poll
        loop.join(10_000);

        assertFalse(loop.isAlive());
        assertEquals("1", String.valueOf(failures.get("orders")));
        verify(consumer).close();
    }

    @Test
    @SuppressWarnings("unchecked")
    void queuedCommitsAreWrittenWhenTheLoopEnds() throws Exception {
        KafkaConsumer<String, String> consumer = mock(KafkaConsumer.class);
        KafkaConsumerWrapper wrapper = new KafkaConsumerWrapper(consumer, "orders");
        TopicPartition partition = new TopicPartition("orders", 0);
        wrapper.requestCommit(partition, new OffsetAndMetadata(9));
        wrapper.requestClose();

        runLoop(wrapper).join(10_000);

        verify(consumer).commitSync(Map.of(partition, new OffsetAndMetadata(9)));
        verify(consumer).close();
    }

    @Test
    @SuppressWarnings("unchecked")
    void aFailingCommitDoesNotStopTheLoopFromClosingTheConsumer() throws Exception {
        KafkaConsumer<String, String> consumer = mock(KafkaConsumer.class);
        KafkaConsumerWrapper wrapper = new KafkaConsumerWrapper(consumer, "orders");
        wrapper.requestCommit(new TopicPartition("orders", 0), new OffsetAndMetadata(9));
        wrapper.requestClose();
        doThrow(new org.apache.kafka.clients.consumer.CommitFailedException()).when(consumer).commitSync(any(Map.class));

        runLoop(wrapper).join(10_000);

        verify(consumer).close();
    }

    // ---------------------------------------------------------------- monitoring

    @Test
    void monitoringRestartsTopicsWithAFewFailuresAndLeavesHopelessOnesToTheNextCycle() throws Exception {
        doNothing().when(client).unsubscribe(anyString());
        doNothing().when(client).subscribe(anyString(), any(Qos.class));
        @SuppressWarnings("unchecked")
        Map<String, org.apache.commons.lang3.mutable.MutableInt> failures = (Map<String, org.apache.commons.lang3.mutable.MutableInt>) ReflectionTestUtils
                .getField(client, "pollFailureCounts");
        failures.put("few", new org.apache.commons.lang3.mutable.MutableInt(2));
        failures.put("many", new org.apache.commons.lang3.mutable.MutableInt(4));
        failures.put("zero", new org.apache.commons.lang3.mutable.MutableInt(0));

        client.monitorSubscriptions();

        verify(client).unsubscribe("few");
        verify(client).subscribe("few", Qos.AT_MOST_ONCE);
        verify(client, never()).subscribe("many", Qos.AT_MOST_ONCE);
        verify(client, never()).subscribe("zero", Qos.AT_MOST_ONCE);
        assertEquals(java.util.Set.of("many", "zero"), failures.keySet());
    }

    @Test
    void aTopicWhoseRestartFailsKeepsItsFailureCount() throws Exception {
        doNothing().when(client).unsubscribe(anyString());
        doThrow(new ConnectorException("not connected")).when(client).subscribe(anyString(), any(Qos.class));
        @SuppressWarnings("unchecked")
        Map<String, org.apache.commons.lang3.mutable.MutableInt> failures = (Map<String, org.apache.commons.lang3.mutable.MutableInt>) ReflectionTestUtils
                .getField(client, "pollFailureCounts");
        failures.put("few", new org.apache.commons.lang3.mutable.MutableInt(1));

        client.monitorSubscriptions();

        assertTrue(failures.containsKey("few"));
    }

    // ---------------------------------------------------------------- subscribe and unsubscribe

    @Test
    void subscribingWhileDisconnectedIsRefused() {
        when(state.isConnected()).thenReturn(false);

        ConnectorException refused = assertThrows(ConnectorException.class, () -> client.subscribe("orders", Qos.AT_MOST_ONCE));
        assertEquals("Kafka connector is not connected", refused.getMessage());
        ConnectorException refusedExplorer = assertThrows(ConnectorException.class,
                () -> client.subscribeExplorer("orders", Qos.AT_MOST_ONCE));
        assertEquals("Kafka connector is not connected", refusedExplorer.getMessage());
    }

    private void pretendConnected() {
        when(state.isConnected()).thenReturn(true);
        ReflectionTestUtils.setField(client, "kafkaProducer", mock(KafkaProducer.class));
        build();
        doNothing().when(client).sendSubscriptionEvents(anyString(), anyString());
    }

    @Test
    @SuppressWarnings("unchecked")
    void aSubscriptionOwnsAConsumerAndATaskThatUnsubscribingStops() throws Exception {
        pretendConnected();

        client.subscribe("orders", Qos.AT_MOST_ONCE);
        client.subscribe("sensors/+/temp", Qos.AT_MOST_ONCE);

        Map<String, KafkaConsumerWrapper> consumers = (Map<String, KafkaConsumerWrapper>) ReflectionTestUtils
                .getField(client, "topicConsumers");
        Map<String, Future<?>> tasks = (Map<String, Future<?>>) ReflectionTestUtils.getField(client, "consumerTasks");
        assertEquals(java.util.Set.of("orders", "sensors/+/temp"), consumers.keySet());
        assertEquals(java.util.Set.of("orders", "sensors/+/temp"), tasks.keySet());
        verify(client).sendSubscriptionEvents("orders", "Subscribed");
        Future<?> ordersTask = tasks.get("orders");

        client.unsubscribe("orders");
        client.unsubscribe("sensors/+/temp");

        assertTrue(consumers.isEmpty());
        assertTrue(tasks.isEmpty());
        assertTrue(ordersTask.isDone(), "the poll loop ended after the wakeup");
        verify(client).sendSubscriptionEvents("orders", "Unsubscribed");
    }

    @Test
    @SuppressWarnings("unchecked")
    void anExplorerSubscriptionIsTrackedApartFromTheMappingSubscriptions() throws Exception {
        pretendConnected();

        client.subscribeExplorer("orders", Qos.AT_MOST_ONCE);

        Map<String, KafkaConsumerWrapper> explorer = (Map<String, KafkaConsumerWrapper>) ReflectionTestUtils
                .getField(client, "explorerConsumers");
        Map<String, KafkaConsumerWrapper> mappings = (Map<String, KafkaConsumerWrapper>) ReflectionTestUtils
                .getField(client, "topicConsumers");
        Future<?> task = ((Map<String, Future<?>>) ReflectionTestUtils.getField(client, "explorerConsumerTasks"))
                .get("orders");
        assertEquals(java.util.Set.of("orders"), explorer.keySet());
        assertTrue(mappings.isEmpty());

        client.unsubscribeExplorer("orders");

        assertTrue(explorer.isEmpty());
        assertTrue(task.isDone());
    }

    @Test
    void unsubscribingAnUnknownTopicStillReportsTheEvent() throws Exception {
        doNothing().when(client).sendSubscriptionEvents(anyString(), anyString());

        client.unsubscribe("never-subscribed");

        verify(client).sendSubscriptionEvents("never-subscribed", "Unsubscribed");
    }

    @Test
    void aConsumerThatCannotBeCreatedFailsTheSubscription() {
        when(state.isConnected()).thenReturn(true);
        ReflectionTestUtils.setField(client, "kafkaProducer", mock(KafkaProducer.class));
        Properties broken = new Properties();
        broken.put("bootstrap.servers", "not a host:port");
        ReflectionTestUtils.setField(client, "kafkaConsumerProperties", broken);

        ConnectorException failure = assertThrows(ConnectorException.class,
                () -> client.subscribe("orders", Qos.AT_MOST_ONCE));

        assertEquals("Failed to subscribe to topic: orders", failure.getMessage());
        @SuppressWarnings("unchecked")
        Map<String, ?> consumers = (Map<String, ?>) ReflectionTestUtils.getField(client, "topicConsumers");
        assertTrue(consumers.isEmpty());
    }

    // ---------------------------------------------------------------- housekeeping and disconnect

    @SuppressWarnings("unchecked")
    private AdminClient adminListingTopics(boolean works) throws Exception {
        AdminClient admin = mock(AdminClient.class);
        ListTopicsResult result = mock(ListTopicsResult.class);
        KafkaFuture<java.util.Set<String>> names = mock(KafkaFuture.class);
        if (works) {
            when(names.get(2, TimeUnit.SECONDS)).thenReturn(java.util.Set.of("t"));
        } else {
            when(names.get(2, TimeUnit.SECONDS)).thenThrow(new java.util.concurrent.TimeoutException("down"));
        }
        when(result.names()).thenReturn(names);
        when(admin.listTopics()).thenReturn(result);
        return admin;
    }

    private void validEnabledConfiguration() {
        when(configuration.getEnabled()).thenReturn(true);
    }

    @Test
    void housekeepingReportsTheConnectorConnectedAgainOnceTheBrokerAnswers() throws Exception {
        validEnabledConfiguration();
        ReflectionTestUtils.setField(client, "kafkaProducer", mock(KafkaProducer.class));
        ReflectionTestUtils.setField(client, "adminClient", adminListingTopics(false));
        when(state.isConnected()).thenReturn(false);

        client.connectorSpecificHousekeeping("t1");

        verify(state, never()).setConnected(true);

        ReflectionTestUtils.setField(client, "adminClient", adminListingTopics(true));

        client.connectorSpecificHousekeeping("t1");

        verify(state).setConnected(true);
    }

    @Test
    void housekeepingDoesNotProbeAConnectorThatIsConnectedOrNotConnectedYet() throws Exception {
        validEnabledConfiguration();
        AdminClient admin = adminListingTopics(true);
        ReflectionTestUtils.setField(client, "adminClient", admin);
        when(state.isConnected()).thenReturn(true);
        ReflectionTestUtils.setField(client, "kafkaProducer", mock(KafkaProducer.class));

        client.connectorSpecificHousekeeping("t1");

        verify(admin, never()).listTopics();
        verify(state, never()).setConnected(true);
    }

    @Test
    @SuppressWarnings("unchecked")
    void housekeepingForgetsFinishedConsumerTasksOnly() {
        Map<String, Future<?>> tasks = (Map<String, Future<?>>) ReflectionTestUtils.getField(client, "consumerTasks");
        tasks.put("done", CompletableFuture.completedFuture(null));
        tasks.put("running", new CompletableFuture<>());

        client.connectorSpecificHousekeeping("t1");

        assertEquals(java.util.Set.of("running"), tasks.keySet());
    }

    @Test
    @SuppressWarnings("unchecked")
    void disconnectingStopsTheConsumersClosesProducerAndAdminAndReportsDisconnected() throws Exception {
        KafkaConsumer<String, String> consumer = mock(KafkaConsumer.class);
        KafkaConsumerWrapper wrapper = new KafkaConsumerWrapper(consumer, "orders");
        ((Map<String, KafkaConsumerWrapper>) ReflectionTestUtils.getField(client, "topicConsumers"))
                .put("orders", wrapper);
        ((Map<String, Future<?>>) ReflectionTestUtils.getField(client, "consumerTasks"))
                .put("orders", CompletableFuture.completedFuture(null));
        KafkaProducer<String, byte[]> producer = mock(KafkaProducer.class);
        AdminClient admin = mock(AdminClient.class);
        ReflectionTestUtils.setField(client, "kafkaProducer", producer);
        ReflectionTestUtils.setField(client, "adminClient", admin);

        client.disconnect();

        assertTrue(wrapper.isCloseRequested());
        verify(producer).close(Duration.ofSeconds(10));
        verify(admin).close(Duration.ofSeconds(5));
        assertNull(ReflectionTestUtils.getField(client, "adminClient"));
        verify(state).setConnected(false);
        assertTrue(((Map<String, ?>) ReflectionTestUtils.getField(client, "topicConsumers")).isEmpty());
        assertTrue(((Map<String, ?>) ReflectionTestUtils.getField(client, "consumerTasks")).isEmpty());
    }

    @Test
    @SuppressWarnings("unchecked")
    void aProducerThatFailsToCloseDoesNotKeepTheConnectorConnected() throws Exception {
        KafkaProducer<String, byte[]> producer = mock(KafkaProducer.class);
        doThrow(new IllegalStateException("closing")).when(producer).close(any(Duration.class));
        ReflectionTestUtils.setField(client, "kafkaProducer", producer);

        client.disconnect();

        verify(state).setConnected(false);
    }

    @Test
    void theBrokerIsNotProbedWithoutAProducer() {
        assertFalse((Boolean) ReflectionTestUtils.invokeMethod(client, "isPhysicallyConnected"));
    }

    @Test
    void aFailedBrokerProbeMarksTheConnectorDisconnected() throws Exception {
        ReflectionTestUtils.setField(client, "kafkaProducer", mock(KafkaProducer.class));
        AdminClient admin = mock(AdminClient.class);
        when(admin.listTopics()).thenThrow(new org.apache.kafka.common.errors.TimeoutException("no broker"));
        ReflectionTestUtils.setField(client, "adminClient", admin);

        assertFalse((Boolean) ReflectionTestUtils.invokeMethod(client, "isPhysicallyConnected"));

        verify(state).setConnected(false);
    }

    @Test
    void aProducerWithoutAnAdminClientCountsAsConnected() {
        ReflectionTestUtils.setField(client, "kafkaProducer", mock(KafkaProducer.class));

        assertTrue((Boolean) ReflectionTestUtils.invokeMethod(client, "isPhysicallyConnected"));
    }

    @Test
    void theSettledRecordOfASuccessfulPipelineIsCommittedByTheLoopLater() {
        manualCommit();
        KafkaConsumerWrapper wrapper = new KafkaConsumerWrapper(mock(KafkaConsumer.class), "orders");
        ConsumerRecord<String, String> record = new ConsumerRecord<>("orders", 0, 8L, "k", "v");
        ProcessingResultWrapper<Object> result = ProcessingResultHelper.success(List.<ProcessingContext<Object>>of());

        boolean settled = client.processMessageWithQos(record, wrapper, result, 1000);

        assertTrue(settled);
        assertEquals(9, wrapper.drainPendingCommits().get(new TopicPartition("orders", 0)).offset());
    }
}
