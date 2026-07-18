package com.ulfg.mlpipeline.http;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.ulfg.mlpipeline.metrics.Metrics;
import com.ulfg.mlpipeline.pipeline.AnalyzeResult;
import com.ulfg.mlpipeline.pipeline.PipelineService;
import com.ulfg.mlpipeline.pipeline.PipelineService.ValidationException;
import com.ulfg.mlpipeline.util.JsonUtil;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * POST /analyze   body: {"text": "..."}   optional header: X-Request-Id
 *
 * ADMISSION CONTROL: a Semaphore caps concurrent in-flight requests at
 * MAX_IN_FLIGHT. tryAcquire() does NOT wait - at the front door we REJECT
 * (HTTP 429) rather than queue, because making clients hang during overload
 * is worse than telling them to retry. (Inside the pipeline, by contrast,
 * stage queues BLOCK/absorb. Same bounded principle, different policy -
 * deliberate, and a memo talking point.)
 *
 * Each connection runs on a VIRTUAL THREAD (see App), so blocking on
 * future.get() here is cheap: the JVM parks the virtual thread and the
 * carrier OS thread serves someone else. Java 21's answer to async/await.
 */
public final class AnalyzeHandler implements HttpHandler {

    public static final int MAX_IN_FLIGHT = 64;
    /** Hard ceiling on one request's total time; normally fallback completes far sooner. */
    private static final long OVERALL_DEADLINE_SEC = 5;

    private final PipelineService pipeline;
    private final Metrics metrics;
    private final Semaphore admission = new Semaphore(MAX_IN_FLIGHT);

    public AnalyzeHandler(PipelineService pipeline, Metrics metrics) {
        this.pipeline = pipeline;
        this.metrics = metrics;
    }

    public int inFlight() {
        return MAX_IN_FLIGHT - admission.availablePermits();
    }

    @Override
    public void handle(HttpExchange ex) throws IOException {
        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
            respond(ex, 405, "{\"error\":\"method not allowed\"}");
            return;
        }
        metrics.received.incrementAndGet();

        String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        String text = JsonUtil.extractString(body, "text");
        String requestId = headerOr(ex, "X-Request-Id", UUID.randomUUID().toString());

        // ---- bounded admission: reject, don't queue, at the front door ------
        if (!admission.tryAcquire()) {
            metrics.rejected.incrementAndGet();
            respond(ex, 429, "{\"error\":\"server saturated, retry later\",\"requestId\":"
                    + JsonUtil.quote(requestId) + "}");
            return;
        }
        try {
            AnalyzeResult result = pipeline.process(requestId, text)
                    .get(OVERALL_DEADLINE_SEC, TimeUnit.SECONDS);
            respond(ex, 200, result.toJson());
        } catch (RejectedExecutionException e) {
            // stage-1 queue full -> intentional overload signal
            metrics.rejected.incrementAndGet();
            respond(ex, 429, "{\"error\":\"pipeline saturated, retry later\",\"requestId\":"
                    + JsonUtil.quote(requestId) + "}");
        } catch (ExecutionException e) {
            if (e.getCause() instanceof ValidationException ve) {
                respond(ex, 400, "{\"error\":" + JsonUtil.quote(ve.getMessage())
                        + ",\"requestId\":" + JsonUtil.quote(requestId) + "}");
            } else {
                respond(ex, 500, "{\"error\":\"internal error\",\"requestId\":"
                        + JsonUtil.quote(requestId) + "}");
            }
        } catch (TimeoutException e) {
            respond(ex, 504, "{\"error\":\"deadline exceeded\",\"requestId\":"
                    + JsonUtil.quote(requestId) + "}");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            respond(ex, 500, "{\"error\":\"interrupted\"}");
        } finally {
            admission.release();   // ALWAYS release, or permits leak and the server chokes
        }
    }

    private static String headerOr(HttpExchange ex, String name, String def) {
        String v = ex.getRequestHeaders().getFirst(name);
        return (v == null || v.isBlank()) ? def : v;
    }

    static void respond(HttpExchange ex, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        try (var os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }
}
