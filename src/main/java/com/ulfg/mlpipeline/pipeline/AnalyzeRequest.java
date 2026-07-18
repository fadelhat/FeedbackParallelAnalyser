package com.ulfg.mlpipeline.pipeline;

/**
 * Immutable unit of work flowing through the pipeline.
 * Immutability (record + final fields) means it can cross threads with zero
 * synchronization: there is no mutable state to race on, and the JMM guarantees
 * safe publication of final fields after construction.
 *
 * @param requestId  idempotency / tracing key (client-supplied or generated)
 * @param text       the text to analyze
 * @param startNanos when the request entered the system (for latency metrics)
 */
public record AnalyzeRequest(String requestId, String text, long startNanos) { }
