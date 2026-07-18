package com.ulfg.mlpipeline.tools;

import com.ulfg.mlpipeline.util.JsonUtil;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Stress tests for CONCURRENCY CORRECTNESS (not performance). Two properties:
 *
 * TEST 1 - IDEMPOTENCY UNDER RETRY STORM:
 *   Fire 50 truly concurrent requests with the SAME X-Request-Id (a barrier
 *   releases them together). Correct behavior: inference runs EXACTLY ONCE
 *   (Python /stats inferCount rises by exactly 1) and all 50 responses carry
 *   an identical result. This catches duplicate-execution races in the
 *   computeIfAbsent in-flight map.
 *
 * TEST 2 - COUNTER CONSISTENCY UNDER OVERLOAD:
 *   Fire a burst far above the admission cap, then assert the server's books
 *   balance: received == completed + rejected + validationErrors (+ duplicate
 *   hits served from cache). If any counter were a plain long instead of an
 *   AtomicLong, lost updates would break this equation under load.
 *
 * Exit code 0 = all PASS, 1 = any FAIL (so it can gate a build).
 *
 * Usage: StressTest [apiBase] [mlBase]
 */
public final class StressTest {

    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(2)).build();

    public static void main(String[] args) throws Exception {
        String api = args.length > 0 ? args[0] : "http://localhost:8080";
        String ml = args.length > 1 ? args[1] : "http://localhost:8000";

        boolean ok1 = testIdempotencyStorm(api, ml);
        boolean ok2 = testCounterConsistency(api);

        System.out.println();
        System.out.println("=== STRESS SUMMARY ===");
        System.out.println("idempotency under retry storm: " + (ok1 ? "PASS" : "FAIL"));
        System.out.println("counter consistency overload:  " + (ok2 ? "PASS" : "FAIL"));
        if (!(ok1 && ok2)) System.exit(1);
    }

    // ------------------------------------------------------------------ test 1
    private static boolean testIdempotencyStorm(String api, String ml) throws Exception {
        System.out.println("--- TEST 1: 50 concurrent requests, same requestId ---");
        long inferBefore = mlInferCount(ml);

        final int N = 50;
        String rid = "storm-" + System.currentTimeMillis();
        CountDownLatch ready = new CountDownLatch(N);
        CountDownLatch go = new CountDownLatch(1);          // barrier: max simultaneity
        CountDownLatch done = new CountDownLatch(N);
        Set<String> bodies = ConcurrentHashMap.newKeySet();

        try (ExecutorService vexec = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < N; i++) {
                vexec.submit(() -> {
                    try {
                        ready.countDown();
                        go.await();                          // all 50 release together
                        HttpResponse<String> r = post(api + "/analyze",
                                "{\"text\":\"this is a great and amazing product\"}", rid);
                        // strip latencyMs (timing-dependent) before comparing results
                        bodies.add(stripLatency(r.body()));
                    } catch (Exception e) {
                        bodies.add("ERROR:" + e.getMessage());
                    } finally {
                        done.countDown();
                    }
                });
            }
            ready.await();
            go.countDown();
            done.await();
        }

        long inferAfter = mlInferCount(ml);
        long inferDelta = inferAfter - inferBefore;
        boolean oneInference = inferDelta == 1;
        boolean identical = bodies.size() == 1 && !bodies.iterator().next().startsWith("ERROR");

        System.out.println("inference executions for the storm: " + inferDelta + " (want exactly 1)");
        System.out.println("distinct response bodies:           " + bodies.size() + " (want exactly 1)");
        if (!identical) System.out.println("bodies seen: " + bodies);
        return oneInference && identical;
    }

    // ------------------------------------------------------------------ test 2
    private static boolean testCounterConsistency(String api) throws Exception {
        System.out.println("--- TEST 2: burst 500 (concurrency 200) then check the books ---");
        long[] before = readCounters(api);

        final int N = 500;
        CountDownLatch done = new CountDownLatch(N);
        try (ExecutorService vexec = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < N; i++) {
                final int idx = i;
                vexec.submit(() -> {
                    try {
                        post(api + "/analyze",
                                "{\"text\":\"burst load item " + idx + " is good\"}",
                                "burst-" + System.nanoTime() + "-" + idx);
                    } catch (Exception ignored) {
                        // transport-level failures are fine; we audit server-side books
                    } finally {
                        done.countDown();
                    }
                });
            }
            done.await();
        }
        Thread.sleep(500);                                   // let stage-3 stores drain

        long[] after = readCounters(api);
        long received = after[0] - before[0];
        long completed = after[1] - before[1];
        long rejected = after[2] - before[2];
        long valErr = after[3] - before[3];
        long dupes = after[4] - before[4];

        long accounted = completed + rejected + valErr + dupes;
        boolean balanced = received == accounted && received > 0;

        System.out.printf("received=%d  completed=%d  rejected=%d  validationErr=%d  dupHits=%d%n",
                received, completed, rejected, valErr, dupes);
        System.out.printf("books: received(%d) == accounted(%d) -> %s%n",
                received, accounted, balanced ? "BALANCED" : "MISMATCH");
        return balanced;
    }

    // ------------------------------------------------------------------ helpers
    private static HttpResponse<String> post(String url, String body, String rid) throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(8))
                .header("Content-Type", "application/json")
                .header("X-Request-Id", rid)
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        return CLIENT.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private static long mlInferCount(String ml) throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(ml + "/stats")).GET()
                .timeout(Duration.ofSeconds(2)).build();
        String body = CLIENT.send(req, HttpResponse.BodyHandlers.ofString()).body();
        return (long) JsonUtil.extractNumber(body, "inferCount", -1);
    }

    /** [received, completed, rejected, validationErrors, duplicateHits] */
    private static long[] readCounters(String api) throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(api + "/metrics")).GET()
                .timeout(Duration.ofSeconds(2)).build();
        String b = CLIENT.send(req, HttpResponse.BodyHandlers.ofString()).body();
        return new long[]{
                (long) JsonUtil.extractNumber(b, "received", -1),
                (long) JsonUtil.extractNumber(b, "completed", -1),
                (long) JsonUtil.extractNumber(b, "rejected", -1),
                (long) JsonUtil.extractNumber(b, "validationErrors", -1),
                (long) JsonUtil.extractNumber(b, "duplicateHits", -1)};
    }

    private static String stripLatency(String json) {
        return json.replaceAll(",\"latencyMs\":\\d+", "");
    }

    private StressTest() { }
}
