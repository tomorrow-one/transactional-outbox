/**
 * Copyright 2022 Tomorrow GmbH @ https://tomorrow.one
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

import lombok.Builder;
import lombok.Getter;
import one.tomorrow.transactionaloutbox.metrics.OutboxMetrics;
import one.tomorrow.transactionaloutbox.metrics.BacklogSettings;
import one.tomorrow.transactionaloutbox.metrics.BacklogSampler;
import lombok.Value;
import one.tomorrow.transactionaloutbox.commons.Longs;
import one.tomorrow.transactionaloutbox.model.OutboxRecord;
import one.tomorrow.transactionaloutbox.repository.OutboxLockRepository;
import one.tomorrow.transactionaloutbox.repository.OutboxRepository;
import one.tomorrow.transactionaloutbox.tracing.NoopTracingService;
import one.tomorrow.transactionaloutbox.tracing.TracingService;
import one.tomorrow.transactionaloutbox.tracing.TracingService.TraceOutboxRecordProcessingResult;
import org.apache.kafka.clients.producer.Callback;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.config.AutowireCapableBeanFactory;

import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;

import static java.time.Instant.now;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static one.tomorrow.transactionaloutbox.commons.KafkaHeaders.HEADERS_SEQUENCE_NAME;
import static one.tomorrow.transactionaloutbox.commons.KafkaHeaders.HEADERS_SOURCE_NAME;

public class OutboxProcessor {

    @FunctionalInterface
    public interface KafkaProducerFactory {
        KafkaProducer<String, byte[]> createKafkaProducer();
    }

    /** If provided, the outbox will be cleaned up in the given interval, i.e. outbox records will be
     * deleted if they were processed before `ǹow - retention`. */
    @Value
    @Builder
    public static class CleanupSettings {
        Duration interval;
        Duration retention;
    }

    private static final int BATCH_SIZE = 100;

    private static final Logger logger = LoggerFactory.getLogger(OutboxProcessor.class);

    private final OutboxLockService lockService;
    private final String lockOwnerId;
    private final OutboxRepository repository;
    private final KafkaProducerFactory producerFactory;
    private final Duration processingInterval;
    private final ScheduledExecutorService executor;
    private final ScheduledExecutorService cleanupExecutor;
    private final byte[] eventSource;
    private final TracingService tracingService;
    private final OutboxMetrics.ProcessorMetrics metrics;
    private final BacklogSampler backlogSampler;
    private KafkaProducer<String, byte[]> producer;
    @Getter
    private volatile boolean active;
    private volatile boolean closed;
    private Instant lastLockAckquisitionAttempt;

    private ScheduledFuture<?> schedule;
    private ScheduledFuture<?> cleanupSchedule;

    public OutboxProcessor(
            OutboxRepository repository,
            KafkaProducerFactory producerFactory,
            Duration processingInterval,
            Duration lockTimeout,
            String lockOwnerId,
            String eventSource,
            AutowireCapableBeanFactory beanFactory) {
        this(repository, producerFactory, processingInterval, lockTimeout, lockOwnerId, eventSource, null, null, beanFactory);
    }

    public OutboxProcessor(
            OutboxRepository repository,
            KafkaProducerFactory producerFactory,
            Duration processingInterval,
            Duration lockTimeout,
            String lockOwnerId,
            String eventSource,
            CleanupSettings cleanupSettings,
            TracingService tracingService,
            AutowireCapableBeanFactory beanFactory) {
        this(repository, producerFactory, processingInterval, lockTimeout, lockOwnerId, eventSource,
                cleanupSettings, tracingService, beanFactory, OutboxMetrics.NOOP);
    }

    public OutboxProcessor(
            OutboxRepository repository,
            KafkaProducerFactory producerFactory,
            Duration processingInterval,
            Duration lockTimeout,
            String lockOwnerId,
            String eventSource,
            CleanupSettings cleanupSettings,
            TracingService tracingService,
            AutowireCapableBeanFactory beanFactory, OutboxMetrics metrics) {
        this(repository, producerFactory, processingInterval, lockTimeout, lockOwnerId, eventSource, cleanupSettings, tracingService, beanFactory, metrics, null);
    }

    public OutboxProcessor(
            OutboxRepository repository,
            KafkaProducerFactory producerFactory,
            Duration processingInterval,
            Duration lockTimeout,
            String lockOwnerId,
            String eventSource,
            CleanupSettings cleanupSettings,
            TracingService tracingService,
            AutowireCapableBeanFactory beanFactory, OutboxMetrics metrics, BacklogSettings backlogSettings) {
        logger.info("Starting outbox processor with lockOwnerId {}, source {} and processing interval {} ms and producer factory {}",
                lockOwnerId, eventSource, processingInterval.toMillis(), producerFactory);
        this.repository = repository;
        this.processingInterval = processingInterval;
        OutboxLockRepository lockRepository = beanFactory.getBean(OutboxLockRepository.class);
        OutboxLockService rawLockService = new OutboxLockService(lockRepository, lockTimeout);
        this.lockService = (OutboxLockService) beanFactory.initializeBean(rawLockService, "OutboxLockService");
        this.lockOwnerId = lockOwnerId;
        this.eventSource = eventSource.getBytes();
        this.tracingService = tracingService != null ? tracingService : new NoopTracingService();
        this.producerFactory = producerFactory;
        producer = producerFactory.createKafkaProducer();

        executor = Executors.newSingleThreadScheduledExecutor();

        // Bind after every fallible step above: if bean lookup or producer creation throws, no
        // gauge is left registered for a construction attempt that never produced a working
        // processor (Micrometer would otherwise keep returning that orphaned gauge on a retry
        // with the same registry and source).
        this.metrics = OutboxMetrics.bindSafely(metrics, eventSource);
        this.backlogSampler = new BacklogSampler(this.metrics, backlogSettings,
                () -> java.util.concurrent.CompletableFuture.completedFuture(repository.getPendingMetrics(backlogSettings.countLimit())));

        // Must run before the cleanup schedule is set up below: it starts lock acquisition and,
        // through setActive(), backlog sampling on another thread, and both must only begin
        // once every field above is assigned. A container @PostConstruct hook would not do
        // instead, since callers may construct this processor directly, without a Spring context.
        tryLockAcquisition();
        // Set up after the initial lock acquisition attempt completes, so cleanup's first run
        // (initial delay 0) doesn't race that attempt and find active == false, which would
        // skip cleanup until the next interval.
        cleanupExecutor = cleanupSettings != null ? setupCleanupSchedule(repository, cleanupSettings) : null;
    }

    private ScheduledExecutorService setupCleanupSchedule(OutboxRepository repository, CleanupSettings cleanupSettings) {
        final ScheduledExecutorService es = Executors.newSingleThreadScheduledExecutor();
        cleanupSchedule = es.scheduleAtFixedRate(() -> {
            if (active) {
                Instant processedBefore = now().minus(cleanupSettings.getRetention());
                logger.info("Cleaning up outbox records processed before {}", processedBefore);
                repository.deleteOutboxRecordByProcessedNotNullAndProcessedIsBefore(processedBefore);
            }
        }, 0, cleanupSettings.getInterval().toMillis(), MILLISECONDS);
        return es;
    }

    private void scheduleProcessing() {
        if (executor.isShutdown())
            logger.info("Not scheduling processing for lockOwnerId {} (executor is shutdown)", lockOwnerId);
        else
            schedule = executor.schedule(this::processOutboxWithLock, processingInterval.toMillis(), MILLISECONDS);
    }

    private void scheduleTryLockAcquisition() {
        if (executor.isShutdown())
            logger.info("Not scheduling acquisition of outbox lock for lockOwnerId {} (executor is shutdown)", lockOwnerId);
        else
            schedule = executor.schedule(this::tryLockAcquisition, lockService.getLockTimeout().toMillis(), MILLISECONDS);
    }

    @PreDestroy
    public synchronized void close() {
        if (closed) return;
        closed = true;
        setActive(false);
        backlogSampler.close();
        logger.info("Stopping OutboxProcessor with lockOwnerId {}.", lockOwnerId);
        if (schedule != null)
            schedule.cancel(false);
        executor.shutdown();

        if (cleanupSchedule != null)
            cleanupSchedule.cancel(false);
        if (cleanupExecutor != null)
            cleanupExecutor.shutdown();

        producer.close();
        // Release unconditionally: a transient failure while refreshing the lock may have
        // flipped active to false already, even though this instance might still own the lock
        // in the database. releaseLock is scoped to lockOwnerId, so it's a no-op otherwise.
        lockService.releaseLock(lockOwnerId);
    }

    private void tryLockAcquisition() {
        if (closed) return;
        try {
            boolean originalActive = active;
            logger.debug("{} trying to acquire outbox lock", lockOwnerId);
            boolean acquired = lockService.acquireOrRefreshLock(lockOwnerId);
            synchronized (this) {
                if (closed) {
                    if (acquired) lockService.releaseLock(lockOwnerId);
                    return;
                }
                setActive(acquired);
            }
            lastLockAckquisitionAttempt = now();
            if (active) {
                if (originalActive)
                    logger.debug("{} acquired outbox lock, starting to process outbox", lockOwnerId);
                else
                    logger.info("{} acquired outbox lock, starting to process outbox", lockOwnerId);

                processOutboxWithLock();
            }
            else
                scheduleTryLockAcquisition();
        } catch (Exception e) {
            setActive(false);
            logger.warn("Failed trying lock acquisition or processing the outbox, trying again in {}", lockService.getLockTimeout(), e);
            scheduleTryLockAcquisition();
        }
    }

    private synchronized void setActive(boolean value) {
        active = value && !closed;
        backlogSampler.activeChanged(active);
    }

    private void processOutboxWithLock() {
        if (closed) return;
        if (!active)
            throw new IllegalStateException("processOutbox must only be run when in active state");

        if (now().isAfter(lastLockAckquisitionAttempt.plus(lockService.getLockTimeout().dividedBy(2)))) {
            tryLockAcquisition();
            return;
        }

        boolean couldRunWithLock = tryProcessOutbox();
        if (couldRunWithLock) {
            scheduleProcessing();
        } else {
            logger.info("Lock was lost, changing to inactive, now trying to acquire lock in {} ms", lockService.getLockTimeout().toMillis());
            setActive(false);
            scheduleTryLockAcquisition();
        }

    }

    private boolean tryProcessOutbox() {
        boolean couldRunWithLock = false;
        try {
            couldRunWithLock = lockService.runWithLock(lockOwnerId, () -> {
                try {
                    processOutbox();
                } catch (Throwable e) {
                    recreateProducer(e);
                }
            });
        } catch (Exception e) {
            logger.warn("Caught exception when trying to run with lock.", e);
        }
        return couldRunWithLock;
    }

    /** Synchronized with {@link #close()}, so that no producer is created that would never be closed. */
    private synchronized void recreateProducer(Throwable cause) {
        if (closed) {
            logger.debug("Not recreating producer for lockOwnerId {}, processor is closed: {}", lockOwnerId, cause.toString());
            return;
        }
        logger.warn("Recreating producer, due to failure while processing outbox.", cause);
        producer.close();
        producer = producerFactory.createKafkaProducer();
    }

    void processOutbox() {
        repository.getUnprocessedRecords(BATCH_SIZE)
                .stream()
                .map(this::process)
                .toList() // collect to List (so that map is completed for all items before awaiting futures), to use producer internal batching
                .forEach(OutboxProcessor::await);
    }

    private Future<RecordMetadata> process(OutboxRecord outboxRecord) {
        TraceOutboxRecordProcessingResult tracingResult = tracingService.traceOutboxRecordProcessing(outboxRecord);
        OutboxMetrics.Attempt attempt = metrics.startPublish();
        Callback callback = (metadata, exception) -> {
            attempt.complete(exception == null);
            if (exception != null) {
                logger.warn("Failed to publish {}", outboxRecord, exception);
                tracingResult.publishFailed(exception);
            } else {
                logger.info("Sent record to kafka: {}", outboxRecord);
                repository.updateProcessed(outboxRecord.getId(), now());
                tracingResult.publishCompleted();
            }
        };
        try {
            return producer.send(toProducerRecord(outboxRecord, tracingResult.getHeaders()), callback);
        } catch (RuntimeException e) {
            // send() failed synchronously, so the callback above is never invoked for this record.
            attempt.complete(false);
            tracingResult.publishFailed(e);
            throw e;
        }
    }

    private static void await(Future<?> future) {
        try {
            future.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(e);
        } catch (ExecutionException e) {
            throw new RuntimeException(e);
        }
    }

    private ProducerRecord<String, byte[]> toProducerRecord(OutboxRecord outboxRecord, Map<String, String> headers) {
        ProducerRecord<String, byte[]> producerRecord = new ProducerRecord<>(
                outboxRecord.getTopic(),
                outboxRecord.getKey(),
                outboxRecord.getValue()
        );
        if (headers != null && !headers.isEmpty()) {
            headers.forEach((k, v) -> producerRecord.headers().add(k, v.getBytes()));
        }
        producerRecord.headers().add(HEADERS_SEQUENCE_NAME, Longs.toByteArray(outboxRecord.getId()));
        producerRecord.headers().add(HEADERS_SOURCE_NAME, eventSource);
        return producerRecord;
    }

}
