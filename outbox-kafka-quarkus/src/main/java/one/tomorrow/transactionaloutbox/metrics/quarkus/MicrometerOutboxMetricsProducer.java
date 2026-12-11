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
package one.tomorrow.transactionaloutbox.metrics.quarkus;

import jakarta.enterprise.inject.Produces;
import jakarta.inject.Singleton;
import io.micrometer.core.instrument.MeterRegistry;
import one.tomorrow.transactionaloutbox.metrics.OutboxMetrics;

/**
 * Not a {@code @Reserve} bean, so an application with Micrometer that provides its own
 * {@link OutboxMetrics} bean gets an ambiguous dependency. To override, exclude this bean
 * (e.g. via {@code quarkus.arc.exclude-types}) rather than adding another producer for the
 * same type.
 */
public class MicrometerOutboxMetricsProducer {
    @Produces @Singleton
    public OutboxMetrics metrics(MeterRegistry registry) { return new MicrometerOutboxMetrics(registry); }
}
