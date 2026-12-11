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
package one.tomorrow.transactionaloutbox.service;

import one.tomorrow.transactionaloutbox.repository.OutboxRepository;
import one.tomorrow.transactionaloutbox.publisher.MessagePublisherFactory;
import one.tomorrow.transactionaloutbox.publisher.MessagePublisher;
import one.tomorrow.transactionaloutbox.metrics.quarkus.MicrometerOutboxMetrics;
import one.tomorrow.transactionaloutbox.metrics.OutboxMetrics;
import one.tomorrow.transactionaloutbox.config.TransactionalOutboxConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class OutboxProcessorBacklogTest {
    @Test
    void lockLossRemovesBacklogAndReacquisitionStartsFresh() throws Exception {
        var repository = mock(OutboxRepository.class);
        var lock = mock(OutboxLockService.class);
        var factory = mock(MessagePublisherFactory.class);
        when(factory.create()).thenReturn(mock(MessagePublisher.class));
        var config = mock(TransactionalOutboxConfig.class);
        when(config.enabled()).thenReturn(true);
        when(config.eventSource()).thenReturn("source");
        when(config.lockOwnerId()).thenReturn("owner");
        when(config.processingInterval()).thenReturn(Duration.ofHours(1));
        when(config.cleanup()).thenReturn(Optional.empty());
        var metricsConfig = mock(TransactionalOutboxConfig.MetricsConfig.class);
        var backlog = mock(TransactionalOutboxConfig.BacklogConfig.class);
        when(config.metrics()).thenReturn(Optional.of(metricsConfig));
        when(metricsConfig.backlog()).thenReturn(Optional.of(backlog));
        when(backlog.interval()).thenReturn(Optional.of(Duration.ofMillis(10)));
        when(backlog.countLimit()).thenReturn(7);
        when(lock.getLockTimeout()).thenReturn(Duration.ofHours(1));
        when(lock.acquireOrRefreshLock(anyString())).thenReturn(true);
        when(lock.runWithLock(anyString(), any())).thenReturn(true);
        when(repository.getPendingMetrics(7)).thenReturn(new OutboxMetrics.Pending(3, Instant.now()));
        var registry = new SimpleMeterRegistry();
        try {
            var processor = new OutboxProcessor(config, repository, factory, lock, null,
                    new MicrometerOutboxMetrics(registry));
            try {
                awaitCount(registry);
                when(lock.runWithLock(anyString(), any())).thenReturn(false);
                var process = OutboxProcessor.class.getDeclaredMethod("processOutboxWithLock");
                process.setAccessible(true);
                process.invoke(processor);
                assertNull(registry.find("outbox.pending").gauge());
                assertEquals(0, registry.get("outbox.processor.active").gauge().value());
                var acquire = OutboxProcessor.class.getDeclaredMethod("tryLockAcquisition", boolean.class);
                acquire.setAccessible(true);
                acquire.invoke(processor, false);
                awaitCount(registry);
                assertEquals(1, registry.get("outbox.processor.active").gauge().value());
            } finally {
                processor.close();
                assertNull(registry.find("outbox.pending").gauge());
            }
        } finally {
            registry.close();
        }
    }

    private static void awaitCount(SimpleMeterRegistry registry) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
        while (System.nanoTime() < deadline) {
            var gauge = registry.find("outbox.pending").gauge();
            if (gauge != null && gauge.value() == 3) return;
            Thread.sleep(5);
        }
        fail("Lock holder did not sample backlog");
    }
}
