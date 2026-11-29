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
package one.tomorrow.transactionaloutbox.metrics;

import io.smallrye.config.SmallRyeConfigBuilder;
import one.tomorrow.transactionaloutbox.config.TransactionalOutboxConfig;
import org.junit.jupiter.api.Test;
import java.time.Duration;
import static org.junit.jupiter.api.Assertions.*;

class BacklogConfigTest {
    private SmallRyeConfigBuilder builder() {
        return new SmallRyeConfigBuilder().withMapping(TransactionalOutboxConfig.class)
                .withDefaultValue("one.tomorrow.transactional-outbox.event-source", "test")
                .withDefaultValue("one.tomorrow.transactional-outbox.lock-owner-id", "test");
    }

    @Test
    void pollingIsAbsentByDefault() {
        var config = builder().build().getConfigMapping(TransactionalOutboxConfig.class);
        assertTrue(config.metrics().flatMap(TransactionalOutboxConfig.MetricsConfig::backlog)
                .flatMap(TransactionalOutboxConfig.BacklogConfig::interval).isEmpty());
    }

    @Test
    void intervalEnablesBacklogWithBoundedDefault() {
        var config = builder().withDefaultValue("one.tomorrow.transactional-outbox.metrics.backlog.interval", "PT10S")
                .build().getConfigMapping(TransactionalOutboxConfig.class);
        var backlog = config.metrics().orElseThrow().backlog().orElseThrow();
        assertEquals(Duration.ofSeconds(10), backlog.interval().orElseThrow());
        assertEquals(10000, backlog.countLimit());
    }
}
