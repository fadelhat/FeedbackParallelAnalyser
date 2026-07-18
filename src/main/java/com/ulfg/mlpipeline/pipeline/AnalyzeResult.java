package com.ulfg.mlpipeline.pipeline;

import com.ulfg.mlpipeline.util.JsonUtil;

/**
 * Immutable final result of one analysis.
 *
 * @param requestId the tracing/idempotency key
 * @param label     sentiment label: positive / negative / neutral / unknown
 * @param score     confidence in [0,1]
 * @param source    "ml-service" (primary path) or "fallback-local" (degraded path)
 * @param latencyMs end-to-end pipeline latency for this request
 */
public record AnalyzeResult(String requestId, String label, double score,
                            String source, long latencyMs) {

    public String toJson() {
        return "{\"requestId\":" + JsonUtil.quote(requestId)
                + ",\"label\":" + JsonUtil.quote(label)
                + ",\"score\":" + score
                + ",\"source\":" + JsonUtil.quote(source)
                + ",\"latencyMs\":" + latencyMs + "}";
    }
}
