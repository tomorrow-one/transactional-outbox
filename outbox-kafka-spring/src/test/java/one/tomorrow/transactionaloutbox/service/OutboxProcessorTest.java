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

import one.tomorrow.transactionaloutbox.model.OutboxRecord;
import one.tomorrow.transactionaloutbox.repository.OutboxRepository;
import one.tomorrow.transactionaloutbox.service.OutboxProcessor.KafkaProducerFactory;
import one.tomorrow.transactionaloutbox.tracing.TracingService;
import one.tomorrow.transactionaloutbox.tracing.TracingService.TraceOutboxRecordProcessingResult;
import org.apache.kafka.clients.producer.Callback;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.TopicPartition;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatcher;
import org.springframework.beans.factory.config.AutowireCapableBeanFactory;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static java.lang.Thread.sleep;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.*;

@SuppressWarnings("unchecked")
public class OutboxProcessorTest {

    private final OutboxRepository repository = mock(OutboxRepository.class);

    private final KafkaProducerFactory producerFactory = mock(KafkaProducerFactory.class);

    private final AutowireCapableBeanFactory beanFactory = mock(AutowireCapableBeanFactory.class);

    private final KafkaProducer<String, byte[]> producer = mock(KafkaProducer.class);

    private final OutboxRecord record1 = mock(OutboxRecord.class, RETURNS_MOCKS);
    private final OutboxRecord record2 = mock(OutboxRecord.class, RETURNS_MOCKS);
    private final List<OutboxRecord> records = List.of(record1, record2);

    private final Future<RecordMetadata> future1 = mock(Future.class);
    private final Future<RecordMetadata> future2 = mock(Future.class);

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
    public void setup() {
        when(producerFactory.createKafkaProducer()).thenReturn(producer);

        OutboxLockService lockService = mock(OutboxLockService.class);
        when(lockService.getLockTimeout()).thenReturn(Duration.ZERO);
        when(beanFactory.initializeBean(any(), anyString())).thenReturn(lockService);

        processor = new OutboxProcessor(
                repository,
                producerFactory,
                Duration.ZERO,
                Duration.ZERO,
                "lockOwnerId",
                "eventSource",
                null, null, beanFactory, metrics);

        when(record1.getId()).thenReturn(1L);
        when(record1.getKey()).thenReturn("r1");
        when(record2.getId()).thenReturn(2L);
        when(record2.getKey()).thenReturn("r2");
    }

    /* Stops the lock acquisition loop, which would otherwise fill the heap with recorded mock invocations */
    @AfterEach
    public void tearDown() {
        processor.close();
    }

    /* Verifies, that all items are submitted to producer.send before the first future.get() is invoked */
    @Test
    public void processOutboxShouldUseProducerInternalBatching() throws ExecutionException, InterruptedException {
        when(repository.getUnprocessedRecords(anyInt())).thenReturn(records);

        AtomicInteger sendCounter = new AtomicInteger(0);

        when(producer.send(argThat(matching(record1)), any())).thenAnswer(invocation -> {
            sendCounter.incrementAndGet();
            sleep(10);
            return future1;
        });
        when(producer.send(argThat(matching(record2)), any())).thenAnswer(invocation -> {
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
    public void processOutboxShouldSetProcessedOnlyOnSuccess() {
        when(repository.getUnprocessedRecords(anyInt())).thenReturn(records);

        RecordMetadata metadata = new RecordMetadata(new TopicPartition("t", -1), -1, -1, -1, -1, -1);

        when(producer.send(argThat(matching(record1)), any())).thenAnswer(invocation -> {
            Callback callback = (Callback) invocation.getArguments()[1];
            callback.onCompletion(metadata, new RuntimeException("simulated exception"));
            return future1;
        });
        when(producer.send(argThat(matching(record2)), any())).thenAnswer(invocation -> {
            Callback callback = (Callback) invocation.getArguments()[1];
            callback.onCompletion(metadata, null);
            return future2;
        });

        processor.processOutbox();

        verify(repository, never()).updateProcessed(eq(record1.getId()), any());
        verify(repository).updateProcessed(eq(record2.getId()), any());
        assertEquals(1, successfulPublishes.get());
        assertEquals(1, failedPublishes.get());
    }

    /* The first cleanup run has initial delay 0. If the cleanup schedule is set up before lock
     * acquisition even starts, that first run races the (slow) initial lock acquisition and
     * finds active == false, so it's skipped until the next interval.
     *
     * The initial lock acquisition is held open on a latch so the test controls precisely when
     * it completes, instead of racing real sleeps against the scheduler. */
    @Test
    public void cleanupShouldRunShortlyAfterTheInitialLockAcquisitionCompletes() throws InterruptedException {
        processor.close();

        OutboxLockService lockService = mock(OutboxLockService.class);
        when(lockService.getLockTimeout()).thenReturn(Duration.ofSeconds(10));
        when(lockService.runWithLock(anyString(), any())).thenReturn(true);

        CountDownLatch acquisitionStarted = new CountDownLatch(1);
        CountDownLatch releaseAcquisition = new CountDownLatch(1);
        when(lockService.acquireOrRefreshLock(anyString())).thenAnswer(invocation -> {
            acquisitionStarted.countDown();
            releaseAcquisition.await(5, TimeUnit.SECONDS);
            return true;
        });
        when(beanFactory.initializeBean(any(), anyString())).thenReturn(lockService);

        CountDownLatch cleanupRan = new CountDownLatch(1);
        when(repository.deleteOutboxRecordByProcessedNotNullAndProcessedIsBefore(any()))
                .thenAnswer(invocation -> {
                    cleanupRan.countDown();
                    return null;
                });

        OutboxProcessor.CleanupSettings cleanupSettings = OutboxProcessor.CleanupSettings.builder()
                .interval(Duration.ofMillis(500))
                .retention(Duration.ZERO)
                .build();

        Thread constructorThread = new Thread(() -> processor = new OutboxProcessor(
                repository, producerFactory, Duration.ofMillis(50), Duration.ofSeconds(10),
                "lockOwnerId", "eventSource", cleanupSettings, null, beanFactory, metrics));
        constructorThread.start();

        assertTrue(acquisitionStarted.await(2, TimeUnit.SECONDS), "lock acquisition never started");
        // give a wasted initial cleanup tick (the bug) a window to fire while acquisition is
        // still pending, before we let the acquisition complete.
        sleep(100);
        releaseAcquisition.countDown();

        assertTrue(cleanupRan.await(150, TimeUnit.MILLISECONDS),
                "cleanup's first run (initial delay 0) must be scheduled only after the initial" +
                        " lock acquisition completes, not race it and get skipped until the next" +
                        " 500ms interval");
        constructorThread.join(2000);
    }

    /* If a later lock refresh fails transiently (e.g. a DB blip), this instance may still own
     * the lock in the database. close() must still try to release it, so another replica does
     * not have to wait out the full lock timeout. */
    @Test
    public void closeShouldReleaseLockEvenWhenNotCurrentlyActive() {
        processor.close();

        OutboxLockService lockService = mock(OutboxLockService.class);
        when(lockService.getLockTimeout()).thenReturn(Duration.ZERO);
        when(lockService.acquireOrRefreshLock(anyString()))
                .thenThrow(new RuntimeException("transient db failure"));
        when(beanFactory.initializeBean(any(), anyString())).thenReturn(lockService);

        processor = new OutboxProcessor(
                repository, producerFactory, Duration.ZERO, Duration.ZERO,
                "lockOwnerId", "eventSource", null, null, beanFactory, metrics);

        processor.close();

        verify(lockService).releaseLock("lockOwnerId");
    }

    /* Metrics must be bound only after every fallible construction step (bean lookup, producer
     * creation): otherwise a gauge is left registered for an attempt that never produced a
     * working processor, and Micrometer would keep returning that orphaned gauge on a retry
     * with the same registry and source. */
    @Test
    public void metricsAreNotBoundWhenProducerCreationFails() {
        processor.close();

        when(producerFactory.createKafkaProducer()).thenThrow(new RuntimeException("broker unreachable"));

        one.tomorrow.transactionaloutbox.metrics.OutboxMetrics metricsSpy =
                mock(one.tomorrow.transactionaloutbox.metrics.OutboxMetrics.class);

        assertThrows(RuntimeException.class, () -> new OutboxProcessor(
                repository, producerFactory, Duration.ZERO, Duration.ZERO,
                "lockOwnerId", "eventSource", null, null, beanFactory, metricsSpy));

        verify(metricsSpy, never()).bind(any());
    }

    /* As the send fails synchronously, the callback is never invoked, so without an explicit
     * publishFailed(e) the span started by traceOutboxRecordProcessing would never finish. */
    @Test
    public void processOutboxFinishesTracingWhenPublishThrowsSynchronously() {
        processor.close();

        TracingService tracingService = mock(TracingService.class);
        TraceOutboxRecordProcessingResult tracingResult = mock(TraceOutboxRecordProcessingResult.class);
        when(tracingService.traceOutboxRecordProcessing(any())).thenReturn(tracingResult);

        OutboxLockService lockService = mock(OutboxLockService.class);
        when(lockService.getLockTimeout()).thenReturn(Duration.ZERO);
        when(beanFactory.initializeBean(any(), anyString())).thenReturn(lockService);

        processor = new OutboxProcessor(
                repository, producerFactory, Duration.ZERO, Duration.ZERO,
                "lockOwnerId", "eventSource", null, tracingService, beanFactory, metrics);

        when(repository.getUnprocessedRecords(anyInt())).thenReturn(List.of(record1));
        when(producer.send(any(), any())).thenThrow(new RuntimeException("broker rejected record"));

        assertThrows(RuntimeException.class, processor::processOutbox);

        verify(tracingResult).publishFailed(any());
    }

    /* Verifies that a batch failing because the processor got closed meanwhile does not leak a new producer */
    @Test
    public void shouldNotRecreateProducerWhenClosedWhileProcessingOutbox() throws InterruptedException {
        CountDownLatch sendStarted = new CountDownLatch(1);
        CountDownLatch processorClosed = new CountDownLatch(1);
        CountDownLatch batchProcessed = new CountDownLatch(1);

        KafkaProducerFactory factory = mock(KafkaProducerFactory.class);
        KafkaProducer<String, byte[]> testeeProducer = mock(KafkaProducer.class);
        when(factory.createKafkaProducer()).thenReturn(testeeProducer);

        OutboxLockService lockService = mock(OutboxLockService.class);
        when(lockService.getLockTimeout()).thenReturn(Duration.ofMinutes(1));
        when(lockService.acquireOrRefreshLock(anyString())).thenReturn(true);
        when(lockService.runWithLock(anyString(), any())).thenAnswer(invocation -> {
            invocation.<Runnable>getArgument(1).run();
            if (sendStarted.getCount() == 0)
                batchProcessed.countDown();
            return true;
        });
        when(beanFactory.initializeBean(any(), anyString())).thenReturn(lockService);

        // the first batch is processed by the constructor, the second one by the executor
        when(repository.getUnprocessedRecords(anyInt())).thenReturn(List.of(), List.of(record1));
        when(testeeProducer.send(any(), any())).thenAnswer(invocation -> {
            sendStarted.countDown();
            assertTrue(processorClosed.await(5, SECONDS));
            throw new IllegalStateException("Cannot perform operation after producer has been closed");
        });

        OutboxProcessor testee = new OutboxProcessor(repository, factory, Duration.ofMillis(1), Duration.ofMinutes(1),
                "lockOwnerId", "eventSource", beanFactory);
        assertTrue(sendStarted.await(5, SECONDS));

        testee.close();
        processorClosed.countDown();

        assertTrue(batchProcessed.await(5, SECONDS));
        verify(factory, times(1)).createKafkaProducer();
        verify(testeeProducer).close();
    }

    @NotNull
    private static ArgumentMatcher<ProducerRecord<String, byte[]>> matching(OutboxRecord record) {
        return item -> {
            if (item == null)
                return false;
            return Objects.equals(item.key(), record.getKey());
        };
    }

}
