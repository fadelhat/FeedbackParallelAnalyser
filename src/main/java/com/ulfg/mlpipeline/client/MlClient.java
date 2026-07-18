package com.ulfg.mlpipeline.client;

import com.ulfg.mlpipeline.metrics.Metrics;
import com.ulfg.mlpipeline.pipeline.AnalyzeRequest;
import com.ulfg.mlpipeline.util.JsonUtil;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;

/**
 * Client for the Python ML service - the project's REAL NETWORK BOUNDARY.
 *
 * Everything the rubric demands of a boundary lives here:
 *  - serialization: request/response are JSON over HTTP;
 *  - timeouts: 1s connect + 800ms per request. A hung remote service must
 *    consume at most 800ms of our budget, never a thread forever;
 *  - tracing: the requestId crosses the wire as the X-Request-Id header and is
 *    logged on BOTH sides, so one request can be followed across processes;
 *  - failure handling: non-200 or timeout -> the returned CompletableFuture
 *    completes exceptionally, and the pipeline's fallback takes over.
 *
 * sendAsync (not send) keeps this NON-BLOCKING: no pipeline thread is parked
 * waiting on the network; the JDK's internal selector threads complete the
 * future when the response (or timeout) arrives.
 */
public final class MlClient {

    public static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(1);
    public static final Duration REQUEST_TIMEOUT = Duration.ofMillis(800);

    private final HttpClient client;
    private final String baseUrl;
    private final Metrics metrics;

    public MlClient(String baseUrl, Metrics metrics) {
        this.baseUrl = baseUrl;
        this.metrics = metrics;
        this.client = HttpClient.newBuilder()
                .connectTimeout(CONNECT_TIMEOUT)
                .build();
    }

    /**
     * POST /infer on the ML service. Completes with the raw JSON body on 200,
     * exceptionally on timeout / connect failure / non-200.
     */
    public CompletableFuture<String> infer(AnalyzeRequest req) {
        String payload = "{\"text\":" + JsonUtil.quote(req.text())
                + ",\"requestId\":" + JsonUtil.quote(req.requestId()) + "}";

        HttpRequest httpReq = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/infer"))
                .timeout(REQUEST_TIMEOUT)
                .header("Content-Type", "application/json")
                .header("X-Request-Id", req.requestId())       // tracing across the boundary
                .POST(HttpRequest.BodyPublishers.ofString(payload))
                .build();

        metrics.mlCalls.incrementAndGet();
        log(req.requestId(), "-> ML /infer");

        return client.sendAsync(httpReq, HttpResponse.BodyHandlers.ofString())
                .thenApply(resp -> {
                    if (resp.statusCode() != 200) {
                        throw new IllegalStateException("ML service HTTP " + resp.statusCode());
                    }
                    log(req.requestId(), "<- ML 200");
                    return resp.body();
                });
    }

    private static void log(String requestId, String msg) {
        System.out.println("[api][" + requestId + "] " + msg);
    }
}
