/*
 * Copyright (c) 2022-2026 Cumulocity GmbH.
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package dynamic.mapper.connector.mqtt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;

import com.fasterxml.jackson.databind.ObjectMapper;

/** Sparkplug host state certificates: topic, payload content, failure reporting and the periodic republish. */
class SparkplugCertificateManagerTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Records what the manager hands to the transport. */
    private static class RecordingPublisher implements SparkplugCertificateManager.SparkplugPublisher {
        final List<String> topics = new ArrayList<>();
        final List<byte[]> payloads = new ArrayList<>();
        final List<String> subscriptions = new ArrayList<>();
        Exception publishFailure;
        String failSubscribeOn;

        @Override
        public void publishCertificate(String topic, byte[] payload) throws Exception {
            if (publishFailure != null) {
                throw publishFailure;
            }
            topics.add(topic);
            payloads.add(payload);
        }

        @Override
        public void subscribeTopic(String topicPattern) throws Exception {
            subscriptions.add(topicPattern);
            if (topicPattern.equals(failSubscribeOn)) {
                throw new Exception("denied");
            }
        }
    }

    private RecordingPublisher publisher;
    private SparkplugCertificateManager manager;

    @BeforeEach
    void setUp() {
        publisher = new RecordingPublisher();
        manager = new SparkplugCertificateManager("t1", "host-A", MAPPER, publisher);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> json(byte[] payload) throws Exception {
        return MAPPER.readValue(new String(payload, StandardCharsets.UTF_8), Map.class);
    }

    @Test
    void birthCertificateIsPublishedOnTheHostStateTopicAsOnline() throws Exception {
        long before = System.currentTimeMillis();

        assertTrue(manager.publishBirthCertificate());

        assertEquals(List.of("spBv1.0/STATE/host-A"), publisher.topics);
        Map<String, Object> body = json(publisher.payloads.get(0));
        assertEquals(Boolean.TRUE, body.get("online"));
        assertTrue(((Number) body.get("timestamp")).longValue() >= before);
        assertEquals(2, body.size());
    }

    @Test
    void deathCertificateIsPublishedAsOffline() throws Exception {
        assertTrue(manager.publishDeathCertificate());

        assertEquals(List.of("spBv1.0/STATE/host-A"), publisher.topics);
        assertEquals(Boolean.FALSE, json(publisher.payloads.get(0)).get("online"));
    }

    @Test
    void publishFailureIsReportedAsFalseInsteadOfThrown() {
        publisher.publishFailure = new Exception("broker down");

        assertFalse(manager.publishBirthCertificate());
        assertFalse(manager.publishDeathCertificate());
    }

    @Test
    void certificatePayloadFlagMatchesRequestedState() throws Exception {
        assertEquals(Boolean.TRUE, json(manager.buildCertificatePayload(true)).get("online"));
        assertEquals(Boolean.FALSE, json(manager.buildCertificatePayload(false)).get("online"));
        assertEquals("spBv1.0/STATE/host-A", manager.getStateTopicName());
        assertEquals("host-A", manager.getSparkplugHostId());
    }

    @Test
    void subscribesToOwnStateTopicThenToAllSparkplugTopics() {
        assertTrue(manager.subscribeToSparkplugTopics());

        assertEquals(List.of("spBv1.0/STATE/host-A", "spBv1.0/#"), publisher.subscriptions);
    }

    @Test
    void failedStateSubscriptionReturnsFalseAndSkipsTheWildcardSubscription() {
        publisher.failSubscribeOn = "spBv1.0/STATE/host-A";

        assertFalse(manager.subscribeToSparkplugTopics());

        assertEquals(List.of("spBv1.0/STATE/host-A"), publisher.subscriptions);
    }

    @Test
    @SuppressWarnings({ "unchecked", "rawtypes" })
    void periodicBirthCertificatesAreScheduledEverySixtySecondsAndOnlyOnce() throws Exception {
        ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
        ScheduledFuture task = mock(ScheduledFuture.class);
        when(scheduler.scheduleAtFixedRate(any(Runnable.class), anyLong(), anyLong(), any(TimeUnit.class)))
                .thenReturn(task);

        manager.schedulePeriodicBirthCertificates(scheduler);
        manager.schedulePeriodicBirthCertificates(scheduler);

        ArgumentCaptor<Runnable> run = ArgumentCaptor.forClass(Runnable.class);
        verify(scheduler, times(1)).scheduleAtFixedRate(run.capture(), ArgumentMatchers.eq(60L),
                ArgumentMatchers.eq(60L), ArgumentMatchers.eq(TimeUnit.SECONDS));
        // nothing published until the scheduler fires the task
        assertTrue(publisher.topics.isEmpty());
        run.getValue().run();
        assertEquals(Boolean.TRUE, json(publisher.payloads.get(0)).get("online"));
        // a failing publish inside the task must not escape (it would cancel the fixed-rate schedule)
        publisher.publishFailure = new Exception("x");
        run.getValue().run();
    }

    @Test
    @SuppressWarnings({ "unchecked", "rawtypes" })
    void stoppingCancelsTheTaskWithoutInterruptAndAllowsRescheduling() {
        ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
        ScheduledFuture first = mock(ScheduledFuture.class);
        ScheduledFuture second = mock(ScheduledFuture.class);
        when(scheduler.scheduleAtFixedRate(any(Runnable.class), anyLong(), anyLong(), any(TimeUnit.class)))
                .thenReturn(first, second);

        manager.stopPeriodicPublishing(); // nothing scheduled: no-op
        manager.schedulePeriodicBirthCertificates(scheduler);
        manager.stopPeriodicPublishing();
        verify(first).cancel(false);
        manager.schedulePeriodicBirthCertificates(scheduler);

        verify(scheduler, times(2)).scheduleAtFixedRate(any(Runnable.class), anyLong(), anyLong(),
                any(TimeUnit.class));
        verify(second, never()).cancel(false);
    }

    @Test
    @SuppressWarnings({ "unchecked", "rawtypes" })
    void aTaskThatWasCancelledElsewhereIsRescheduled() {
        ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
        ScheduledFuture cancelled = mock(ScheduledFuture.class);
        when(cancelled.isCancelled()).thenReturn(true);
        ScheduledFuture fresh = mock(ScheduledFuture.class);
        when(scheduler.scheduleAtFixedRate(any(Runnable.class), anyLong(), anyLong(), any(TimeUnit.class)))
                .thenReturn(cancelled, fresh);

        manager.schedulePeriodicBirthCertificates(scheduler);
        manager.schedulePeriodicBirthCertificates(scheduler);

        verify(scheduler, times(2)).scheduleAtFixedRate(any(Runnable.class), anyLong(), anyLong(),
                any(TimeUnit.class));
    }
}
