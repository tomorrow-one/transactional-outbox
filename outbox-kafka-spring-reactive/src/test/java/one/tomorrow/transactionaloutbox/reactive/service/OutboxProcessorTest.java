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

import one.tomorrow.transactionaloutbox.reactive.model.OutboxRecord;
import one.tomorrow.transactionaloutbox.reactive.repository.OutboxRepository;
import one.tomorrow.transactionaloutbox.reactive.service.OutboxProcessor.KafkaProducerFactory;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.*;

@SuppressWarnings("unchecked")
class OutboxProcessorTest {

    /* Verifies that a batch failing because the processor got closed meanwhile does not leak a new producer */
    @Test
    void should_notRecreateProducer_whenClosedWhileProcessingOutbox() throws InterruptedException {
        CountDownLatch sendStarted = new CountDownLatch(1);
        CountDownLatch processorClosed = new CountDownLatch(1);
        CountDownLatch batchProcessed = new CountDownLatch(1);

        OutboxRepository repository = mock(OutboxRepository.class);
        OutboxLockService lockService = mock(OutboxLockService.class);
        KafkaProducerFactory factory = mock(KafkaProducerFactory.class);
        KafkaProducer<String, byte[]> producer = mock(KafkaProducer.class);

        when(factory.createKafkaProducer()).thenReturn(producer);
        when(lockService.acquireOrRefreshLock(anyString(), any(), anyBoolean())).thenReturn(Mono.just(true));
        when(lockService.releaseLock(anyString())).thenReturn(Mono.empty());
        when(lockService.runWithLock(anyString(), any())).thenAnswer(invocation ->
                invocation.<Mono<Void>>getArgument(1).thenReturn(true).doFinally(signal -> {
                    if (sendStarted.getCount() == 0)
                        batchProcessed.countDown();
                }));

        // the first batch is processed by the constructor, the second one by the executor
        OutboxRecord outboxRecord = OutboxRecord.builder().id(1L).topic("topic").key("key").value(new byte[]{1}).build();
        when(repository.getUnprocessedRecords(anyInt())).thenReturn(Flux.empty(), Flux.just(outboxRecord));
        when(producer.send(any(), any())).thenAnswer(invocation -> {
            sendStarted.countDown();
            assertTrue(processorClosed.await(5, SECONDS));
            throw new IllegalStateException("Cannot perform operation after producer has been closed");
        });

        OutboxProcessor testee = new OutboxProcessor(repository, lockService, factory, Duration.ofMillis(1),
                Duration.ofMinutes(1), "lockOwnerId", "eventSource");
        assertTrue(sendStarted.await(5, SECONDS));

        testee.close();
        processorClosed.countDown();

        assertTrue(batchProcessed.await(5, SECONDS));
        verify(factory, times(1)).createKafkaProducer();
        verify(producer).close(Duration.ZERO);
    }

}
