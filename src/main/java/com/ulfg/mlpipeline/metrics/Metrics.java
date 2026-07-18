package com.ulfg.mlpipeline.metrics;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Central metrics registry.
 *
 * Every counter is an AtomicLong because increments are read-modify-write
 * operations: with plain long fields, concurrent '++' from many threads loses
 * updates (atomicity failure). AtomicLong uses CAS (compare-and-swap) hardware
 * instructions -> each increment is indivisible AND immediately visible to
 * other threads (atomicity + visibility in one tool, no locks).
 */
public final class Metrics {

    private final long startNanos = System.nanoTime();

    // -- rubric: throughput / completed / failed / rejected / delayed work ----
    public final AtomicLong received      = new AtomicLong(); // requests that reached /analyze
    public final AtomicLong completed     = new AtomicLong(); // pipeline finished (incl. fallback)
    public final AtomicLong rejected      = new AtomicLong(); // refused at admission (429) -> intentional overload behavior
    public final AtomicLong validationErr = new AtomicLong(); // bad input (400)
    public final AtomicLong mlCalls       = new AtomicLong(); // calls sent across the network boundary
    public final AtomicLong mlFailures    = new AtomicLong(); // timeouts / 5xx / connect errors from ML service
    public final AtomicLong fallbackUsed  = new AtomicLong(); // degraded-mode completions
    public final AtomicLong duplicateHits = new AtomicLong(); // idempotency cache hits

    // -- rubric: latency p50/p95/p99 ------------------------------------------
    public final LatencyRecorder latency = new LatencyRecorder(10_000);

    public double uptimeSeconds() {
        return (System.nanoTime() - startNanos) / 1_000_000_000.0;
    }

    /** Completed requests per second since process start. */
    public double throughputPerSec() {
        double up = uptimeSeconds();
        return up <= 0 ? 0 : completed.get() / up;
    }

    /** Renders everything as JSON for the /metrics endpoint and the load tester. */
    public String toJson(int inFlight, int validateQueueDepth, int storeQueueDepth) {
        LatencyRecorder.Snapshot s = latency.snapshot();
        return "{"
                + "\"uptimeSec\":" + String.format("%.1f", uptimeSeconds())
                + ",\"received\":" + received.get()
                + ",\"completed\":" + completed.get()
                + ",\"rejected\":" + rejected.get()
                + ",\"validationErrors\":" + validationErr.get()
                + ",\"mlCalls\":" + mlCalls.get()
                + ",\"mlFailures\":" + mlFailures.get()
                + ",\"fallbackUsed\":" + fallbackUsed.get()
                + ",\"duplicateHits\":" + duplicateHits.get()
                + ",\"inFlight\":" + inFlight
                + ",\"validateQueueDepth\":" + validateQueueDepth
                + ",\"storeQueueDepth\":" + storeQueueDepth
                + ",\"throughputPerSec\":" + String.format("%.1f", throughputPerSec())
                + ",\"latency\":{\"samples\":" + s.sampleCount()
                + ",\"p50\":" + s.p50() + ",\"p95\":" + s.p95()
                + ",\"p99\":" + s.p99() + ",\"max\":" + s.max() + "}"
                + "}";
    }
}
