package com.ulfg.mlpipeline.pipeline;

import com.ulfg.mlpipeline.client.MlClient;
import com.ulfg.mlpipeline.core.LexiconScorer;
import com.ulfg.mlpipeline.metrics.Metrics;
import com.ulfg.mlpipeline.store.ResultStore;
import com.ulfg.mlpipeline.util.JsonUtil;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * The 3-stage analysis pipeline, composed asynchronously with CompletableFuture:
 *
 *   stage 1 VALIDATE  (cheap CPU)        -> validatePool (bounded)
 *   stage 2 INFER     (network I/O)      -> non-blocking HttpClient + timeout + FALLBACK
 *   stage 3 STORE     (cheap CPU + map)  -> storePool (bounded)
 *
 * Why different executors per stage: stages have different costs and resource
 * types (CPU vs I/O). Separate bounded pools isolate them - a slow ML service
 * cannot starve validation, and a flood of input cannot starve storing.
 * This is fan-out across stages with the queue depth of each stage observable.
 *
 * BOUNDED everywhere: each pool has a fixed thread count and a fixed-capacity
 * ArrayBlockingQueue with AbortPolicy. When a queue is full, submission throws
 * RejectedExecutionException, which the HTTP layer maps to 429 - overload is
 * an explicit, counted, intentional behavior, never silent unbounded growth.
 *
 * IDEMPOTENCY: results are cached by requestId (ResultStore = the idempotency
 * window), and concurrent duplicates of an in-flight requestId SHARE the same
 * CompletableFuture via ConcurrentHashMap.computeIfAbsent - the pipeline runs
 * exactly once per id even under a concurrent retry storm.
 */
public final class PipelineService {

    /** Distinguishes bad input (HTTP 400) from infrastructure failure (5xx). */
    public static final class ValidationException extends RuntimeException {
        @java.io.Serial private static final long serialVersionUID = 1L;
        public ValidationException(String msg) { super(msg); }
    }

    public static final int MAX_TEXT_LEN = 10_000;

    private final ThreadPoolExecutor validatePool;
    private final ThreadPoolExecutor storePool;
    private final MlClient mlClient;
    private final ResultStore resultStore;
    private final Metrics metrics;

    /** In-flight pipelines by requestId: concurrent duplicates share one future. */
    private final ConcurrentHashMap<String, CompletableFuture<AnalyzeResult>> inFlight =
            new ConcurrentHashMap<>();

    public PipelineService(MlClient mlClient, ResultStore resultStore, Metrics metrics) {
        this.mlClient = mlClient;
        this.resultStore = resultStore;
        this.metrics = metrics;

        // Stage pools. Sizing rationale (documented for the memo):
        // validate/store are sub-millisecond CPU work, so 2 threads each are
        // plenty; the queues (capacity 256) absorb bursts; AbortPolicy makes
        // saturation explicit (-> 429) instead of unbounded buffering.
        this.validatePool = new ThreadPoolExecutor(2, 2, 60, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(256), namedFactory("validate"),
                new ThreadPoolExecutor.AbortPolicy());
        this.storePool = new ThreadPoolExecutor(2, 2, 60, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(256), namedFactory("store"),
                new ThreadPoolExecutor.AbortPolicy());
    }

    /**
     * Runs the full pipeline for one request, or joins an identical in-flight one.
     * Throws RejectedExecutionException synchronously if stage 1 is saturated.
     */
    public CompletableFuture<AnalyzeResult> process(String requestId, String rawText) {
        // Idempotency fast path: already completed within the LRU window?
        AnalyzeResult cached = resultStore.get(requestId);
        if (cached != null) {
            metrics.duplicateHits.incrementAndGet();
            return CompletableFuture.completedFuture(cached);
        }

        // computeIfAbsent is ATOMIC on ConcurrentHashMap: under a concurrent
        // retry storm for the same id, exactly ONE thread creates the pipeline;
        // all others receive the same future. (Re-check the store inside the
        // mapping function to close the tiny race where a pipeline completed
        // between the get() above and this call.)
        return inFlight.computeIfAbsent(requestId, id -> {
            AnalyzeResult justDone = resultStore.get(id);
            if (justDone != null) {
                metrics.duplicateHits.incrementAndGet();
                return CompletableFuture.completedFuture(justDone);
            }
            CompletableFuture<AnalyzeResult> cf = runPipeline(id, rawText);
            // Remove from in-flight when done; the result lives on in ResultStore.
            cf.whenComplete((r, ex) -> inFlight.remove(id));
            return cf;
        });
    }

    private CompletableFuture<AnalyzeResult> runPipeline(String requestId, String rawText) {
        long start = System.nanoTime();
        return CompletableFuture
                // ---- stage 1: VALIDATE (bounded CPU pool) -----------------------
                .supplyAsync(() -> validate(requestId, rawText, start), validatePool)
                // ---- stage 2: INFER (async I/O, timeout, fallback) --------------
                .thenCompose(req -> mlClient.infer(req)
                        // belt-and-braces: even if the HTTP timeout misbehaved,
                        // the FUTURE itself fails after 1s
                        .orTimeout(1, TimeUnit.SECONDS)
                        .thenApply(body -> parseMlResponse(req, body))
                        .exceptionally(ex -> fallback(req, ex)))
                // ---- stage 3: STORE (bounded CPU pool) --------------------------
                .thenApplyAsync(this::store, storePool);
    }

    // ---------------------------------------------------------------- stage 1
    private AnalyzeRequest validate(String requestId, String rawText, long startNanos) {
        log(requestId, "stage=validate");
        if (rawText == null || rawText.isBlank()) {
            metrics.validationErr.incrementAndGet();
            throw new ValidationException("missing or blank 'text'");
        }
        String text = rawText.strip();
        if (text.length() > MAX_TEXT_LEN) {
            metrics.validationErr.incrementAndGet();
            throw new ValidationException("'text' exceeds " + MAX_TEXT_LEN + " chars");
        }
        return new AnalyzeRequest(requestId, text, startNanos);
    }

    // ------------------------------------------------------- stage 2 (success)
    private AnalyzeResult parseMlResponse(AnalyzeRequest req, String body) {
        String label = JsonUtil.extractString(body, "label");
        double score = JsonUtil.extractNumber(body, "score", 0.0);
        if (label == null) throw new IllegalStateException("ML response missing 'label'");
        return new AnalyzeResult(req.requestId(), label, score, "ml-service",
                elapsedMs(req.startNanos()));
    }

    // ------------------------------------------------------- stage 2 (failure)
    private AnalyzeResult fallback(AnalyzeRequest req, Throwable ex) {
        metrics.mlFailures.incrementAndGet();
        metrics.fallbackUsed.incrementAndGet();
        log(req.requestId(), "ML FAILED (" + rootMessage(ex) + ") -> fallback-local");
        LexiconScorer.Score s = LexiconScorer.score(req.text());
        return new AnalyzeResult(req.requestId(), s.label(), s.score(),
                "fallback-local", elapsedMs(req.startNanos()));
    }

    // ---------------------------------------------------------------- stage 3
    private AnalyzeResult store(AnalyzeResult result) {
        resultStore.put(result);
        metrics.completed.incrementAndGet();
        metrics.latency.record(result.latencyMs());
        log(result.requestId(), "stage=store label=" + result.label()
                + " source=" + result.source() + " latencyMs=" + result.latencyMs());
        return result;
    }

    // ---------------------------------------------------------------- helpers
    public int validateQueueDepth() { return validatePool.getQueue().size(); }
    public int storeQueueDepth()    { return storePool.getQueue().size(); }

    /** Graceful shutdown of the stage pools: drain, then force after a deadline. */
    public void shutdown() {
        shutdownPool(validatePool, "validate");
        shutdownPool(storePool, "store");
    }

    private static void shutdownPool(ThreadPoolExecutor pool, String name) {
        pool.shutdown();                       // stop accepting, keep draining
        try {
            if (!pool.awaitTermination(5, TimeUnit.SECONDS)) {
                pool.shutdownNow();            // interrupt stragglers
            }
        } catch (InterruptedException e) {
            pool.shutdownNow();
            Thread.currentThread().interrupt();
        }
        System.out.println("[api] pool '" + name + "' stopped");
    }

    private static long elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }

    private static String rootMessage(Throwable ex) {
        Throwable t = ex;
        while (t.getCause() != null) t = t.getCause();
        String m = t.getMessage();
        return t.getClass().getSimpleName() + (m != null ? ": " + m : "");
    }

    private static void log(String requestId, String msg) {
        System.out.println("[api][" + requestId + "] " + msg);
    }

    private static java.util.concurrent.ThreadFactory namedFactory(String stage) {
        java.util.concurrent.atomic.AtomicLong n = new java.util.concurrent.atomic.AtomicLong();
        return r -> {
            Thread t = new Thread(r, stage + "-" + n.incrementAndGet());
            t.setDaemon(false);
            return t;
        };
    }
}
