/**
 * Copyright 2026 Tomorrow GmbH @ https://tomorrow.one
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *          http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package one.tomorrow.transactionaloutbox.metrics;

import org.junit.jupiter.api.Test;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import static org.junit.jupiter.api.Assertions.*;

class BacklogSamplerTest {
    private final BacklogSettings settings = new BacklogSettings(Duration.ofMillis(10), 100);

    @Test
    void disabledAndInactiveProcessorsNeverQuery() throws Exception {
        var metrics = new RecordingMetrics();
        var queries = new AtomicInteger();
        try (var disabled = new BacklogSampler(metrics, null, () -> { queries.incrementAndGet(); return null; });
                var noop = new BacklogSampler(OutboxMetrics.NOOP_PROCESSOR, settings, () -> { queries.incrementAndGet(); return null; });
                var inactive = new BacklogSampler(metrics, settings, () -> { queries.incrementAndGet(); return null; })) {
            disabled.activeChanged(true);
            noop.activeChanged(true);
            inactive.activeChanged(false);
            Thread.sleep(50);
            assertEquals(0, queries.get());
            assertTrue(metrics.registrations.isEmpty());
        }
    }

    @Test
    void handoverRemovesGaugesAndRejectsOldResultsWithoutOverlappingQueries() throws Exception {
        var metrics = new RecordingMetrics();
        var queries = new AtomicInteger();
        var oldResult = new CompletableFuture<OutboxMetrics.Pending>();
        var currentResult = new CompletableFuture<OutboxMetrics.Pending>();
        try (var sampler = new BacklogSampler(metrics, settings,
                () -> queries.incrementAndGet() == 1 ? oldResult : currentResult)) {
            sampler.activeChanged(true);
            await(() -> queries.get() == 1);
            var oldGauge = metrics.registrations.get(0);
            sampler.activeChanged(true);
            assertEquals(1, metrics.registrations.size());
            sampler.activeChanged(false);
            assertTrue(oldGauge.closed);
            assertFalse(metrics.active);
            sampler.activeChanged(true);
            var currentGauge = metrics.registrations.get(1);
            Thread.sleep(40);
            assertEquals(1, queries.get());
            oldResult.complete(new OutboxMetrics.Pending(99, Instant.now()));
            await(() -> queries.get() == 2);
            assertNull(oldGauge.pending);
            assertNull(currentGauge.pending);
            currentResult.complete(new OutboxMetrics.Pending(3, Instant.now()));
            await(() -> currentGauge.pending != null);
            assertEquals(3, currentGauge.pending.count());
            sampler.activeChanged(false);
            assertTrue(currentGauge.closed);
            int stopped = queries.get();
            Thread.sleep(40);
            assertEquals(stopped, queries.get());
        }
        assertTrue(metrics.closed);
        assertFalse(metrics.active);
    }

    @Test
    void failedQueryRecoversAndCloseIsTerminal() throws Exception {
        var metrics = new RecordingMetrics();
        var queries = new AtomicInteger();
        var pending = new CompletableFuture<OutboxMetrics.Pending>();
        var sampler = new BacklogSampler(metrics, settings, () -> queries.incrementAndGet() == 1
                ? CompletableFuture.failedFuture(new IllegalStateException("database unavailable")) : pending);
        sampler.activeChanged(true);
        await(() -> metrics.registrations.get(0).failures == 1);
        await(() -> queries.get() == 2);
        var gauges = metrics.registrations.get(0);
        sampler.close();
        sampler.close();
        sampler.activeChanged(true);
        pending.complete(new OutboxMetrics.Pending(5, Instant.now()));
        assertNull(gauges.pending);
        assertTrue(gauges.closed);
        assertEquals(1, metrics.registrations.size());
        assertEquals(1, metrics.closeCalls);
    }

    @Test
    void onlyActiveReplicaSamples() throws Exception {
        var first = new RecordingMetrics();
        var second = new RecordingMetrics();
        var firstQueries = new AtomicInteger();
        var secondQueries = new AtomicInteger();
        try (var a = new BacklogSampler(first, settings, () -> {
                    firstQueries.incrementAndGet(); return CompletableFuture.completedFuture(new OutboxMetrics.Pending(0, null));
                });
                var b = new BacklogSampler(second, settings, () -> {
                    secondQueries.incrementAndGet(); return CompletableFuture.completedFuture(new OutboxMetrics.Pending(0, null));
                })) {
            a.activeChanged(true);
            await(() -> firstQueries.get() > 0);
            assertEquals(0, secondQueries.get());
            assertTrue(second.registrations.isEmpty());
            a.activeChanged(false);
            b.activeChanged(true);
            await(() -> secondQueries.get() > 0);
            assertTrue(first.registrations.get(0).closed);
        }
    }

    @Test
    void faultyInstrumentationDoesNotEscapeIntoProcessor() {
        var bound = OutboxMetrics.bindSafely(new OutboxMetrics() {
            public ProcessorMetrics bind(String source) {
                return new ProcessorMetrics() {
                    public boolean enabled() { return true; }
                    public Attempt startPublish() { return ok -> { throw new IllegalStateException(); }; }
                    public void active(boolean active) { throw new IllegalStateException(); }
                    public Backlog openBacklog() { throw new IllegalStateException(); }
                    public void close() { throw new IllegalStateException(); }
                };
            }
        }, "source");
        assertDoesNotThrow(() -> bound.startPublish().complete(true));
        assertDoesNotThrow(() -> bound.active(true));
        assertDoesNotThrow(() -> bound.openBacklog().record(new OutboxMetrics.Pending(1, Instant.now())));
        assertDoesNotThrow(bound::close);
    }

    /* The scheduled sampling task must survive a query that throws an Error, not just a
     * RuntimeException: an uncaught Throwable escaping the scheduled task silently cancels all
     * future ticks, and inFlight is never reset, so sampling would be wedged forever. */
    @Test
    void queryThrowingErrorDoesNotPermanentlyBlockSampling() throws Exception {
        var metrics = new RecordingMetrics();
        var queries = new AtomicInteger();
        try (var sampler = new BacklogSampler(metrics, settings, () -> {
                if (queries.incrementAndGet() == 1) throw new StackOverflowError("boom");
                return CompletableFuture.completedFuture(new OutboxMetrics.Pending(5, Instant.now()));
            })) {
            sampler.activeChanged(true);
            await(() -> queries.get() == 1);
            await(() -> metrics.registrations.get(0).failures == 1);
            await(() -> queries.get() >= 2);
            await(() -> metrics.registrations.get(0).pending != null);
            assertEquals(5, metrics.registrations.get(0).pending.count());
        }
    }

    @Test
    void rejectsInvalidSettings() {
        assertThrows(IllegalArgumentException.class, () -> new BacklogSettings(Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> new BacklogSettings(Duration.ofSeconds(1), 0));
    }

    private static void await(BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(5);
        assertTrue(condition.getAsBoolean());
    }

    private static final class RecordingMetrics implements OutboxMetrics.ProcessorMetrics {
        private final List<RecordingBacklog> registrations = new CopyOnWriteArrayList<>();
        private volatile boolean active;
        private boolean closed;
        private int closeCalls;
        public boolean enabled() { return true; }
        public void active(boolean value) { active = value; }
        public OutboxMetrics.Backlog openBacklog() {
            var backlog = new RecordingBacklog();
            registrations.add(backlog);
            return backlog;
        }
        public void close() { closed = true; closeCalls++; }
    }

    private static final class RecordingBacklog implements OutboxMetrics.Backlog {
        private volatile OutboxMetrics.Pending pending;
        private volatile boolean closed;
        private volatile int failures;
        public void record(OutboxMetrics.Pending value) { pending = value; }
        public void failed() { failures++; }
        public void close() { closed = true; }
    }
}
