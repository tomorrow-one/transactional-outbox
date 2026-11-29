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
package one.tomorrow.transactionaloutbox.reactive.service;

import one.tomorrow.transactionaloutbox.reactive.repository.OutboxRepository;
import one.tomorrow.transactionaloutbox.reactive.metrics.MicrometerOutboxMetrics;
import one.tomorrow.transactionaloutbox.metrics.BacklogSettings;
import one.tomorrow.transactionaloutbox.metrics.OutboxMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import java.time.Duration;
import java.time.Instant;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class OutboxProcessorBacklogTest {
    @Test
    void lockLossRemovesBacklogAndReacquisitionStartsFresh() throws Exception {
        var repository = mock(OutboxRepository.class);
        var lock = mock(OutboxLockService.class);
        var factory = mock(OutboxProcessor.KafkaProducerFactory.class);
        when(factory.createKafkaProducer()).thenReturn(mock(KafkaProducer.class));
        var registry = new SimpleMeterRegistry();
        var beans = new DefaultListableBeanFactory();
        beans.registerSingleton("registry", registry);
        var metrics = new MicrometerOutboxMetrics(beans.getBeanProvider(io.micrometer.core.instrument.MeterRegistry.class));
        var interval = Duration.ofHours(1);
        when(lock.acquireOrRefreshLock(anyString(), any(), anyBoolean())).thenReturn(reactor.core.publisher.Mono.just(true));
        when(lock.runWithLock(anyString(), any())).thenReturn(reactor.core.publisher.Mono.just(true));
        when(lock.releaseLock(anyString())).thenReturn(reactor.core.publisher.Mono.empty());
        when(repository.getPendingMetrics(7)).thenReturn(reactor.core.publisher.Mono.just(new OutboxMetrics.Pending(3, Instant.now())));
        var processor = new OutboxProcessor(repository, lock, factory, interval, interval, "owner", "source", 100,
                null, null, metrics, new BacklogSettings(Duration.ofMillis(10), 7));
        try {
            awaitCount(registry);
        when(lock.runWithLock(anyString(), any())).thenReturn(reactor.core.publisher.Mono.just(false));
            org.springframework.test.util.ReflectionTestUtils.invokeMethod(processor, "processOutboxWithLock");
            assertNull(registry.find("outbox.pending").gauge());
            assertEquals(0, registry.get("outbox.processor.active").gauge().value());
        when(lock.runWithLock(anyString(), any())).thenReturn(reactor.core.publisher.Mono.just(true));
            org.springframework.test.util.ReflectionTestUtils.invokeMethod(processor, "tryLockAcquisition");
            awaitCount(registry);
            assertEquals(1, registry.get("outbox.processor.active").gauge().value());
        } finally {
            processor.close();
            assertNull(registry.find("outbox.pending").gauge());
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
