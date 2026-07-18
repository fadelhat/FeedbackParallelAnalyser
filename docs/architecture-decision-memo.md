# Architecture Decision Memo

**Decision: bounded everything, with REJECT at the front door and ABSORB inside the
pipeline** — admission Semaphore(64) + per-stage `ArrayBlockingQueue(256)` with
`AbortPolicy`, instead of unbounded queues or unbounded thread creation.

Team: Topic B — ML/Data-Analysis Pipeline (Java 21 API + Python inference service)

---

## Q1. What guarantee does the chosen design provide?

Hard upper bounds on every resource, fixed at design time and stated here:

| Resource | Bound |
|---|---|
| Concurrent in-flight requests | 64 (admission Semaphore) |
| validate-stage backlog | 256 tasks (ArrayBlockingQueue) |
| store-stage backlog | 256 tasks (ArrayBlockingQueue) |
| Stage threads | 2 + 2 platform threads |
| Idempotency window / result memory | LRU 1,000 entries |
| Latency metric memory | ring buffer 10,000 samples |
| Time one request can hold resources | ≤ 800ms ML timeout + ~ms stages (5s absolute deadline) |

Therefore memory and thread usage are O(1) with respect to offered load: a traffic
spike changes the **rejection rate**, never the **footprint**. Virtual threads at the
HTTP layer are unbounded in count but each is ~KB and blocked ones hold no OS thread;
the Semaphore is what actually limits admitted work.

## Q2. What failure modes does it prevent?

1. **OutOfMemoryError under burst** — the classic unbounded-queue death: backlog grows
   silently until the JVM dies. Impossible here; queues cannot exceed 256.
2. **Thread exhaustion** — no thread-per-request platform threads, no unbounded pool
   growth; stage pools are fixed-size.
3. **Slow-dependency contagion** — a hung Python service costs a request at most 800ms,
   then the fallback answers. Verified: with injected 2s delay, clients observed ~810–829ms
   and received a valid (degraded) result. The dependency's slowness is *contained*, not
   propagated.
4. **Duplicate side effects on retry** — rejected (429) clients retry with the same
   X-Request-Id; the in-flight `computeIfAbsent` map plus the LRU store guarantee
   inference executes once per id. Verified by stress test: 50 simultaneous identical
   requests → exactly 1 inference, 1 distinct response body.

## Q3. What failure modes does it introduce?

1. **Load shedding** — legitimate requests get 429 during saturation. This is the
   deliberate trade: visible, retryable refusal instead of invisible, unbounded queuing.
2. **Retry amplification risk** — naive clients may hammer retries; mitigated by
   idempotency (retries are cheap cache hits) and would add jittered backoff guidance
   in production.
3. **Tuning sensitivity** — 64/256 are static. Too low under-utilizes; too high
   re-creates latency ballooning. Numbers below justify the current values for this
   hardware class; they would be re-measured per deployment.
4. **Stale idempotency window** — LRU(1000) means a retry arriving after 1,000 newer
   requests re-executes. Acceptable for analysis (idempotent, no side effects beyond
   compute); a payment system would need durable keys.

## Q4. How does it behave under overload? (measured)

Measured on the demo machine (12 cores, Python base latency 15ms):

| Scenario | total | conc | throughput | p50 | p95 | p99 | max | outcome |
|---|---|---|---|---|---|---|---|---|
| Within cap | 300 | 32 | 189.0 req/s | 51ms | 803ms | 905ms | 906ms | 300×200, 0 rejected |
| Over cap | 500 | 100 | 198.9 req/s | 64ms | 1759ms | 1996ms | 2008ms | 216×200 + 284×429 |
| Burst (stress) | 500 | 200 | — | — | — | — | — | 132 completed + 368 rejected; books balanced 500=500 |

Key observation: over the cap, the system **degrades by refusing** — p50 for accepted
work stays low (64ms) even while p99 rises, memory stays flat, and
`received == completed + rejected + validationErrors + duplicateHits` held exactly
under a 200-concurrency burst — the counters (AtomicLongs) lose nothing.

**CPU benchmark (sequential vs parallel, the embarrassingly-parallel lexicon scorer,
200,000 docs × 60 words):** on the 12-core demo machine, sequential = 1132ms,
parallel = 180ms → **6.29x speedup**, close to the theoretical ceiling for 12 cores
once Fork/Join coordination overhead is accounted for. This demonstrates the Week 6
break-even point clearly: the same code on a 1-core machine showed ~1.0x (no benefit,
slight overhead) — parallelism pays off only when extra cores actually exist.

## Q5. How would a new engineer debug it?

1. `GET /metrics` — one JSON: throughput, p50/p95/p99, queue depths, in-flight,
   completed/rejected/mlFailures/fallbackUsed/duplicateHits. Saturation shows as
   `rejected` climbing with `inFlight` pinned at 64; ML trouble shows as
   `mlFailures`≈`fallbackUsed` climbing while `completed` keeps growing.
2. **Trace one request**: every log line carries the requestId on both sides —
   `grep <id> api.log ml.log` reconstructs the full path (validate → infer → ML
   processing → store), including `ML FAILED (...) -> fallback-local` on errors.
3. **Inject failures locally**: `POST :8000/chaos {"mode":"slow"|"error"|"off"}` or
   kill the Python process; watch the fallback engage in logs/metrics. All behavior
   in this memo is reproducible with the README's commands.
