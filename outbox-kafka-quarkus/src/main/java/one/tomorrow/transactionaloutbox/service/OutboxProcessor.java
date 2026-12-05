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

import io.quarkus.runtime.Startup;
import io.smallrye.mutiny.tuples.Tuple4;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import lombok.Getter;
import one.tomorrow.transactionaloutbox.metrics.OutboxMetrics;
import one.tomorrow.transactionaloutbox.metrics.BacklogSettings;
import one.tomorrow.transactionaloutbox.metrics.BacklogSampler;
import one.tomorrow.transactionaloutbox.commons.Longs;
import one.tomorrow.transactionaloutbox.config.TransactionalOutboxConfig;
import one.tomorrow.transactionaloutbox.model.OutboxRecord;
import one.tomorrow.transactionaloutbox.publisher.KafkaProducerMessagePublisherFactory;
import one.tomorrow.transactionaloutbox.publisher.MessagePublisher;
import one.tomorrow.transactionaloutbox.publisher.MessagePublisherFactory;
import one.tomorrow.transactionaloutbox.repository.OutboxRepository;
import one.tomorrow.transactionaloutbox.tracing.NoopTracingService;
import one.tomorrow.transactionaloutbox.tracing.TracingService;
import one.tomorrow.transactionaloutbox.tracing.TracingService.TraceOutboxRecordProcessingResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;

import static java.time.Instant.now;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static one.tomorrow.transactionaloutbox.commons.KafkaHeaders.HEADERS_SEQUENCE_NAME;
import static one.tomorrow.transactionaloutbox.commons.KafkaHeaders.HEADERS_SOURCE_NAME;

@Startup
@ApplicationScoped
public class OutboxProcessor {

    private static final int BATCH_SIZE = 100;

    private static final Logger logger = LoggerFactory.getLogger(OutboxProcessor.class);

    @Getter
    private final boolean enabled;
    private final OutboxLockService lockService;

    /**
     * Returns the lock owner ID for this processor instance.
     */
    @Getter
    private final String lockOwnerId;
    private final OutboxRepository repository;
    private final MessagePublisherFactory publisherFactory;
    private final Duration processingInterval;
    private final byte[] eventSource;
    private final TracingService tracingService;
    private final OutboxMetrics.ProcessorMetrics metrics;
    private final BacklogSampler backlogSampler;
    private MessagePublisher publisher;

    /**
     * Returns whether this processor is currently active and processing the outbox.
     * An active processor has acquired the lock and is processing messages.
     */
    @Getter
    private volatile boolean active;

    /**
     * Returns whether this processor has been closed/shut down.
     */
    @Getter
    private volatile boolean closed;

    /**
     * Returns the time of the last lock acquisition attempt, or null if no attempt was made yet.
     */
    @Getter
    private volatile Instant lastLockAcquisitionAttempt;

    private final ScheduledExecutorService scheduledExecutor;
    private final ScheduledExecutorService cleanupExecutor;
    private ScheduledFuture<?> schedule;
    private ScheduledFuture<?> cleanupSchedule;

    /**
     * Constructs an {@code OutboxProcessor} to process the outbox and publish messages to Kafka.
     *
     * @param config             The {@link TransactionalOutboxConfig} containing configuration settings.
     * @param repository         The {@link OutboxRepository} to retrieve and update outbox records.
     *                           Typically, this is instantiated by the framework.
     * @param publisherFactory   A factory to create {@link MessagePublisher} instances for publishing messages.
     *                           By default, the {@link KafkaProducerMessagePublisherFactory} is used.
     * @param lockService        The {@link OutboxLockService} to manage distributed locks for processing.
     *                           Ensures only one instance processes the outbox at a time.
     * @param tracingService     The {@link TracingService} to handle distributed tracing.
     */
    public OutboxProcessor(
            TransactionalOutboxConfig config,
            OutboxRepository repository,
            MessagePublisherFactory publisherFactory,
            OutboxLockService lockService,
            TracingService tracingService) {
        this(config, repository, publisherFactory, lockService, tracingService, OutboxMetrics.NOOP);
    }

    @Inject
    public OutboxProcessor(
            TransactionalOutboxConfig config,
            OutboxRepository repository,
            MessagePublisherFactory publisherFactory,
            OutboxLockService lockService,
            TracingService tracingService, OutboxMetrics metrics) {
        BacklogSettings backlogSettings = config.metrics().flatMap(TransactionalOutboxConfig.MetricsConfig::backlog)
                .flatMap(backlog -> backlog.interval().map(interval -> new BacklogSettings(interval, backlog.countLimit())))
                .orElse(null);
        if (config.enabled())
            logger.info("Starting outbox processor with lockOwnerId {}, source {}, processing interval {} ms" +
                        " and publisher factory {}", config.lockOwnerId(), config.eventSource(), config.processingInterval().toMillis(), publisherFactory);
        else
            logger.info("Skipping outbox processor since enabled=false");

        this.enabled = config.enabled();
        this.repository = repository;
        this.lockService = lockService;
        this.processingInterval = config.processingInterval();
        this.lockOwnerId = config.lockOwnerId();
        this.eventSource = config.eventSource().getBytes();
        this.tracingService = tracingService != null ? tracingService : new NoopTracingService();
        this.publisherFactory = publisherFactory;

        if (config.enabled()) {
            // Create the publisher, the one fallible step here, before binding metrics below:
            // if it throws, no gauge is left registered for a construction attempt that never
            // produced a working processor (Micrometer would otherwise keep returning that
            // orphaned gauge on a retry with the same registry and source).
            this.publisher = publisherFactory.create();
            this.metrics = OutboxMetrics.bindSafely(metrics, config.eventSource());
            this.backlogSampler = new BacklogSampler(this.metrics, backlogSettings,
                    () -> CompletableFuture.completedFuture(repository.getPendingMetrics(backlogSettings.countLimit())));
            scheduledExecutor = Executors.newSingleThreadScheduledExecutor();
            cleanupExecutor = config.cleanup()
                    .map(cleanup -> setupCleanupSchedule(repository, cleanup))
                    .orElse(null);
            // Must stay the last statement: it starts lock acquisition and, through setActive(),
            // backlog sampling on another thread. Both must only begin once every field above is
            // assigned. A container @PostConstruct hook would not do instead, since callers may
            // construct this processor directly, without a CDI or Spring context.
            tryLockAcquisition(false);
        } else {
            this.publisher = null;
            this.metrics = OutboxMetrics.bindSafely(metrics, config.eventSource());
            this.backlogSampler = new BacklogSampler(this.metrics, backlogSettings,
                    () -> CompletableFuture.completedFuture(repository.getPendingMetrics(backlogSettings.countLimit())));
            scheduledExecutor = null;
            cleanupExecutor = null;
        }
    }

    private ScheduledExecutorService setupCleanupSchedule(OutboxRepository repository, TransactionalOutboxConfig.CleanupConfig cleanupConfig) {
        final ScheduledExecutorService es = Executors.newSingleThreadScheduledExecutor();
        cleanupSchedule = es.scheduleAtFixedRate(() -> {
            if (active) {
                Instant processedBefore = now().minus(cleanupConfig.retention());
                logger.info("Cleaning up outbox records processed before {}", processedBefore);
                repository.deleteOutboxRecordByProcessedNotNullAndProcessedIsBefore(processedBefore);
            }
        }, 0, cleanupConfig.interval().toMillis(), MILLISECONDS);
        return es;
    }

    private void scheduleProcessing() {
        if (scheduledExecutor.isShutdown())
            logger.info("Not scheduling processing for lockOwnerId {} (executor is shutdown)", lockOwnerId);
        else
            schedule = scheduledExecutor.schedule(this::processOutboxWithLock, processingInterval.toMillis(), MILLISECONDS);
    }

    private void scheduleTryLockAcquisition() {
        if (scheduledExecutor.isShutdown())
            logger.info("Not scheduling acquisition of outbox lock for lockOwnerId {} (executor is shutdown)", lockOwnerId);
        else
            schedule = scheduledExecutor.schedule(this::tryLockAcquisitionAndProcess, lockService.getLockTimeout().toMillis(), MILLISECONDS);
    }

    @PreDestroy
    public synchronized void close() {
        if (closed) return;
        closed = true;
        setActive(false);
        backlogSampler.close();
        if (enabled) {
            logger.info("Stopping OutboxProcessor.");
            if (schedule != null)
                schedule.cancel(false);
            scheduledExecutor.shutdownNow();

            if (cleanupSchedule != null)
                cleanupSchedule.cancel(false);
            if (cleanupExecutor != null)
                cleanupExecutor.shutdownNow();

            publisher.close();
            // Release unconditionally: a transient failure while refreshing the lock may have
            // flipped active to false already, even though this instance might still own the
            // lock in the database. releaseLock is scoped to lockOwnerId, so it's a no-op
            // otherwise.
            lockService.releaseLock(lockOwnerId);
        }
    }

    private void tryLockAcquisitionAndProcess() {
        tryLockAcquisition(true);
    }

    private void tryLockAcquisition(boolean processDirectlyIfLocked) {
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
            lastLockAcquisitionAttempt = now();
            if (active) {
                if (originalActive)
                    logger.debug("{} acquired outbox lock, starting to process outbox", lockOwnerId);
                else
                    logger.info("{} acquired outbox lock, starting to process outbox", lockOwnerId);

                if (processDirectlyIfLocked)
                    processOutboxWithLock();
                else
                    scheduleProcessing();
            }
            else
                scheduleTryLockAcquisition();
        } catch (Exception e) {
            setActive(false);
            if (closed) {
                logger.debug("After closed, failed to acquire outbox lock: {}", e.toString());
            } else {
                logger.warn("Failed trying lock acquisition or processing the outbox, trying again in {}", lockService.getLockTimeout(), e);
                scheduleTryLockAcquisition();
            }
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

        if (now().isAfter(lastLockAcquisitionAttempt.plus(lockService.getLockTimeout().dividedBy(2)))) {
            tryLockAcquisitionAndProcess();
            return;
        }

        boolean couldRunWithLock = tryProcessOutbox();
        if (couldRunWithLock) {
            scheduleProcessing();
        } else if (!closed) {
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
                    if (!closed) {
                        logger.warn("Recreating producer, due to failure while processing outbox.", e);
                        publisher.close();
                        publisher = publisherFactory.create();
                    }
                }
            });
        } catch (Exception e) {
            if (closed)
                logger.debug("After closed, caught exception when trying to run with lock: {}", e.toString());
            else
                logger.warn("Caught exception when trying to run with lock", e);
        }
        return couldRunWithLock;
    }

    void processOutbox() {
        logger.debug("Processing outbox");
        // Dispatch every record first (so that publish is called for all items before awaiting any
        // future), to use producer internal batching. A record whose publish() throws synchronously
        // stops dispatching (the producer may be broken), but every record already dispatched before
        // it keeps its place below, so its attempt still gets completed and, on success, is still
        // marked processed.
        List<Tuple4<OutboxRecord, TraceOutboxRecordProcessingResult, Future<?>, OutboxMetrics.Attempt>> dispatched =
                new ArrayList<>();
        RuntimeException publishFailure = null;
        for (OutboxRecord outboxRecord : repository.getUnprocessedRecords(BATCH_SIZE)) {
            OutboxMetrics.Attempt attempt = metrics.startPublish();
            TraceOutboxRecordProcessingResult tracingResult = null;
            try {
                // traceOutboxRecordProcessing is inside the try too: if it throws for this
                // record, already-dispatched records before it still get awaited and completed
                // below, exactly as when publish() throws synchronously.
                tracingResult = tracingService.traceOutboxRecordProcessing(outboxRecord);
                Future<?> futureResult = publisher.publish(
                        outboxRecord.getId(),
                        outboxRecord.getTopic(),
                        outboxRecord.getKey(),
                        outboxRecord.getValue(),
                        getHeaders(outboxRecord, tracingResult));
                dispatched.add(Tuple4.of(outboxRecord, tracingResult, futureResult, attempt));
            } catch (RuntimeException e) {
                attempt.complete(false);
                // publish() failed synchronously, so its callback (if any) is never invoked for
                // this record; tracingResult is null only if traceOutboxRecordProcessing itself
                // threw, in which case there's no span to finish.
                if (tracingResult != null) tracingResult.publishFailed(e);
                publishFailure = e;
                break;
            }
        }
        dispatched.forEach(tuple -> {
            OutboxRecord outboxRecord = tuple.getItem1();
            TraceOutboxRecordProcessingResult tracingResult = tuple.getItem2();
            Future<?> result = tuple.getItem3();
            try {
                try {
                    await(result);
                    tuple.getItem4().complete(true);
                } catch (RuntimeException e) {
                    tuple.getItem4().complete(false);
                    throw e;
                }
                logger.info("Sent record to kafka: {}", outboxRecord);
                outboxRecord.setProcessed(now());
                repository.update(outboxRecord);
                tracingResult.publishCompleted();
            } catch (RuntimeException e) {
                logger.warn("Failed to publish {}", outboxRecord, e);
                tracingResult.publishFailed(e);
            }
        });
        // Surface the synchronous publish failure only after every already-dispatched record has
        // been awaited and completed above, so the caller can still react to it (e.g. recreate the
        // producer) without that reaction discarding in-flight work.
        if (publishFailure != null) throw publishFailure;
    }

    private Map<String, byte[]> getHeaders(
            OutboxRecord outboxRecord,
            TraceOutboxRecordProcessingResult tracingResult
    ) {
        Map<String, byte[]> headers = new HashMap<>();
        if (tracingResult.getHeaders() != null) {
            tracingResult.getHeaders().forEach((key, value) ->
                    headers.put(key, value.getBytes())
            );
        }
        headers.put(HEADERS_SEQUENCE_NAME, Longs.toByteArray(outboxRecord.getId()));
        headers.put(HEADERS_SOURCE_NAME, eventSource);
        return headers;
    }

    private static void await(Future<?> future) {
        // On shutdown, close() interrupts this thread while it's awaiting. An interrupt here
        // says nothing about the future's outcome (Kafka may still acknowledge the record), so
        // retry get() instead of counting the interrupt itself as a publish failure.
        boolean interrupted = false;
        try {
            while (true) {
                try {
                    future.get();
                    return;
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
        } catch (ExecutionException e) {
            throw new RuntimeException(e);
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

}
