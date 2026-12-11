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

import io.quarkus.test.QuarkusExtensionTest;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import one.tomorrow.transactionaloutbox.metrics.OutboxMetrics;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import static org.junit.jupiter.api.Assertions.assertSame;

/** Verifies the documented way to replace the Micrometer adapter with a custom {@link OutboxMetrics}. */
class CustomOutboxMetricsTest {

    static final OutboxMetrics CUSTOM = new OutboxMetrics() {};

    @RegisterExtension
    static final QuarkusExtensionTest app = new QuarkusExtensionTest()
            .withApplicationRoot(jar -> jar.addClass(CustomOutboxMetricsProducer.class))
            .withConfigurationResource("application-test.properties")
            .overrideConfigKey("one.tomorrow.transactional-outbox.enabled", "false")
            .overrideConfigKey("quarkus.kafka.devservices.enabled", "false")
            .overrideConfigKey("quarkus.arc.exclude-types",
                    "one.tomorrow.transactionaloutbox.metrics.quarkus.MicrometerOutboxMetricsProducer");

    @Inject OutboxMetrics metrics;

    @Test
    void customProducerReplacesMicrometerAdapter() {
        assertSame(CUSTOM, metrics);
    }

    static class CustomOutboxMetricsProducer {
        @Produces @Singleton
        OutboxMetrics metrics() { return CUSTOM; }
    }
}
