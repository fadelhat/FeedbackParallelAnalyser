package com.ulfg.mlpipeline;

import com.sun.net.httpserver.HttpServer;
import com.ulfg.mlpipeline.client.MlClient;
import com.ulfg.mlpipeline.http.AnalyzeHandler;
import com.ulfg.mlpipeline.http.HealthHandler;
import com.ulfg.mlpipeline.http.MetricsHandler;
import com.ulfg.mlpipeline.metrics.Metrics;
import com.ulfg.mlpipeline.pipeline.PipelineService;
import com.ulfg.mlpipeline.store.ResultStore;

import java.net.InetSocketAddress;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Entry point of the Java API service.
 *
 * THREADING MODEL (the headline design decision):
 *  - HTTP layer: one VIRTUAL THREAD per connection (Java 21, Project Loom).
 *    Handlers write plain blocking code; the JVM multiplexes many virtual
 *    threads over few OS carrier threads. Boundedness at this layer comes
 *    from the admission Semaphore (64 in-flight), not from a thread cap.
 *  - Pipeline stages: small bounded PLATFORM-thread pools (CPU work) +
 *    non-blocking I/O for the ML call. CPU work gets real threads sized to
 *    the work; I/O waits consume no thread at all.
 *
 * Wiring is plain constructor injection - every dependency is explicit and
 * visible right here, which keeps the design explainable.
 */
public final class App {

    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(System.getenv().getOrDefault("API_PORT", "8080"));
        String mlUrl = System.getenv().getOrDefault("ML_SERVICE_URL", "http://localhost:8000");

        Metrics metrics = new Metrics();
        ResultStore store = new ResultStore(1_000);          // bounded idempotency window
        MlClient mlClient = new MlClient(mlUrl, metrics);
        PipelineService pipeline = new PipelineService(mlClient, store, metrics);
        AnalyzeHandler analyze = new AnalyzeHandler(pipeline, metrics);

        ExecutorService httpExecutor = Executors.newVirtualThreadPerTaskExecutor();

        HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);
        server.createContext("/health", new HealthHandler());
        server.createContext("/analyze", analyze);
        server.createContext("/metrics", new MetricsHandler(metrics, pipeline, analyze));
        server.setExecutor(httpExecutor);
        server.start();

        System.out.println("[api] up on :" + port + "  ml=" + mlUrl
                + "  inFlightCap=" + AnalyzeHandler.MAX_IN_FLIGHT);

        // ---- graceful shutdown: stop intake -> drain pipeline -> report -----
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            System.out.println("[api] shutdown: stopping HTTP intake...");
            server.stop(2);            // finish in-flight exchanges, max 2s
            httpExecutor.close();      // waits for running handler threads to finish
            pipeline.shutdown();       // drain stage pools, then force
            System.out.println("[api] final metrics: " + metrics.toJson(0, 0, 0));
            System.out.println("[api] stopped cleanly.");
        }, "shutdown-hook"));
    }

    private App() { }
}
