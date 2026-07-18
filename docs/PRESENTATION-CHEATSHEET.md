# Run & Defend — One-Page Cheat Sheet

## Live demo (two PowerShell terminals, in project root)

T1 — Python ML service:
    cd ml-service
    python app.py

T2 — Java API (compile once, then run):
    Get-ChildItem -Recurse src/main/java -Filter *.java | ForEach-Object FullName | Set-Content sources.txt
    javac -d build/classes "@sources.txt"
    java -cp build/classes com.ulfg.mlpipeline.App

## Demo script (T3)
    curl http://localhost:8080/health
    curl -X POST http://localhost:8080/analyze -H "Content-Type: application/json" -H "X-Request-Id: demo-1" -d "{\"text\":\"this product is great and reliable\"}"
    # show source=ml-service. Repeat same id -> duplicateHits rises (idempotency)
    curl -X POST http://localhost:8000/chaos -d "{\"mode\":\"slow\"}"
    curl -X POST http://localhost:8080/analyze -H "Content-Type: application/json" -d "{\"text\":\"fast but support is terrible\"}"
    # show source=fallback-local, ~810ms not 2000ms (timeout+fallback = survived failure)
    curl http://localhost:8080/metrics
    java -cp build/classes com.ulfg.mlpipeline.tools.StressTest   # both PASS

## The 5 things any examiner will ask (with answers)
1. Threads/queues/shared state? Virtual thread per request; bounded ArrayBlockingQueue(256) per stage; shared state = AtomicLong counters, ConcurrentHashMap in-flight map, synchronized LRU store.
2. Where is the network boundary? Java MlClient -> Python /infer over HTTP+JSON, 800ms timeout, X-Request-Id traced on both sides.
3. Visibility guaranteed how? Happens-before via executors, CompletableFuture completion, AtomicLong (volatile semantics), monitor locks. Immutable records carry data across threads.
4. Overload behavior? Front door REJECTS (429, counted); inside ABSORBS (bounded queues). Measured: 500@100 -> 157 ok + 343 rejected, memory flat.
5. One tradeoff you made? Reject-at-door vs queue-forever: visible retryable 429 instead of invisible OOM. (See memo Q3.)

## Each member should be able to explain ONE area cold
- Member A: HTTP layer + admission Semaphore + virtual threads (App.java, AnalyzeHandler.java)
- Member B: pipeline + CompletableFuture + bounded pools (PipelineService.java)
- Member C: network boundary + timeout + fallback + GIL (MlClient.java, app.py)
- Member D: idempotency + metrics + tests (ResultStore.java, Metrics.java, StressTest.java)
