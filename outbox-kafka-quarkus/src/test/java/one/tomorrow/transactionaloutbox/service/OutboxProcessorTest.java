/**
 * Copyright 2023 Tomorrow GmbH @ https://tomorrow.one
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
package one.tomorrow.transactionaloutbox.service;

import one.tomorrow.transactionaloutbox.config.TestTransactionalOutboxConfig;
import one.tomorrow.transactionaloutbox.config.TransactionalOutboxConfig;
import one.tomorrow.transactionaloutbox.model.OutboxRecord;
import one.tomorrow.transactionaloutbox.publisher.MessagePublisher;
import one.tomorrow.transactionaloutbox.publisher.MessagePublisherFactory;
import one.tomorrow.transactionaloutbox.repository.OutboxRepository;
import one.tomorrow.transactionaloutbox.tracing.NoopTracingService;
import one.tomorrow.transactionaloutbox.tracing.TracingService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static java.lang.Thread.sleep;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

class OutboxProcessorTest {

    private final OutboxRepository repository = mock(OutboxRepository.class);
    private final OutboxLockService lockService = mock(OutboxLockService.class);
    private final MessagePublisherFactory publisherFactory = mock(MessagePublisherFactory.class);
    private final MessagePublisher publisher = mock(MessagePublisher.class);
    private final TracingService tracingService = new NoopTracingService();

    private final String key1 = "r1";
    private final OutboxRecord record1 = mock(OutboxRecord.class, RETURNS_MOCKS);
    private final String key2 = "r2";
    private final OutboxRecord record2 = mock(OutboxRecord.class, RETURNS_MOCKS);
    private final List<OutboxRecord> records = List.of(record1, record2);

    private final Future<?> future1 = mock(Future.class);
    private final Future<?> future2 = mock(Future.class);

    private final AtomicInteger successfulPublishes = new AtomicInteger();
    private final AtomicInteger failedPublishes = new AtomicInteger();
    private final one.tomorrow.transactionaloutbox.metrics.OutboxMetrics metrics =
            new one.tomorrow.transactionaloutbox.metrics.OutboxMetrics() {
                public ProcessorMetrics bind(String source) {
                    return new ProcessorMetrics() {
                        public boolean enabled() { return true; }
                        public Attempt startPublish() {
                            return success -> (success ? successfulPublishes : failedPublishes).incrementAndGet();
                        }
                    };
                }
            };
    private OutboxProcessor processor;

    @org.junit.jupiter.api.AfterEach
    void closeProcessor() { processor.close(); }


    @BeforeEach
    void setup() {
        when(publisherFactory.create()).thenReturn(publisher);
        when(lockService.getLockTimeout()).thenReturn(Duration.ZERO);

        TransactionalOutboxConfig config = TestTransactionalOutboxConfig.createConfig(
                Duration.ZERO,
                Duration.ZERO,
                "lockOwnerId",
                "eventSource"
        );

        processor = new OutboxProcessor(
                config,
                repository,
                publisherFactory,
                lockService,
                tracingService, metrics);

        when(record1.getKey()).thenReturn(key1);
        when(record2.getKey()).thenReturn(key2);
    }

    /* Verifies, that all items are submitted to producer.send before the first future.get() is invoked */
    @Test
    void processOutboxShouldUseProducerInternalBatching() throws ExecutionException, InterruptedException {
        when(repository.getUnprocessedRecords(anyInt())).thenReturn(records);

        AtomicInteger sendCounter = new AtomicInteger(0);

        when(publisher.publish(anyLong(), any(), eq(key1), any(), any())).thenAnswer(invocation -> {
            sendCounter.incrementAndGet();
            sleep(10);
            return future1;
        });
        when(publisher.publish(any(), any(), eq(key2), any(), any())).thenAnswer(invocation -> {
            sendCounter.incrementAndGet();
            sleep(10);
            return future2;
        });

        when(future1.get()).thenAnswer(invocation -> {
            assertEquals(2, sendCounter.get());
            return null;
        });

        when(future2.get()).thenAnswer(invocation -> {
            assertEquals(2, sendCounter.get());
            return null;
        });

        processor.processOutbox();
    }

    @Test
    void processOutboxShouldSetProcessedOnlyOnSuccess() throws Exception {
        when(repository.getUnprocessedRecords(anyInt())).thenReturn(records);

        when(publisher.publish(any(), any(), eq(key1), any(), any())).thenAnswer(inv -> future1);
        when(future1.get()).thenThrow(new RuntimeException("simulated exception"));

        when(publisher.publish(any(), any(), eq(key2), any(), any())).thenAnswer(inv -> future2);
        when(future2.get()).thenReturn(null);

        processor.processOutbox();

        verify(record1, never()).setProcessed(any());
        verify(repository, never()).update(record1);

        verify(record2).setProcessed(any());
        verify(repository).update(record2);
        assertEquals(1, successfulPublishes.get());
        assertEquals(1, failedPublishes.get());
    }

    /* record1's publish() succeeds and is already in flight when record2's publish() throws
     * synchronously. record1's attempt must still be completed and its record still marked
     * processed, even though record2 aborted the batch. */
    @Test
    void processOutboxCompletesAlreadyDispatchedAttemptsWhenALaterPublishThrowsSynchronously() throws Exception {
        when(repository.getUnprocessedRecords(anyInt())).thenReturn(records);

        when(publisher.publish(any(), any(), eq(key1), any(), any())).thenAnswer(inv -> future1);
        when(future1.get()).thenReturn(null);

        when(publisher.publish(any(), any(), eq(key2), any(), any()))
                .thenThrow(new RuntimeException("broker rejected record"));

        org.junit.jupiter.api.Assertions.assertThrows(RuntimeException.class, processor::processOutbox);

        verify(record1).setProcessed(any());
        verify(repository).update(record1);
        verify(record2, never()).setProcessed(any());

        assertEquals(1, successfulPublishes.get());
        assertEquals(1, failedPublishes.get());
    }

    /* If a later lock refresh fails transiently (e.g. a DB blip), this instance may still own
     * the lock in the database. close() must still try to release it, so another replica does
     * not have to wait out the full lock timeout. */
    @Test
    void closeShouldReleaseLockEvenWhenNotCurrentlyActive() {
        processor.close();

        OutboxLockService lockService = mock(OutboxLockService.class);
        when(lockService.getLockTimeout()).thenReturn(Duration.ZERO);
        when(lockService.acquireOrRefreshLock(anyString()))
                .thenThrow(new RuntimeException("transient db failure"));

        TransactionalOutboxConfig config = TestTransactionalOutboxConfig.createConfig(
                Duration.ZERO, Duration.ZERO, "lockOwnerId", "eventSource");

        processor = new OutboxProcessor(
                config, repository, publisherFactory, lockService, tracingService, metrics);

        processor.close();

        verify(lockService).releaseLock("lockOwnerId");
    }

    /* Metrics must be bound only after the fallible publisher creation: otherwise a gauge is
     * left registered for a construction attempt that never produced a working processor, and
     * Micrometer would keep returning that orphaned gauge on a retry with the same registry
     * and source. */
    @Test
    void metricsAreNotBoundWhenPublisherCreationFails() {
        processor.close();

        when(publisherFactory.create()).thenThrow(new RuntimeException("broker unreachable"));

        one.tomorrow.transactionaloutbox.metrics.OutboxMetrics metricsSpy =
                mock(one.tomorrow.transactionaloutbox.metrics.OutboxMetrics.class);

        TransactionalOutboxConfig config = TestTransactionalOutboxConfig.createConfig(
                Duration.ZERO, Duration.ZERO, "lockOwnerId", "eventSource");

        org.junit.jupiter.api.Assertions.assertThrows(RuntimeException.class, () -> new OutboxProcessor(
                config, repository, publisherFactory, lockService, tracingService, metricsSpy));

        verify(metricsSpy, never()).bind(any());
    }

    /* As the send fails synchronously, the callback is never invoked, so without an explicit
     * publishFailed(e) the span started by traceOutboxRecordProcessing would never finish. */
    @Test
    void processOutboxFinishesTracingWhenPublishThrowsSynchronously() {
        when(repository.getUnprocessedRecords(anyInt())).thenReturn(List.of(record1));

        TracingService tracingService = mock(TracingService.class);
        TracingService.TraceOutboxRecordProcessingResult tracingResult = mock(TracingService.TraceOutboxRecordProcessingResult.class);
        when(tracingService.traceOutboxRecordProcessing(any())).thenReturn(tracingResult);

        processor.close();
        processor = new OutboxProcessor(
                TestTransactionalOutboxConfig.createConfig(Duration.ZERO, Duration.ZERO, "lockOwnerId", "eventSource"),
                repository, publisherFactory, lockService, tracingService, metrics);

        when(publisher.publish(any(), any(), eq(key1), any(), any()))
                .thenThrow(new RuntimeException("broker rejected record"));

        org.junit.jupiter.api.Assertions.assertThrows(RuntimeException.class, processor::processOutbox);

        verify(tracingResult).publishFailed(any());
    }

    /* traceOutboxRecordProcessing is still called before dispatching record1. If it throws for
     * record2, record1 (already dispatched) must still be awaited and marked processed, exactly
     * as when a later publish() throws synchronously. */
    @Test
    void processOutboxCompletesAlreadyDispatchedAttemptsWhenTracingThrowsForALaterRecord() throws Exception {
        when(repository.getUnprocessedRecords(anyInt())).thenReturn(records);

        TracingService tracingService = mock(TracingService.class);
        TracingService.TraceOutboxRecordProcessingResult tracingResult1 = mock(TracingService.TraceOutboxRecordProcessingResult.class);
        when(tracingService.traceOutboxRecordProcessing(record1)).thenReturn(tracingResult1);
        when(tracingService.traceOutboxRecordProcessing(record2))
                .thenThrow(new RuntimeException("tracer unavailable"));

        processor.close();
        processor = new OutboxProcessor(
                TestTransactionalOutboxConfig.createConfig(Duration.ZERO, Duration.ZERO, "lockOwnerId", "eventSource"),
                repository, publisherFactory, lockService, tracingService, metrics);

        when(publisher.publish(any(), any(), eq(key1), any(), any())).thenAnswer(inv -> future1);
        when(future1.get()).thenReturn(null);

        org.junit.jupiter.api.Assertions.assertThrows(RuntimeException.class, processor::processOutbox);

        verify(record1).setProcessed(any());
        verify(repository).update(record1);
        verify(record2, never()).setProcessed(any());
    }

    /* On shutdown, close() interrupts this thread while it's awaiting a future. The interrupt
     * must not be counted as a publish failure; the attempt must reflect the future's actual
     * outcome, since Kafka may still acknowledge the record. */
    @Test
    void processOutboxCompletesAttemptBasedOnActualOutcomeWhenAwaitIsInterrupted() throws Exception {
        when(repository.getUnprocessedRecords(anyInt())).thenReturn(List.of(record1));

        when(publisher.publish(any(), any(), eq(key1), any(), any())).thenAnswer(inv -> future1);
        when(future1.get()).thenThrow(new InterruptedException()).thenReturn(null);

        try {
            processor.processOutbox();

            verify(record1).setProcessed(any());
            verify(repository).update(record1);
            assertEquals(1, successfulPublishes.get());
            assertEquals(0, failedPublishes.get());
        } finally {
            Thread.interrupted(); // clear the flag await() restores, so it doesn't leak into other tests
        }
    }

}
