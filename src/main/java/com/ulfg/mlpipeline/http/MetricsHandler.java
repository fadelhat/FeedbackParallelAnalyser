package com.ulfg.mlpipeline.http;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.ulfg.mlpipeline.metrics.Metrics;
import com.ulfg.mlpipeline.pipeline.PipelineService;

import java.io.IOException;

/**
 * GET /metrics -> live JSON snapshot: throughput, latency p50/p95/p99,
 * queue depths, in-flight, completed/failed/rejected counters.
 * This endpoint IS the project's observability evidence.
 */
public final class MetricsHandler implements HttpHandler {

    private final Metrics metrics;
    private final PipelineService pipeline;
    private final AnalyzeHandler analyzeHandler;

    public MetricsHandler(Metrics metrics, PipelineService pipeline, AnalyzeHandler analyzeHandler) {
        this.metrics = metrics;
        this.pipeline = pipeline;
        this.analyzeHandler = analyzeHandler;
    }

    @Override
    public void handle(HttpExchange ex) throws IOException {
        AnalyzeHandler.respond(ex, 200, metrics.toJson(
                analyzeHandler.inFlight(),
                pipeline.validateQueueDepth(),
                pipeline.storeQueueDepth()));
    }
}
