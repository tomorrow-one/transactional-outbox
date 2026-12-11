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

import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;

/** Framework-independent instrumentation, bound separately for each processor. */
public interface OutboxMetrics {
    OutboxMetrics NOOP = new OutboxMetrics() {};
    ProcessorMetrics NOOP_PROCESSOR = new ProcessorMetrics() {
        @Override public boolean enabled() { return false; }
    };
    Backlog NOOP_BACKLOG = new Backlog() {};
    Attempt NOOP_ATTEMPT = success -> {};

    /** Count is capped. firstCreated belongs to the first pending record in ID order. */
    record Pending(long count, Instant firstCreated) {}

    interface Attempt {
        void complete(boolean success);
    }

    interface Backlog extends AutoCloseable {
        default void record(Pending pending) {}
        default void failed() {}
        @Override default void close() {}
    }

    interface ProcessorMetrics extends AutoCloseable {
        /** A custom implementation that forgets to override this is still used, not silently
         *  replaced by the no-op; {@link #NOOP_PROCESSOR} overrides it to false. */
        default boolean enabled() { return true; }
        default Attempt startPublish() { return NOOP_ATTEMPT; }
        default void active(boolean active) {}
        default Backlog openBacklog() { return NOOP_BACKLOG; }
        @Override default void close() {}
    }

    default ProcessorMetrics bind(String eventSource) { return NOOP_PROCESSOR; }

    Logger logger = LoggerFactory.getLogger(OutboxMetrics.class);

    /** Instrumentation failures must not change delivery or lock management. */
    static ProcessorMetrics bindSafely(OutboxMetrics metrics, String source) {
        final ProcessorMetrics delegate;
        try {
            delegate = metrics == null ? NOOP_PROCESSOR : metrics.bind(source);
            if (delegate == null || !delegate.enabled()) return NOOP_PROCESSOR;
        } catch (RuntimeException e) {
            logger.warn("OutboxMetrics.bind failed for source {}, falling back to no-op instrumentation", source, e);
            return NOOP_PROCESSOR;
        }
        // Each flag below logs the first failure of its own kind for this binding, then stays
        // quiet, so a persistently broken registry warns once instead of flooding the log on
        // every publish attempt or sampling tick.
        AtomicBoolean startPublishFailureLogged = new AtomicBoolean();
        AtomicBoolean completeFailureLogged = new AtomicBoolean();
        AtomicBoolean activeFailureLogged = new AtomicBoolean();
        AtomicBoolean openBacklogFailureLogged = new AtomicBoolean();
        AtomicBoolean backlogRecordFailureLogged = new AtomicBoolean();
        AtomicBoolean backlogMarkFailedFailureLogged = new AtomicBoolean();
        AtomicBoolean backlogCloseFailureLogged = new AtomicBoolean();
        AtomicBoolean closeFailureLogged = new AtomicBoolean();
        return new ProcessorMetrics() {
            @Override public boolean enabled() { return true; }
            @Override public Attempt startPublish() {
                try {
                    Attempt attempt = delegate.startPublish();
                    return success -> {
                        try { attempt.complete(success); }
                        catch (RuntimeException e) { warnOnce(completeFailureLogged, "Attempt.complete", source, e); }
                    };
                } catch (RuntimeException e) {
                    warnOnce(startPublishFailureLogged, "startPublish", source, e);
                    return NOOP_ATTEMPT;
                }
            }
            @Override public void active(boolean active) {
                try { delegate.active(active); }
                catch (RuntimeException e) { warnOnce(activeFailureLogged, "active", source, e); }
            }
            @Override public Backlog openBacklog() {
                try {
                    Backlog backlog = delegate.openBacklog();
                    return new Backlog() {
                        @Override public void record(Pending pending) {
                            try { backlog.record(pending); }
                            catch (RuntimeException e) { warnOnce(backlogRecordFailureLogged, "Backlog.record", source, e); }
                        }
                        @Override public void failed() {
                            try { backlog.failed(); }
                            catch (RuntimeException e) { warnOnce(backlogMarkFailedFailureLogged, "Backlog.failed", source, e); }
                        }
                        @Override public void close() {
                            try { backlog.close(); }
                            catch (RuntimeException e) { warnOnce(backlogCloseFailureLogged, "Backlog.close", source, e); }
                        }
                    };
                } catch (RuntimeException e) {
                    warnOnce(openBacklogFailureLogged, "openBacklog", source, e);
                    return NOOP_BACKLOG;
                }
            }
            @Override public void close() {
                try { delegate.close(); }
                catch (RuntimeException e) { warnOnce(closeFailureLogged, "close", source, e); }
            }
        };
    }

    private static void warnOnce(AtomicBoolean logged, String op, String source, RuntimeException e) {
        if (logged.compareAndSet(false, true))
            logger.warn("OutboxMetrics.{} failed for source {}, instrumentation for this failure site is now" +
                    " a no-op; further occurrences are not logged again", op, source, e);
    }
}
