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

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import one.tomorrow.transactionaloutbox.metrics.OutboxMetrics;
import one.tomorrow.transactionaloutbox.metrics.BacklogSampler;
import one.tomorrow.transactionaloutbox.metrics.BacklogSettings;
import org.junit.jupiter.api.Test;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import static org.junit.jupiter.api.Assertions.*;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

class MicrometerOutboxMetricsTest {
    private MicrometerOutboxMetrics metrics(SimpleMeterRegistry registry) {
        var factory = new DefaultListableBeanFactory();
        factory.registerSingleton("registry", registry);
        return new MicrometerOutboxMetrics(factory.getBeanProvider(io.micrometer.core.instrument.MeterRegistry.class));
    }

    @Test
    void exposesBacklogOnlyForCurrentLockTenure() throws Exception {
        var registry = new SimpleMeterRegistry();
        var metrics = metrics(registry).bind("orders");
        var sampler = new BacklogSampler(metrics, new BacklogSettings(Duration.ofMillis(10)),
                () -> CompletableFuture.completedFuture(new OutboxMetrics.Pending(3, Instant.now().minusSeconds(60))));
        try {
            assertEquals(0, registry.get("outbox.processor.active").gauge().value());
            assertNull(registry.find("outbox.pending").gauge());
            assertNull(registry.find("outbox.oldest.pending.age").gauge());
            sampler.activeChanged(true);
            await(() -> registry.get("outbox.pending").gauge().value() == 3);
            assertTrue(registry.get("outbox.oldest.pending.age").gauge().value() >= 60);
            assertEquals(1, registry.get("outbox.processor.active").gauge().value());
            sampler.activeChanged(false);
            assertNull(registry.find("outbox.pending").gauge());
            assertNull(registry.find("outbox.oldest.pending.age").gauge());
            assertEquals(0, registry.get("outbox.processor.active").gauge().value());
            sampler.activeChanged(true);
            await(() -> registry.get("outbox.pending").gauge().value() == 3);
        } finally {
            sampler.close();
            assertNull(registry.find("outbox.pending").gauge());
            assertNull(registry.find("outbox.processor.active").gauge());
            registry.close();
        }
    }

    @Test
    void recordsPublishingWithoutEnablingDatabasePolling() {
        var registry = new SimpleMeterRegistry();
        try {
            var metrics = metrics(registry).bind("orders");
            var success = metrics.startPublish();
            success.complete(true);
            success.complete(false);
            metrics.startPublish().complete(false);
            assertEquals(1, registry.get("outbox.publish.duration").tag("outcome", "success").timer().count());
            assertEquals(1, registry.get("outbox.publish.duration").tag("outcome", "failure").timer().count());
            assertEquals(1, registry.get("outbox.publish.failures").counter().count());
            assertNull(registry.find("outbox.pending").gauge());
            metrics.close();
        } finally { registry.close(); }
    }

    @Test
    void emptyAndFailedActiveSamplesAreDistinct() {
        var registry = new SimpleMeterRegistry();
        try {
            var metrics = metrics(registry).bind("orders");
            var backlog = metrics.openBacklog();
            backlog.record(new OutboxMetrics.Pending(0, null));
            assertEquals(0, registry.get("outbox.pending").gauge().value());
            assertEquals(0, registry.get("outbox.oldest.pending.age").gauge().value());
            backlog.failed();
            assertTrue(Double.isNaN(registry.get("outbox.pending").gauge().value()));
            backlog.close();
            backlog.record(new OutboxMetrics.Pending(4, Instant.now()));
            assertNull(registry.find("outbox.pending").gauge());
            metrics.close();
        } finally { registry.close(); }
    }

    @Test
    void bindsIndependentSources() {
        var registry = new SimpleMeterRegistry();
        try {
            var service = metrics(registry);
            var orders = service.bind("orders");
            var payments = service.bind("payments");
            orders.active(true);
            assertEquals(1, registry.get("outbox.processor.active").tag("source", "orders").gauge().value());
            assertEquals(0, registry.get("outbox.processor.active").tag("source", "payments").gauge().value());
            orders.close();
            assertNotNull(registry.find("outbox.processor.active").tag("source", "payments").gauge());
            payments.close();
        } finally { registry.close(); }
    }

    /* A processor bean recreated with the same OutboxMetrics instance (context refresh,
     * @RefreshScope, shared test contexts) must bind again cleanly: bind() carries no state
     * of its own, so a prior registration's close() has nothing to leave stale for the next one. */
    @Test
    void rebindingTheSameSourceAfterCloseStaysEnabled() {
        var registry = new SimpleMeterRegistry();
        try {
            var service = metrics(registry);
            var first = service.bind("orders");
            first.active(true);
            first.startPublish().complete(true);
            first.close();
            assertNull(registry.find("outbox.processor.active").tag("source", "orders").gauge());

            var second = service.bind("orders");
            assertTrue(second.enabled());
            second.active(true);
            assertEquals(1, registry.get("outbox.processor.active").tag("source", "orders").gauge().value());
            second.startPublish().complete(true);
            assertEquals(2, registry.get("outbox.publish.duration")
                    .tag("source", "orders").tag("outcome", "success").timer().count());
            second.close();
        } finally { registry.close(); }
    }

    private static void await(BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(5);
        assertTrue(condition.getAsBoolean());
    }
    @Test
    void classpathWithoutRegistryUsesNoop() {
        try (var context = new AnnotationConfigApplicationContext()) {
            context.register(MicrometerOutboxMetrics.class, NoopOutboxMetrics.class);
            context.refresh();
            assertFalse(context.getBean(OutboxMetrics.class).bind("orders").enabled());
        }
    }

    @Test
    void contextWithoutMicrometerSelectsNoop() {
        try (var context = new AnnotationConfigApplicationContext()) {
            context.setClassLoader(new ClassLoader(getClass().getClassLoader()) {
                @Override public Class<?> loadClass(String name) throws ClassNotFoundException {
                    if (name.startsWith("io.micrometer.")) throw new ClassNotFoundException(name);
                    return super.loadClass(name);
                }
            });
            context.getBeanFactory().setBeanClassLoader(context.getClassLoader());
            context.scan(MicrometerOutboxMetrics.class.getPackageName());
            context.refresh();
            assertInstanceOf(NoopOutboxMetrics.class, context.getBean(OutboxMetrics.class));
        }
    }

    @Test
    void contextWithRegistrySelectsMicrometer() {
        var registry = new SimpleMeterRegistry();
        try (var context = new AnnotationConfigApplicationContext()) {
            context.getBeanFactory().registerSingleton("registry", registry);
            context.register(MicrometerOutboxMetrics.class, NoopOutboxMetrics.class);
            context.refresh();
            var bound = context.getBean(OutboxMetrics.class).bind("orders");
            assertTrue(bound.enabled());
            bound.close();
        } finally { registry.close(); }
    }

}
