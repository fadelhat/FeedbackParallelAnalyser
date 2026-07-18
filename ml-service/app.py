#!/usr/bin/env python3
"""ML inference service (Python side of the network boundary).

Stdlib-only so it runs with a bare `python3` - no pip installs needed.

CONCURRENCY MODEL (Week 9 / GIL):
  ThreadingHTTPServer gives one thread per request. Because of CPython's
  Global Interpreter Lock, those threads provide CONCURRENCY for I/O but NOT
  parallelism for CPU-bound work - only one thread executes Python bytecode
  at a time. That limitation is precisely why the architecture runs inference
  in a SEPARATE PROCESS behind a network boundary: each process has its own
  GIL, and the Java side can scale this tier by simply starting more Python
  processes. (threads vs processes vs separate-service: we chose service.)

FAILURE INJECTION (chaos): POST /chaos {"mode": "off"|"slow"|"error"}
  off   -> normal behavior
  slow  -> every /infer sleeps 2s  (exceeds the Java 800ms timeout -> fallback)
  error -> every /infer returns HTTP 500 (-> fallback)
  Plus: kill this process entirely (connect failure path).

TRACING: every request logs the X-Request-Id header that the Java service
sends, so one request can be followed across both processes' logs.
"""
import json
import os
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

PORT = int(os.environ.get("ML_PORT", "8000"))
BASE_LATENCY_SEC = float(os.environ.get("ML_BASE_LATENCY_SEC", "0.015"))

POSITIVE = {"good", "great", "love", "excellent", "happy", "best", "amazing",
            "wonderful", "nice", "fast", "easy", "perfect", "reliable", "clean"}
NEGATIVE = {"bad", "terrible", "hate", "awful", "worst", "sad", "horrible",
            "poor", "broken", "slow", "buggy", "crash", "fail", "ugly"}

# Shared mutable state (chaos mode + counters) -> guarded by one lock.
# Same discipline as the Java side: identify shared state, name its guard.
_state_lock = threading.Lock()
_chaos_mode = "off"
_infer_count = 0


def get_mode() -> str:
    with _state_lock:
        return _chaos_mode


def set_mode(mode: str) -> None:
    global _chaos_mode
    with _state_lock:
        _chaos_mode = mode


def bump_infer() -> int:
    global _infer_count
    with _state_lock:
        _infer_count += 1
        return _infer_count


def get_infer_count() -> int:
    with _state_lock:
        return _infer_count


def score(text: str) -> dict:
    tokens = [t.strip(".,!?;:\"'()").lower() for t in text.split()]
    pos = sum(1 for t in tokens if t in POSITIVE)
    neg = sum(1 for t in tokens if t in NEGATIVE)
    if pos == neg:
        return {"label": "neutral", "score": 0.5}
    if pos > neg:
        return {"label": "positive", "score": round(pos / (pos + neg), 3)}
    return {"label": "negative", "score": round(neg / (pos + neg), 3)}


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def _rid(self) -> str:
        return self.headers.get("X-Request-Id", "-")

    def _send(self, code: int, obj: dict) -> None:
        body = json.dumps(obj).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _read_json(self) -> dict:
        length = int(self.headers.get("Content-Length", 0))
        raw = self.rfile.read(length).decode("utf-8") if length else "{}"
        try:
            return json.loads(raw)
        except json.JSONDecodeError:
            return {}

    def do_GET(self):
        if self.path == "/health":
            self._send(200, {"status": "ok", "chaos": get_mode()})
        elif self.path == "/stats":
            self._send(200, {"inferCount": get_infer_count(), "chaos": get_mode()})
        else:
            self._send(404, {"error": "not found"})

    def do_POST(self):
        if self.path == "/infer":
            self._handle_infer()
        elif self.path == "/chaos":
            self._handle_chaos()
        else:
            self._send(404, {"error": "not found"})

    def _handle_infer(self):
        rid = self._rid()
        mode = get_mode()
        n = bump_infer()

        if mode == "slow":
            print(f"[ml][{rid}] CHAOS slow: sleeping 2s", flush=True)
            time.sleep(2.0)
        elif mode == "error":
            print(f"[ml][{rid}] CHAOS error: returning 500", flush=True)
            self._send(500, {"error": "injected failure", "requestId": rid})
            return

        data = self._read_json()
        text = data.get("text", "")
        time.sleep(BASE_LATENCY_SEC)           # simulated model cost
        result = score(text)
        result["requestId"] = rid
        print(f"[ml][{rid}] infer#{n} label={result['label']} score={result['score']}", flush=True)
        self._send(200, result)

    def _handle_chaos(self):
        data = self._read_json()
        mode = data.get("mode", "off")
        if mode not in ("off", "slow", "error"):
            self._send(400, {"error": "mode must be off|slow|error"})
            return
        set_mode(mode)
        print(f"[ml] chaos mode -> {mode}", flush=True)
        self._send(200, {"chaos": mode})

    def log_message(self, fmt, *args):
        pass  # we do our own structured logging above


if __name__ == "__main__":
    server = ThreadingHTTPServer(("0.0.0.0", PORT), Handler)
    print(f"[ml] up on :{PORT} baseLatency={BASE_LATENCY_SEC}s", flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("[ml] shutting down", flush=True)
        server.shutdown()
