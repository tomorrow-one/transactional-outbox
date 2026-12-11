/**
 * Copyright 2025 Tomorrow GmbH @ https://tomorrow.one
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

import io.quarkus.arc.deployment.AdditionalBeanBuildItem;
import io.quarkus.arc.deployment.ExcludedTypeBuildItem;
import io.quarkus.deployment.metrics.MetricsCapabilityBuildItem;
import io.quarkus.runtime.metrics.MetricsFactory;
import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.Optional;
import static org.junit.jupiter.api.Assertions.*;

class MetricsRegistrationTest {
    @Test
    void missingCapabilityRegistersOnlyNoop() {
        var beans = new ArrayList<AdditionalBeanBuildItem>();
        var excluded = new ArrayList<ExcludedTypeBuildItem>();
        new TransactionalOutboxExtensionProcessor().registerMetricsBeans(Optional.empty(), beans::add, excluded::add);
        assertEquals(1, beans.size());
        assertEquals(1, excluded.size());
        assertTrue(beans.get(0).getBeanClasses().contains(
                "one.tomorrow.transactionaloutbox.metrics.quarkus.NoopOutboxMetricsProducer"));
    }

    @Test
    void anotherMetricsProviderUsesNoop() {
        var beans = new ArrayList<AdditionalBeanBuildItem>();
        var excluded = new ArrayList<ExcludedTypeBuildItem>();
        new TransactionalOutboxExtensionProcessor().registerMetricsBeans(
                Optional.of(new MetricsCapabilityBuildItem(name -> false)), beans::add, excluded::add);
        assertEquals(1, beans.size());
        assertEquals(1, excluded.size());
    }

    @Test
    void micrometerCapabilityAddsRegistryProducer() {
        var beans = new ArrayList<AdditionalBeanBuildItem>();
        var excluded = new ArrayList<ExcludedTypeBuildItem>();
        new TransactionalOutboxExtensionProcessor().registerMetricsBeans(
                Optional.of(new MetricsCapabilityBuildItem(MetricsFactory.MICROMETER::equals)), beans::add, excluded::add);
        assertEquals(2, beans.size());
        assertTrue(excluded.isEmpty());
        assertTrue(beans.get(1).getBeanClasses().contains(
                "one.tomorrow.transactionaloutbox.metrics.quarkus.MicrometerOutboxMetricsProducer"));
    }
}
