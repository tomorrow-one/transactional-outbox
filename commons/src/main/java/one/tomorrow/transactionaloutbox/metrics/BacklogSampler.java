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

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** Owned by a processor. Each lock tenure owns its own gauge registration. */
public final class BacklogSampler implements AutoCloseable {
    private static final Logger logger = LoggerFactory.getLogger(BacklogSampler.class);

    private final OutboxMetrics.ProcessorMetrics metrics;
    private final BacklogSettings settings;
    private final Supplier<CompletionStage<OutboxMetrics.Pending>> query;
    private ScheduledExecutorService executor;
    private Tenure tenure;
    private boolean inFlight;
    private boolean closed;

    public BacklogSampler(OutboxMetrics.ProcessorMetrics metrics, BacklogSettings settings,
            Supplier<CompletionStage<OutboxMetrics.Pending>> query) {
        this.metrics = metrics;
        this.settings = settings;
        this.query = query;
    }

    public synchronized void activeChanged(boolean active) {
        if (closed) return;
        metrics.active(active);
        if (!active) {
            removeTenure();
        } else if (tenure == null && settings != null && metrics.enabled()) {
            if (executor == null) {
                executor = Executors.newSingleThreadScheduledExecutor(task -> {
                    Thread thread = new Thread(task, "outbox-backlog");
                    thread.setDaemon(true);
                    return thread;
                });
            }
            Tenure next = new Tenure(metrics.openBacklog());
            tenure = next;
            next.schedule = executor.scheduleWithFixedDelay(() -> sample(next), 0,
                    settings.interval().toMillis(), TimeUnit.MILLISECONDS);
        }
    }

    private void sample(Tenure expected) {
        synchronized (this) {
            if (closed || tenure != expected || inFlight) return;
            inFlight = true;
        }
        try {
            query.get().whenComplete((pending, error) -> complete(expected, pending, error));
        } catch (Throwable e) {
            logger.warn("Backlog sampling query failed", e);
            complete(expected, null, e);
        }
    }

    private synchronized void complete(Tenure expected, OutboxMetrics.Pending pending, Throwable error) {
        try {
            if (!closed && tenure == expected) {
                if (error == null && pending != null) expected.gauges.record(pending);
                else expected.gauges.failed();
            }
        } finally {
            // A query from a previous tenure still owns the permit until it completes.
            inFlight = false;
        }
    }

    private void removeTenure() {
        if (tenure == null) return;
        Tenure previous = tenure;
        tenure = null;
        previous.schedule.cancel(false);
        previous.gauges.close();
    }

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        removeTenure();
        metrics.active(false);
        metrics.close();
        if (executor != null) executor.shutdownNow();
    }

    private static final class Tenure {
        private final OutboxMetrics.Backlog gauges;
        private ScheduledFuture<?> schedule;
        private Tenure(OutboxMetrics.Backlog gauges) { this.gauges = gauges; }
    }
}
