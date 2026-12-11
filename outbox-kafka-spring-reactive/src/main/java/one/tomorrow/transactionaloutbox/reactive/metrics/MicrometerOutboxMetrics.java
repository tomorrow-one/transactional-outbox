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
package one.tomorrow.transactionaloutbox.reactive.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.Timer;
import one.tomorrow.transactionaloutbox.metrics.OutboxMetrics;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import one.tomorrow.transactionaloutbox.commons.spring.ConditionalOnClass;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Service;

@ConditionalOnClass(MeterRegistry.class)
@Service
@Primary
public class MicrometerOutboxMetrics implements OutboxMetrics {
    private final ObjectProvider<MeterRegistry> registries;
    public MicrometerOutboxMetrics(ObjectProvider<MeterRegistry> registries) { this.registries = registries; }

    @Override
    public ProcessorMetrics bind(String eventSource) {
        MeterRegistry registry = registries.getIfAvailable();
        if (registry == null) return NOOP_PROCESSOR;
        return new BoundMetrics(registry, Tags.of("source", eventSource));
    }

    private static final class BoundMetrics implements ProcessorMetrics {
        private final MeterRegistry registry;
        private final Tags tags;
        private final Timer success;
        private final Timer failure;
        private final Counter failures;
        private final AtomicInteger active = new AtomicInteger();
        private final Gauge activeGauge;
        private final AtomicBoolean closed = new AtomicBoolean();

        private BoundMetrics(MeterRegistry registry, Tags tags) {
            this.registry = registry;
            this.tags = tags;
            success = Timer.builder("outbox.publish.duration").tags(tags).tag("outcome", "success").register(registry);
            failure = Timer.builder("outbox.publish.duration").tags(tags).tag("outcome", "failure").register(registry);
            failures = Counter.builder("outbox.publish.failures").tags(tags).register(registry);
            activeGauge = Gauge.builder("outbox.processor.active", active, AtomicInteger::get).tags(tags).register(registry);
        }

        @Override public boolean enabled() { return true; }

        @Override public Attempt startPublish() {
            Timer.Sample sample = Timer.start(registry);
            AtomicBoolean completed = new AtomicBoolean();
            return succeeded -> {
                if (completed.compareAndSet(false, true)) {
                    sample.stop(succeeded ? success : failure);
                    if (!succeeded) failures.increment();
                }
            };
        }

        @Override public void active(boolean value) { active.set(!closed.get() && value ? 1 : 0); }

        @Override public Backlog openBacklog() { return new BacklogGauges(registry, tags); }

        @Override public void close() {
            if (closed.compareAndSet(false, true)) {
                active.set(0);
                registry.remove(activeGauge);
            }
        }
    }

    private static final class BacklogGauges implements Backlog {
        private final MeterRegistry registry;
        private final Gauge count;
        private final Gauge age;
        private volatile Pending pending;
        private boolean closed;

        private BacklogGauges(MeterRegistry registry, Tags tags) {
            this.registry = registry;
            count = Gauge.builder("outbox.pending", this, BacklogGauges::count).tags(tags).register(registry);
            age = Gauge.builder("outbox.oldest.pending.age", this, BacklogGauges::age)
                    .baseUnit("seconds").tags(tags).register(registry);
        }

        private double count() {
            Pending snapshot = pending;
            return snapshot == null ? Double.NaN : snapshot.count();
        }

        private double age() {
            Pending snapshot = pending;
            if (snapshot == null) return Double.NaN;
            if (snapshot.firstCreated() == null) return 0;
            return Math.max(0, Duration.between(snapshot.firstCreated(), Instant.now()).toMillis() / 1000.0);
        }

        @Override public synchronized void record(Pending snapshot) { if (!closed) pending = snapshot; }
        @Override public synchronized void failed() { if (!closed) pending = null; }
        @Override public synchronized void close() {
            if (closed) return;
            closed = true;
            registry.remove(count);
            registry.remove(age);
        }
    }
}
