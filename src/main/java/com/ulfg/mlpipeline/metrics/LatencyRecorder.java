package com.ulfg.mlpipeline.metrics;

import java.util.Arrays;

/**
 * Bounded ring buffer of the most recent latency samples, with on-demand
 * percentile computation.
 *
 * Thread-safety: all access goes through synchronized methods (intrinsic lock).
 * The critical sections are tiny (one array write, or one bounded copy), so a
 * plain monitor is simpler and safer than a lock-free design here. The buffer
 * is FIXED SIZE -> bounded memory regardless of how long the service runs
 * (the "no unbounded resources" rule applies to metrics too).
 */
public final class LatencyRecorder {

    private final long[] samples;
    private int count = 0;   // total samples ever recorded (guarded by 'this')
    private int next = 0;    // next write index (guarded by 'this')

    public LatencyRecorder(int capacity) {
        this.samples = new long[capacity];
    }

    /** Records one latency sample in milliseconds. O(1), overwrites oldest when full. */
    public synchronized void record(long millis) {
        samples[next] = millis;
        next = (next + 1) % samples.length;
        if (count < samples.length) count++;
    }

    /** Immutable percentile snapshot. */
    public record Snapshot(int sampleCount, long p50, long p95, long p99, long max) { }

    /** Copies the live window, sorts the copy, and derives percentiles. */
    public synchronized Snapshot snapshot() {
        if (count == 0) return new Snapshot(0, 0, 0, 0, 0);
        long[] copy = Arrays.copyOf(samples, count);
        Arrays.sort(copy);
        return new Snapshot(
                count,
                copy[idx(copy.length, 0.50)],
                copy[idx(copy.length, 0.95)],
                copy[idx(copy.length, 0.99)],
                copy[copy.length - 1]);
    }

    private static int idx(int n, double q) {
        int i = (int) Math.ceil(q * n) - 1;
        return Math.max(0, Math.min(n - 1, i));
    }
}
