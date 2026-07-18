package com.ulfg.mlpipeline.tools;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Load tester. Fires TOTAL requests with at most CONCURRENCY in flight,
 * measures client-side latency for each, then prints the throughput +
 * p50/p95/p99 table required by the submission checklist.
 *
 * Uses one VIRTUAL THREAD per request (cheap), throttled by a Semaphore -
 * the same bounded-concurrency idiom as the server's admission control.
 *
 * Usage: LoadTest [totalRequests] [concurrency] [baseUrl]
 */
public final class LoadTest {

    public static void main(String[] args) throws Exception {
        int total = args.length > 0 ? Integer.parseInt(args[0]) : 300;
        int concurrency = args.length > 1 ? Integer.parseInt(args[1]) : 32;
        String base = args.length > 2 ? args[2] : "http://localhost:8080";

        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2))
                .build();

        long[] latenciesNanos = new long[total];           // slot per request, no contention
        ConcurrentHashMap<Integer, AtomicInteger> statusCounts = new ConcurrentHashMap<>();
        Semaphore throttle = new Semaphore(concurrency);
        CountDownLatch done = new CountDownLatch(total);

        System.out.printf("[load] firing %d requests, concurrency %d, at %s%n",
                total, concurrency, base);
        long wallStart = System.nanoTime();

        try (ExecutorService vexec = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < total; i++) {
                final int idx = i;
                vexec.submit(() -> {
                    try {
                        throttle.acquire();
                        String body = "{\"text\":\"the service is fast and reliable but the ui is ugly request "
                                + idx + "\"}";
                        HttpRequest req = HttpRequest.newBuilder()
                                .uri(URI.create(base + "/analyze"))
                                .timeout(Duration.ofSeconds(6))
                                .header("Content-Type", "application/json")
                                .POST(HttpRequest.BodyPublishers.ofString(body))
                                .build();
                        long t0 = System.nanoTime();
                        int status;
                        try {
                            HttpResponse<String> resp =
                                    client.send(req, HttpResponse.BodyHandlers.ofString());
                            status = resp.statusCode();
                        } catch (Exception e) {
                            status = -1;                    // transport error
                        }
                        latenciesNanos[idx] = System.nanoTime() - t0;
                        statusCounts.computeIfAbsent(status, k -> new AtomicInteger())
                                .incrementAndGet();
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    } finally {
                        throttle.release();
                        done.countDown();
                    }
                });
            }
            done.await();
        }

        double wallSec = (System.nanoTime() - wallStart) / 1_000_000_000.0;
        long[] sortedMs = Arrays.stream(latenciesNanos).map(n -> n / 1_000_000).sorted().toArray();

        System.out.println();
        System.out.println("=== LOAD TEST RESULTS ===");
        System.out.printf("total: %d   concurrency: %d   wall: %.2fs   throughput: %.1f req/s%n",
                total, concurrency, wallSec, total / wallSec);
        System.out.println("status counts: " + statusCounts);
        System.out.printf("latency ms  p50=%d  p95=%d  p99=%d  max=%d%n",
                pct(sortedMs, 0.50), pct(sortedMs, 0.95), pct(sortedMs, 0.99),
                sortedMs[sortedMs.length - 1]);
    }

    private static long pct(long[] sorted, double q) {
        int i = (int) Math.ceil(q * sorted.length) - 1;
        return sorted[Math.max(0, Math.min(sorted.length - 1, i))];
    }

    private LoadTest() { }
}
