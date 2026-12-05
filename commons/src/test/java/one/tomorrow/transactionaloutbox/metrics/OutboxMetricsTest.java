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

import one.tomorrow.transactionaloutbox.metrics.OutboxMetrics.Attempt;
import one.tomorrow.transactionaloutbox.metrics.OutboxMetrics.Backlog;
import one.tomorrow.transactionaloutbox.metrics.OutboxMetrics.Pending;
import one.tomorrow.transactionaloutbox.metrics.OutboxMetrics.ProcessorMetrics;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A swallowed instrumentation failure must still surface once, not disappear without a trace. */
class OutboxMetricsTest {

    @Test
    void bindFailureIsLoggedEveryTime() {
        OutboxMetrics broken = new OutboxMetrics() {
            @Override public ProcessorMetrics bind(String eventSource) {
                throw new IllegalStateException("registry unavailable");
            }
        };
        String output = captureStderr(() -> {
            OutboxMetrics.bindSafely(broken, "orders");
            OutboxMetrics.bindSafely(broken, "orders");
        });
        // bind() only runs once per processor startup, so every failure is worth its own line.
        assertEquals(2, countOccurrences(output, "WARN"));
        assertTrue(output.contains("orders"));
    }

    @Test
    void startPublishFailureIsLoggedOnlyOnce() {
        ProcessorMetrics safe = bindBrokenProcessorMetrics(new ProcessorMetrics() {
            @Override public boolean enabled() { return true; }
            @Override public Attempt startPublish() { throw new IllegalStateException("boom"); }
        });
        String output = captureStderr(() -> {
            safe.startPublish();
            safe.startPublish();
            safe.startPublish();
        });
        assertEquals(1, countOccurrences(output, "WARN"));
        assertTrue(output.contains("startPublish"));
    }

    @Test
    void completeFailureIsLoggedOnlyOnce() {
        ProcessorMetrics safe = bindBrokenProcessorMetrics(new ProcessorMetrics() {
            @Override public boolean enabled() { return true; }
            @Override public Attempt startPublish() {
                return success -> { throw new IllegalStateException("boom"); };
            }
        });
        String output = captureStderr(() -> {
            safe.startPublish().complete(true);
            safe.startPublish().complete(false);
        });
        assertEquals(1, countOccurrences(output, "WARN"));
        assertTrue(output.contains("Attempt.complete"));
    }

    @Test
    void activeFailureIsLoggedOnlyOnce() {
        ProcessorMetrics safe = bindBrokenProcessorMetrics(new ProcessorMetrics() {
            @Override public boolean enabled() { return true; }
            @Override public void active(boolean active) { throw new IllegalStateException("boom"); }
        });
        String output = captureStderr(() -> {
            safe.active(true);
            safe.active(false);
        });
        assertEquals(1, countOccurrences(output, "WARN"));
        assertTrue(output.contains(".active"));
    }

    @Test
    void openBacklogFailureIsLoggedOnlyOnce() {
        ProcessorMetrics safe = bindBrokenProcessorMetrics(new ProcessorMetrics() {
            @Override public boolean enabled() { return true; }
            @Override public Backlog openBacklog() { throw new IllegalStateException("boom"); }
        });
        String output = captureStderr(() -> {
            safe.openBacklog();
            safe.openBacklog();
        });
        assertEquals(1, countOccurrences(output, "WARN"));
        assertTrue(output.contains("openBacklog"));
    }

    @Test
    void backlogRecordAndFailedFailuresAreEachLoggedOnlyOnce() {
        ProcessorMetrics safe = bindBrokenProcessorMetrics(new ProcessorMetrics() {
            @Override public boolean enabled() { return true; }
            @Override public Backlog openBacklog() {
                return new Backlog() {
                    @Override public void record(Pending pending) { throw new IllegalStateException("boom"); }
                    @Override public void failed() { throw new IllegalStateException("boom"); }
                };
            }
        });
        Backlog backlog = safe.openBacklog();
        String output = captureStderr(() -> {
            backlog.record(new Pending(1, Instant.now()));
            backlog.record(new Pending(2, Instant.now()));
            backlog.failed();
            backlog.failed();
        });
        assertEquals(2, countOccurrences(output, "WARN"));
        assertTrue(output.contains("Backlog.record"));
        assertTrue(output.contains("Backlog.failed"));
    }

    @Test
    void closeFailuresAreLoggedOnlyOnce() {
        ProcessorMetrics safe = bindBrokenProcessorMetrics(new ProcessorMetrics() {
            @Override public boolean enabled() { return true; }
            @Override public Backlog openBacklog() {
                return new Backlog() {
                    @Override public void close() { throw new IllegalStateException("boom"); }
                };
            }
            @Override public void close() { throw new IllegalStateException("boom"); }
        });
        Backlog backlog = safe.openBacklog();
        String output = captureStderr(() -> {
            backlog.close();
            backlog.close();
            safe.close();
            safe.close();
        });
        assertEquals(2, countOccurrences(output, "WARN"));
        assertTrue(output.contains("Backlog.close"));
        assertTrue(output.contains("OutboxMetrics.close"));
    }

    /* A ProcessorMetrics implementation that doesn't override enabled() must be treated as
     * enabled, not silently replaced by the no-op in bindSafely. */
    @Test
    void processorMetricsWithoutEnabledOverrideIsTreatedAsEnabled() {
        AtomicBoolean invoked = new AtomicBoolean();
        ProcessorMetrics custom = new ProcessorMetrics() {
            @Override public Attempt startPublish() { invoked.set(true); return success -> {}; }
        };
        ProcessorMetrics safe = bindBrokenProcessorMetrics(custom);
        safe.startPublish();
        assertTrue(invoked.get());
    }

    @Test
    void noopProcessorIsNeverEnabled() {
        assertFalse(OutboxMetrics.NOOP_PROCESSOR.enabled());
    }

    private static ProcessorMetrics bindBrokenProcessorMetrics(ProcessorMetrics brokenDelegate) {
        OutboxMetrics metrics = new OutboxMetrics() {
            @Override public ProcessorMetrics bind(String eventSource) { return brokenDelegate; }
        };
        return OutboxMetrics.bindSafely(metrics, "orders");
    }

    private static String captureStderr(Runnable action) {
        PrintStream original = System.err;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        System.setErr(new PrintStream(captured, true, StandardCharsets.UTF_8));
        try {
            action.run();
        } finally {
            System.setErr(original);
        }
        return captured.toString(StandardCharsets.UTF_8);
    }

    private static int countOccurrences(String haystack, String needle) {
        int count = 0, index = 0;
        while ((index = haystack.indexOf(needle, index)) != -1) {
            count++;
            index += needle.length();
        }
        return count;
    }
}
