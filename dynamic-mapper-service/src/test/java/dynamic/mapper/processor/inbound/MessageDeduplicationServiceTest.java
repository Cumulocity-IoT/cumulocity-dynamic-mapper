package dynamic.mapper.processor.inbound;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;

import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

class MessageDeduplicationServiceTest {

    /** A clock the test can move. */
    private static final class MovingClock extends Clock {
        private volatile Instant now = Instant.parse("2026-01-01T00:00:00Z");

        void advance(Duration d) {
            now = now.plus(d);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    private final MovingClock clock = new MovingClock();
    private final MessageDeduplicationService service = new MessageDeduplicationService(clock);

    // the global registry has no backend in a unit test, so its meters would be no-ops
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    @BeforeEach
    void addRegistry() {
        Metrics.addRegistry(registry);
    }

    @AfterEach
    void removeRegistry() {
        Metrics.removeRegistry(registry);
    }

    @Test
    void secondCopyInsideTheWindowIsADuplicate() {
        assertFalse(service.isDuplicate("t", "m", "fp", 60));
        assertTrue(service.isDuplicate("t", "m", "fp", 60));
    }

    @Test
    void copyAfterTheWindowIsProcessedAgain() {
        assertFalse(service.isDuplicate("t", "m", "fp", 10));
        clock.advance(Duration.ofSeconds(11));
        assertFalse(service.isDuplicate("t", "m", "fp", 10));
    }

    @Test
    void windowDoesNotSlide() {
        assertFalse(service.isDuplicate("t", "m", "fp", 10));
        clock.advance(Duration.ofSeconds(6));
        assertTrue(service.isDuplicate("t", "m", "fp", 10));
        clock.advance(Duration.ofSeconds(6)); // 12 s after the first copy
        assertFalse(service.isDuplicate("t", "m", "fp", 10));
    }

    @Test
    void mappingsAndTenantsAreIndependent() {
        assertFalse(service.isDuplicate("t1", "m1", "fp", 60));
        assertFalse(service.isDuplicate("t1", "m2", "fp", 60));
        assertFalse(service.isDuplicate("t2", "m1", "fp", 60));
    }

    @Test
    void windowOfZeroDisablesTheCheck() {
        assertFalse(service.isDuplicate("t", "m", "fp", 0));
        assertFalse(service.isDuplicate("t", "m", "fp", 0));
        assertEquals(0, service.size("t", "m"));
    }

    @Test
    void windowOutsideOneToThreeThousandSixHundredFailsOpen() {
        assertTrue(MessageDeduplicationService.isValidWindow(1));
        assertTrue(MessageDeduplicationService.isValidWindow(3600));
        assertFalse(MessageDeduplicationService.isValidWindow(0));
        assertFalse(MessageDeduplicationService.isValidWindow(3601));
        assertFalse(MessageDeduplicationService.isValidWindow(-5));

        // an out-of-range window is neither checked nor recorded, so the repeat is processed
        assertFalse(service.isDuplicate("t", "m", "fp", 7200));
        assertFalse(service.isDuplicate("t", "m", "fp", 7200));
        assertEquals(0, service.size("t", "m"));
    }

    @Test
    void clearMappingForgetsRecordedKeys() {
        assertFalse(service.isDuplicate("t", "m", "fp", 60));
        assertTrue(service.isDuplicate("t", "m", "fp", 60));
        service.clearMapping("t", "m");
        assertFalse(service.isDuplicate("t", "m", "fp", 60));
    }

    @Test
    void evictExpiredRemovesOldEntriesAndEmptyMappings() {
        service.isDuplicate("t", "m", "a", 5);
        service.isDuplicate("t", "m", "b", 600);
        clock.advance(Duration.ofSeconds(10));
        service.evictExpired("t");
        assertEquals(1, service.size("t", "m"));
        clock.advance(Duration.ofSeconds(700));
        service.evictExpired("t");
        assertEquals(0, service.size("t", "m"));
    }

    @Test
    void fullStoreFailsOpen() {
        for (int i = 0; i < MessageDeduplicationService.MAX_ENTRIES_PER_MAPPING; i++) {
            service.isDuplicate("t", "m", "fp" + i, 60);
        }
        assertFalse(service.isDuplicate("t", "m", "overflow", 60));
        assertFalse(service.isDuplicate("t", "m", "overflow", 60), "overflow is not recorded");
        assertTrue(service.isDuplicate("t", "m", "fp0", 60), "recorded fingerprints still match");
    }

    @Test
    void fullStoreWarnsOncePerIntervalAndCountsTheUncheckedMessages() {
        var logger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(MessageDeduplicationService.class);
        var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            for (int i = 0; i < MessageDeduplicationService.MAX_ENTRIES_PER_MAPPING; i++) {
                service.isDuplicate("t", "m", "fp" + i, 3600);
            }
            for (int i = 0; i < 50; i++) {
                service.isDuplicate("t", "m", "over" + i, 3600);
            }
            assertEquals(1, appender.list.size(), "one warning for the whole flood");
            clock.advance(Duration.ofSeconds(61));
            service.isDuplicate("t", "m", "over-later", 3600);
            service.isDuplicate("t", "m", "over-later2", 3600);
            assertEquals(2, appender.list.size(), "a new warning after the interval");
            // 49 messages after the first warning, plus the one that triggered the second
            assertTrue(appender.list.get(1).getFormattedMessage().contains("50 message(s)"),
                    appender.list.get(1).getFormattedMessage());
        } finally {
            logger.detachAppender(appender);
        }
    }

    @Test
    void allMappingsTogetherStayUnderTheGlobalLimit() {
        var limited = new MessageDeduplicationService(clock, 10);
        for (int i = 0; i < 4; i++) {
            limited.isDuplicate("t1", "m1", "a" + i, 60);
            limited.isDuplicate("t1", "m2", "b" + i, 60);
            limited.isDuplicate("t2", "m1", "c" + i, 60);
        }
        int held = limited.size("t1", "m1") + limited.size("t1", "m2") + limited.size("t2", "m1");
        assertEquals(10, held, "12 keys sent, the limit holds 10");
        assertFalse(limited.isDuplicate("t2", "m1", "c3", 60), "a refused key is processed, and is not recorded");
        assertFalse(limited.isDuplicate("t2", "m1", "c3", 60));
        assertTrue(limited.isDuplicate("t1", "m1", "a0", 60), "a recorded key still matches when the limit is reached");
    }

    @Test
    void globalLimitFreesRoomWhenKeysExpireOrAMappingIsCleared() {
        var limited = new MessageDeduplicationService(clock, 5);
        for (int i = 0; i < 5; i++) {
            limited.isDuplicate("t", "m1", "k" + i, 10);
        }
        assertFalse(limited.isDuplicate("t", "m2", "new", 60));
        assertEquals(0, limited.size("t", "m2"), "full: not recorded");
        clock.advance(Duration.ofSeconds(11)); // all expired; the recount runs at most once per second
        assertFalse(limited.isDuplicate("t", "m2", "new", 60));
        assertTrue(limited.isDuplicate("t", "m2", "new", 60), "room again, so it is recorded");
        limited.clearMapping("t", "m2");
        assertFalse(limited.isDuplicate("t", "m2", "again", 60));
        assertTrue(limited.isDuplicate("t", "m2", "again", 60));
    }

    @Test
    void globalLimitWarnsOncePerInterval() {
        var logger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(MessageDeduplicationService.class);
        var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            var limited = new MessageDeduplicationService(clock, 3);
            for (int i = 0; i < 40; i++) {
                limited.isDuplicate("t", "m" + (i % 4), "k" + i, 3600);
            }
            assertEquals(1, appender.list.size(), "one warning for the flood");
            assertTrue(appender.list.get(0).getFormattedMessage().contains("all mappings together"));
        } finally {
            logger.detachAppender(appender);
        }
    }

    @Test
    void concurrentCopiesOfOneMessageLetExactlyOnePass() throws Exception {
        int threads = 32;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger passed = new AtomicInteger();
        for (int i = 0; i < threads; i++) {
            pool.submit(() -> {
                start.await();
                if (!service.isDuplicate("t", "m", "same", 60)) {
                    passed.incrementAndGet();
                }
                return null;
            });
        }
        start.countDown();
        pool.shutdown();
        assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
        assertEquals(1, passed.get());
    }

    @Test
    void fingerprintIs128BitsOfHex() {
        String fp = MessageDeduplicationService.fingerprint("d1|t1");
        assertEquals(32, fp.length());
        assertEquals(fp, MessageDeduplicationService.fingerprint("d1|t1"));
        assertNotEquals(fp, MessageDeduplicationService.fingerprint("d1|t2"));
    }

    @Test
    void keyTextIsTheSameForTheSameValueInBothRuntimes() {
        assertEquals("abc", MessageDeduplicationService.keyText("abc"));
        assertEquals("5", MessageDeduplicationService.keyText(5));
        assertEquals("5", MessageDeduplicationService.keyText(5L));
        assertEquals("5", MessageDeduplicationService.keyText(5.0), "JavaScript prints 5.0 as 5");
        assertEquals("1.5", MessageDeduplicationService.keyText(1.5));
        assertEquals("true", MessageDeduplicationService.keyText(true));
        assertNull(MessageDeduplicationService.keyText(null));
    }

    @Test
    void keyTextOfObjectsDoesNotDependOnMemberOrder() {
        var first = new LinkedHashMap<String, Object>();
        first.put("b", List.of(1, 2.0));
        first.put("a", "x\"y");
        var second = new LinkedHashMap<String, Object>();
        second.put("a", "x\"y");
        second.put("b", List.of(1.0, 2));
        assertEquals("{\"a\":\"x\\\"y\",\"b\":[1,2]}", MessageDeduplicationService.keyText(first));
        assertEquals(MessageDeduplicationService.keyText(first), MessageDeduplicationService.keyText(second));
    }

    @Test
    void fullStoreScansForExpiredKeysAtMostOncePerInterval() {
        for (int i = 0; i < MessageDeduplicationService.MAX_ENTRIES_PER_MAPPING; i++) {
            service.isDuplicate("t", "m", "fp" + i, 1);
        }
        clock.advance(Duration.ofMillis(1500)); // every key has expired
        assertFalse(service.isDuplicate("t", "m", "new1", 60), "the scan frees room, so the key is recorded");
        assertTrue(service.isDuplicate("t", "m", "new1", 60));
        assertEquals(1, service.size("t", "m"));
    }

    @Test
    void concurrentCleanupAndClearNeverLoseARecordedKey() throws Exception {
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads + 1);
        AtomicBoolean running = new AtomicBoolean(true);
        pool.submit(() -> {
            while (running.get()) {
                service.evictExpired("t"); // removes the mapping map whenever it is empty
            }
            return null;
        });
        CountDownLatch done = new CountDownLatch(threads);
        for (int i = 0; i < threads; i++) {
            final int id = i;
            pool.submit(() -> {
                for (int n = 0; n < 5000; n++) {
                    String fp = "k" + id + "-" + n;
                    service.isDuplicate("t", "m", fp, 600);
                    assertTrue(service.isDuplicate("t", "m", fp, 600), "the key just recorded must be found");
                }
                done.countDown();
                return null;
            });
        }
        assertTrue(done.await(30, TimeUnit.SECONDS));
        running.set(false);
        pool.shutdown();
    }

    @Test
    void releaseGivesTheKeyBackSoTheRetryPasses() {
        var first = service.check("t", "m", "fp", 60);
        assertFalse(first.duplicate());
        assertTrue(service.isDuplicate("t", "m", "fp", 60));
        first.claim().release();
        assertFalse(service.isDuplicate("t", "m", "fp", 60), "the retry is processed");
    }

    @Test
    void aRepeatHasNoClaimToRelease() {
        service.check("t", "m", "fp", 60);
        assertNull(service.check("t", "m", "fp", 60).claim());
        assertNull(service.check("t", "m", "fp", 7200).claim(), "a failed-open check has none either");
    }

    @Test
    void aLateReleaseDoesNotUndoANewerRecording() {
        var old = service.check("t", "m", "fp", 60).claim();
        service.clearMapping("t", "m");
        clock.advance(Duration.ofMillis(5));
        assertFalse(service.isDuplicate("t", "m", "fp", 60)); // a newer message records the same key
        old.release();
        assertTrue(service.isDuplicate("t", "m", "fp", 60), "the newer recording survives");
    }

    @Test
    void aLateReleaseDoesNotUndoARecordingMadeInTheSameMillisecond() {
        var old = service.check("t", "m", "fp", 60).claim();
        service.clearMapping("t", "m");
        // the clock does not move: the new recording has the same expiry as the old one
        assertFalse(service.isDuplicate("t", "m", "fp", 60));
        old.release();
        assertTrue(service.isDuplicate("t", "m", "fp", 60), "only the recording of the old claim could be removed");
    }

    @Test
    void anEquivalentNumberIsOneKeyWhateverItsJavaType() {
        String plain = "1000000000000000";
        assertEquals(plain, MessageDeduplicationService.keyText(1000000000000000L));
        assertEquals(plain, MessageDeduplicationService.keyText(1.0E15));
        assertEquals(plain, MessageDeduplicationService.keyText(new BigDecimal("1E+15")));
        assertEquals("12345678901234567000", MessageDeduplicationService.keyText(1.2345678901234567E19));
        assertEquals("0.1", MessageDeduplicationService.keyText(0.1));
        assertEquals("-2.5", MessageDeduplicationService.keyText(-2.5));
        assertEquals("0", MessageDeduplicationService.keyText(-0.0));
        assertEquals("NaN", MessageDeduplicationService.keyText(Double.NaN));
    }

    @Test
    void clearAndRemoveTenantDropEverything() {
        service.isDuplicate("t", "m", "fp", 60);
        service.isDuplicate("t", "m", "fp", 60);
        service.clearMapping("t", "m");
        assertEquals(0, service.size("t", "m"));
        service.isDuplicate("t", "m", "fp", 60);
        service.removeTenant("t");
        assertEquals(0, service.size("t", "m"));
    }

    private static double metric(String name, String tenant) {
        var meter = Metrics.globalRegistry.find(name).tag("tenant", tenant).meter();
        if (meter == null) {
            return Double.NaN;
        }
        return meter instanceof Counter c ? c.count()
                : ((Gauge) meter).value();
    }

    @Test
    void metricsReportMappingsEntriesMemoryAndDropsPerTenant() {
        String tenant = "metricsTenant";
        service.isDuplicate(tenant, "m1", "a", 60);
        service.isDuplicate(tenant, "m1", "b", 60);
        service.isDuplicate(tenant, "m2", "a", 60);
        service.isDuplicate(tenant, "m2", "a", 60); // repeat
        service.isDuplicate("otherTenant", "m1", "a", 60);

        assertEquals(2, metric("dynmapper_deduplication_mappings", tenant));
        assertEquals(3, metric("dynmapper_deduplication_entries", tenant));
        assertEquals(3.0 * MessageDeduplicationService.ESTIMATED_BYTES_PER_ENTRY,
                metric("dynmapper_deduplication_memory_bytes", tenant));
        assertEquals(1, metric("dynmapper_deduplication_dropped_total", tenant));
        assertEquals(1, metric("dynmapper_deduplication_mappings", "otherTenant"));

        service.removeTenant(tenant);
        service.removeTenant("otherTenant");
    }

    @Test
    void metricsDropOutWhenAMappingGoesIdleAndWhenTheTenantIsRemoved() {
        String tenant = "metricsIdleTenant";
        service.isDuplicate(tenant, "m", "a", 10);
        clock.advance(Duration.ofSeconds(11));
        service.evictExpired(tenant);
        assertEquals(0, metric("dynmapper_deduplication_mappings", tenant));
        assertEquals(0, metric("dynmapper_deduplication_entries", tenant));

        service.removeTenant(tenant);
        assertTrue(Double.isNaN(metric("dynmapper_deduplication_entries", tenant)), "no meter for a removed tenant");
    }

    private static double unchecked(String tenant, String limit) {
        var c = Metrics.globalRegistry.find("dynmapper_deduplication_unchecked_total")
                .tag("tenant", tenant).tag("limit", limit).counter();
        return c == null ? Double.NaN : c.count();
    }

    @Test
    void uncheckedCounterCountsMessagesSkippedBecauseTheTotalLimitIsFull() {
        String tenant = "metricsFullTenant";
        var limited = new MessageDeduplicationService(clock, 2);
        limited.isDuplicate(tenant, "m", "a", 60);
        limited.isDuplicate(tenant, "m", "b", 60);
        assertEquals(0, unchecked(tenant, "total"));

        limited.isDuplicate(tenant, "m", "c", 60);
        limited.isDuplicate(tenant, "m", "d", 60);
        assertEquals(2, unchecked(tenant, "total"));
        assertEquals(0, unchecked(tenant, "mapping"));

        limited.removeTenant(tenant);
        assertTrue(Double.isNaN(unchecked(tenant, "total")), "no meter for a removed tenant");
    }

    @Test
    void uncheckedCounterCountsMessagesSkippedBecauseTheMappingStoreIsFull() {
        String tenant = "metricsFullMappingTenant";
        for (int i = 0; i < MessageDeduplicationService.MAX_ENTRIES_PER_MAPPING; i++) {
            service.isDuplicate(tenant, "m", "k" + i, 3600);
        }
        service.isDuplicate(tenant, "m", "overflow", 3600);
        assertEquals(1, unchecked(tenant, "mapping"));
        assertEquals(0, unchecked(tenant, "total"));
        service.removeTenant(tenant);
    }
}
