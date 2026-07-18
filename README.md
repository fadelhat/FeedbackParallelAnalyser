# ML Analysis Pipeline — Topic B (Java 21 + Python)

ULFG SEM VIII — Concurrency, Parallelism & Distributed Systems — Final Project.

A **Java 21 API service** runs a 3-stage concurrent pipeline
(validate → infer → store) and calls a separate **Python ML service** over HTTP —
the project's real **network boundary** (serialization, timeouts, tracing,
failure handling). Everything is **bounded**, **observable** (live /metrics),
and **recoverable** (timeout → local fallback; idempotent retries).

Zero external Java dependencies: builds and runs with the JDK alone.
Python service is stdlib-only: runs with bare `python3`.

## Layout

```
src/main/java/com/ulfg/mlpipeline/
  App.java                    entry point, wiring, graceful shutdown
  http/AnalyzeHandler.java    POST /analyze, admission Semaphore(64), status mapping
  http/MetricsHandler.java    GET /metrics (live observability)
  http/HealthHandler.java     GET /health
  pipeline/PipelineService.java  3 stages, bounded pools, CompletableFuture, fallback, idempotency
  pipeline/AnalyzeRequest.java   immutable record
  pipeline/AnalyzeResult.java    immutable record
  client/MlClient.java        network boundary: JSON, 800ms timeout, X-Request-Id tracing
  core/LexiconScorer.java     pure-function scorer: fallback + benchmark workload
  store/ResultStore.java      synchronized LRU(1000) = storage + idempotency window
  metrics/Metrics.java        AtomicLong counters
  metrics/LatencyRecorder.java bounded ring buffer, p50/p95/p99
  tools/LoadTest.java         throughput + latency table
  tools/StressTest.java       concurrency-correctness proofs (exit code gates)
  tools/BenchmarkCpu.java     sequential vs parallel CPU benchmark
ml-service/app.py             Python inference service + /chaos failure injection
docs/                         diagrams, decision memo, scorecard, evidence/
```

## Prerequisites

- JDK 21 (`java -version` → 21). On Windows, IntelliJ's bundled JDK also works.
- Python 3.10+ (`python --version`)
- Gradle optional (wrapper instructions below); plain `javac` also works.

## Run (two terminals)

**Terminal 1 — Python ML service**
```
cd ml-service
python app.py                  # Windows
python3 app.py                 # Linux/macOS
```

**Terminal 2 — Java API service**

With Gradle:
```
gradle run                     # or ./gradlew run after generating the wrapper
```
Without Gradle (javac directly):
```
javac -d build/classes -cp src/main/java $(find src/main/java -name "*.java")   # Linux/macOS
java -cp build/classes com.ulfg.mlpipeline.App
```
Windows PowerShell equivalent:
```powershell
Get-ChildItem -Recurse src/main/java -Filter *.java | ForEach-Object FullName |
  Set-Content sources.txt
javac -d build/classes "@sources.txt"
java -cp build/classes com.ulfg.mlpipeline.App
```

Config via env vars: `API_PORT` (8080), `ML_SERVICE_URL` (http://localhost:8000),
`ML_PORT` (8000).

## Try it

```
curl http://localhost:8080/health
curl -X POST http://localhost:8080/analyze -H "Content-Type: application/json" ^
     -H "X-Request-Id: demo-1" -d "{\"text\":\"this product is great and reliable\"}"
curl http://localhost:8080/metrics
```
(`^` is PowerShell line-continuation alternative: just put it on one line.)

Response carries `source`: `ml-service` (primary) or `fallback-local` (degraded).
Repeat the same X-Request-Id → identical cached answer, no re-inference
(`duplicateHits` rises in /metrics).

## Tests & benchmarks

```
# load test: [total] [concurrency] [baseUrl]
java -cp build/classes com.ulfg.mlpipeline.tools.LoadTest 300 32
java -cp build/classes com.ulfg.mlpipeline.tools.LoadTest 500 100   # over the 64 cap -> 429s

# concurrency-correctness stress test (exit 0 = all PASS)
java -cp build/classes com.ulfg.mlpipeline.tools.StressTest

# CPU benchmark: sequential vs parallel (run on a multi-core machine for speedup)
java -cp build/classes com.ulfg.mlpipeline.tools.BenchmarkCpu 200000 60
```
With Gradle: `gradle loadTest`, `gradle stressTest`, `gradle benchmarkCpu`.

## Failure injection

```
# 1) slow dependency: ML sleeps 2s, exceeds Java's 800ms timeout -> fallback
curl -X POST http://localhost:8000/chaos -d "{\"mode\":\"slow\"}"

# 2) dependency errors: ML returns 500 -> fallback
curl -X POST http://localhost:8000/chaos -d "{\"mode\":\"error\"}"

# back to normal
curl -X POST http://localhost:8000/chaos -d "{\"mode\":\"off\"}"

# 3) hard kill: stop the Python process (Ctrl-C / kill) -> connect-refused -> fallback
#    restart it -> primary path resumes automatically
```
Watch `source` flip to `fallback-local` and `mlFailures`/`fallbackUsed` climb in
/metrics; every log line on both sides carries the X-Request-Id for tracing.

## Evidence (pre-collected in docs/evidence/)

- `logs-success-and-failure.txt` — one successful trace + timeout/dead/recovery traces,
  same requestId across BOTH services' logs
- `load-test-c32.txt`, `load-test-c100.txt` — throughput + p50/p95/p99 (sandbox, 1 core)
- `stress-test.txt` — idempotency-storm and counter-consistency PASS output (sandbox)
- `benchmark-cpu-1core-sandbox.txt` — CPU benchmark on 1 core (sandbox)
- `load-test-real-machine.txt` — ALL THREE re-run on the demo machine (12 cores):
  StressTest PASS/PASS, LoadTest @32 and @100, BenchmarkCpu **6.29x speedup**

Docs: `docs/diagrams.md` (architecture / async sequence / failure propagation),
`docs/architecture-decision-memo.md` (Q1–Q5 with measured numbers),
`docs/scorecard.md` (filled concurrency scorecard).

## Gradle wrapper (once, if you want ./gradlew)

```
gradle wrapper --gradle-version 9.5.1
```

## Design summary (for the presentation)

- **Entry**: virtual thread per request (Java 21 Loom) + admission Semaphore(64) —
  blocking style without thread cost; boundedness from the semaphore.
- **Pipeline**: CompletableFuture composition across 3 stages; bounded 2-thread pools
  (ArrayBlockingQueue 256, AbortPolicy) for CPU stages; non-blocking HttpClient for I/O.
- **Boundary**: HTTP+JSON to Python; 800ms timeout; X-Request-Id tracing; failure →
  local LexiconScorer fallback (degrade, don't die).
- **Python & the GIL**: threads in CPython give I/O concurrency, not CPU parallelism →
  inference isolated in its own process; scale by adding processes.
- **Idempotency**: ConcurrentHashMap.computeIfAbsent shares in-flight work per
  requestId; LRU store serves completed retries. Inference runs once per id, proven
  under a 50-way simultaneous storm.
- **Overload**: reject at the front door (429, counted), absorb inside (queues) —
  intentional, measured (see memo Q4 table).
