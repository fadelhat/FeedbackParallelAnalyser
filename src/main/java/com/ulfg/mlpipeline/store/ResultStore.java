package com.ulfg.mlpipeline.store;

import com.ulfg.mlpipeline.pipeline.AnalyzeResult;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Bounded LRU store of completed results, keyed by requestId.
 *
 * Role 1 (storage stage): the "store" step of the 3-stage pipeline persists here.
 * Role 2 (idempotency window): a retried request with a known requestId is served
 *        from this map WITHOUT re-running inference -> duplicate-safe retries.
 *
 * Bounded on purpose: capacity-capped LRU via LinkedHashMap.removeEldestEntry,
 * so memory cannot grow without limit no matter how long the service runs.
 *
 * Thread-safety: LinkedHashMap is NOT thread-safe and its LRU relinking mutates
 * internal links even on get(), so we guard EVERY access (reads included) with
 * the intrinsic lock. Operations are O(1) map work -> the critical section is
 * tiny and this lock is never held while doing I/O (deadlock-avoidance rule:
 * never hold a lock across a blocking call).
 */
public final class ResultStore {

    private final Map<String, AnalyzeResult> lru;

    public ResultStore(int capacity) {
        // accessOrder=true -> get() refreshes recency; eldest = least recently used.
        this.lru = new LinkedHashMap<>(capacity, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, AnalyzeResult> eldest) {
                return size() > capacity;
            }
        };
    }

    public synchronized void put(AnalyzeResult result) {
        lru.put(result.requestId(), result);
    }

    /** Returns the cached result for this requestId, or null. */
    public synchronized AnalyzeResult get(String requestId) {
        return lru.get(requestId);
    }

    public synchronized int size() {
        return lru.size();
    }
}
