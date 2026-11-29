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
package one.tomorrow.transactionaloutbox.quarkus.deployment;

import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.test.QuarkusExtensionTest;
import jakarta.inject.Inject;
import one.tomorrow.transactionaloutbox.metrics.OutboxMetrics;
import one.tomorrow.transactionaloutbox.config.TransactionalOutboxConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import static org.junit.jupiter.api.Assertions.*;

class MicrometerWiringTest {
    @RegisterExtension
    static final QuarkusExtensionTest app = new QuarkusExtensionTest()
            .withConfigurationResource("application-test.properties")
            .overrideConfigKey("one.tomorrow.transactional-outbox.enabled", "false")
            .overrideConfigKey("quarkus.kafka.devservices.enabled", "false");

    @Inject OutboxMetrics metrics;
    @Inject MeterRegistry registry;
    @Inject TransactionalOutboxConfig config;

    @Test
    void automaticallyInjectsMicrometerWithoutEnablingPolling() {
        assertTrue(config.metrics().flatMap(TransactionalOutboxConfig.MetricsConfig::backlog)
                .flatMap(TransactionalOutboxConfig.BacklogConfig::interval).isEmpty());
        var backend = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        var composite = assertInstanceOf(io.micrometer.core.instrument.composite.CompositeMeterRegistry.class, registry);
        composite.add(backend);
        try (var bound = metrics.bind("wiring-test")) {
            assertTrue(bound.enabled());
            bound.startPublish().complete(true);
            assertEquals(1, registry.get("outbox.publish.duration").tag("source", "wiring-test")
                    .tag("outcome", "success").timer().count());
            assertNull(registry.find("outbox.pending").tag("source", "wiring-test").gauge());
        } finally {
            composite.remove(backend);
            backend.close();
        }
    }
}
