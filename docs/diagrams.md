# Diagrams

Three required diagrams: architecture, async sequence, failure propagation.
Mermaid renders on GitHub/IntelliJ; ASCII versions included for the report.

## 1. Architecture

```mermaid
flowchart LR
    C[Clients] -->|HTTP POST /analyze| H[HTTP layer<br/>virtual thread / request<br/>admission Semaphore = 64]
    H -->|submit| V[Stage 1 VALIDATE<br/>pool: 2 threads<br/>queue: ABQ 256, AbortPolicy]
    V -->|CompletableFuture| I[Stage 2 INFER<br/>non-blocking HttpClient<br/>timeout 800ms]
    I -->|HTTP + JSON<br/>X-Request-Id| ML[Python ML service :8000<br/>ThreadingHTTPServer<br/>GIL: 1 thread runs bytecode]
    I -->|on timeout / error| F[FALLBACK<br/>local LexiconScorer]
    I --> S[Stage 3 STORE<br/>pool: 2 threads<br/>queue: ABQ 256]
    F --> S
    S --> R[(ResultStore<br/>LRU 1000 = idempotency window)]
    H -->|GET /metrics| M[Metrics<br/>AtomicLongs + LatencyRecorder]
```

```
clients --HTTP--> [HTTP layer: 1 virtual thread/request, Semaphore(64) admission]
                        |
                        v  (reject -> 429 when full: ABQ 256, AbortPolicy)
                  [stage 1 VALIDATE: 2-thread bounded pool]
                        |
                        v  CompletableFuture composition
                  [stage 2 INFER: non-blocking HttpClient, 800ms timeout]
                        |---- HTTP+JSON, X-Request-Id ----> [Python ML :8000]
                        |                                    (GIL => separate process)
                        |-- on timeout/5xx/conn-refused --> [FALLBACK LexiconScorer]
                        v
                  [stage 3 STORE: 2-thread bounded pool]
                        |
                        v
                  [(ResultStore: synchronized LRU(1000) = idempotency window)]
```

## 2. Async sequence (happy path + fallback path)

```mermaid
sequenceDiagram
    participant Cl as Client
    participant VT as Virtual thread (HTTP)
    participant VP as validate-pool
    participant HC as HttpClient (NIO)
    participant ML as Python ML
    participant SP as store-pool

    Cl->>VT: POST /analyze (X-Request-Id)
    VT->>VT: admission.tryAcquire() else 429
    VT->>VP: supplyAsync(validate)
    VP->>HC: thenCompose(infer)  [no thread waits]
    HC->>ML: POST /infer (JSON, X-Request-Id, timeout 800ms)
    alt ML answers in time
        ML-->>HC: 200 {label, score}
        HC->>SP: thenApplyAsync(store)
    else timeout / 500 / connection refused
        HC->>HC: exceptionally -> fallback (LexiconScorer)
        HC->>SP: thenApplyAsync(store)
    end
    SP-->>VT: future completes
    VT-->>Cl: 200 result JSON (source = ml-service | fallback-local)
```

## 3. Failure propagation

```mermaid
flowchart TD
    A[ML service failure<br/>slow / 500 / dead] --> B{Java HttpClient<br/>800ms timeout}
    B -->|CompletableFuture completes exceptionally| C[exceptionally handler]
    C --> D[metrics: mlFailures++ fallbackUsed++<br/>log: ML FAILED -> fallback-local]
    C --> E[FALLBACK LexiconScorer<br/>degraded but correct answer]
    E --> F[store + 200 to client<br/>source=fallback-local]
    G[Overload > 64 in flight<br/>or stage queue full] --> H[429 rejected<br/>metrics: rejected++]
    H --> I[Client retries later<br/>SAME X-Request-Id]
    I --> J[Idempotency: cached or shared in-flight<br/>=> inference runs exactly once]
    K[Failure does NOT propagate:<br/>client never hangs, server never grows unbounded,<br/>one slow dependency costs at most 800ms per request]
```

```
ML fails (slow / 500 / dead)
   -> HttpClient timeout 800ms / error
      -> CompletableFuture completes exceptionally
         -> exceptionally(): count mlFailures, fallbackUsed; log with requestId
            -> LexiconScorer fallback -> store -> 200 (source=fallback-local)
CONTAINED: client waits <= ~810ms, no thread leaked, books still balance.

Overload (in-flight > 64 or stage queue full)
   -> 429 + rejected++  (explicit, counted shed)
      -> client retries with SAME X-Request-Id
         -> served from ResultStore or joins in-flight future
            -> inference still runs exactly once (stress-test verified)
```
