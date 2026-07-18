package com.ulfg.mlpipeline.http;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;

import java.io.IOException;

/** Liveness probe: GET /health -> 200 {"status":"ok"}. */
public final class HealthHandler implements HttpHandler {
    @Override
    public void handle(HttpExchange ex) throws IOException {
        AnalyzeHandler.respond(ex, 200, "{\"status\":\"ok\"}");
    }
}
